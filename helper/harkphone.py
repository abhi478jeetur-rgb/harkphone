#!/usr/bin/env python3
"""HarkPhone helper — Elon relay se phone ko command bhejta hai.

Config env se:
  HARKPHONE_RELAY   relay ka https URL, jaise https://harkphone-relay.<account>.workers.dev
  HARKPHONE_TOKEN   relay ka ADMIN_TOKEN (wahi jo wrangler secret me diya tha)

Commands:
  devices
  claim <code>
  unpair <device>
  cmd <device> <cmd> [json-args]
  screen <device> [--bounds]
  tap <device> @e12 | tap <device> <x> <y> | tap <device> --text "Label"
  type <device> [--ref @e3] <text...>
  scroll <device> [up|down|left|right]
  back <device> | home <device> | open <device> <app-name...>
  wait <device> --text "..." | --gone "..." | --package <pkg> [--timeout ms]
  batch <device> '<json steps>' | batch <device> @steps.json
  notifications <device>
  reply <device> <notif-id> <text...>
  screenshot <device> <outfile>

Route memory (raasta yaad rakho, phir ek command se chalao):
  record start <device> <naam...>   recording chalu; iske baad ke safal
                                     tap/type/scroll/back/home/open/wait
                                     kadam raaste me judte jayenge
  record stop                        raasta relay par save (DO storage)
  record status | record cancel
  routes [device]                    raaston ki suchi
  route-delete <device> <naam...>
  replay <device> <naam> [text...] [--from N] [--confirm-danger]
                                     har kadam se pehle screen fingerprint
                                     parkha jata hai; mel na khaye to wahin
                                     rukta hai (taaza screen + candidates).
                                     Type kiya text record NAHI hota —
                                     khaali slot banta hai, replay par
                                     text... kram se bharte hain. Bhejne/
                                     payment wale kadam (Send/Pay/Confirm)
                                     par hamesha ruk kar jaanch maangta hai.

File transfer (R2 signed URL, 8MB tukde, 4 parallel, resume):
  send-file <device> <path> [--name X] [--key <key>] [--keep] [--no-wait]
  get-file <device> <media-id|img:id|vid:id|/path> <outfile> [--keep]
  media <device> [--limit N] [--type image|video|all]
  file-info <device> <media-id|/path>
  file-status <device> [job-id]
  File relay/DO se nahi guzregi — helper aur phone R2 se seedha
  chadhate/utaarte hain. Phone par file Downloads me utarti hai.

Screen ek-line ref roop me aati hai (@e12 [button] "Label" tap); bounds
phone par rehte hain, --bounds par hi aate hain. Har action ke jawab me
settled flag + screen diff aata hai. Batch steps jaise:
  [{"cmd":"tap","args":{"ref":"@e3"}},
   {"cmd":"wait_for","args":{"text":"Search","timeout_ms":8000}},
   {"cmd":"type","args":{"text":"hello"}},
   {"cmd":"tap","args":{"text":"Send"}}]

<device> phone ka naam ya device_id, dono chalega.
Sirf Python stdlib istemal hota hai.

Pakka jawab: padhne wale command (screen/status/screenshot) asthaayi
adchan (network/timeout) par ruk-ruk kar 3 baar tak dobara koshish karte
hain. Tap/type/send jaise badlaav wale command kabhi dobara nahi bheje
jate — dohraane par nuksaan ho sakta hai.
"""

import base64
import hashlib
import http.client
import json
import mimetypes
import os
import re
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from collections import Counter
from concurrent.futures import ThreadPoolExecutor, as_completed

USAGE = __doc__.strip()


def fail(message, code=1):
    print(f"galti: {message}", file=sys.stderr)
    raise SystemExit(code)


def config():
    relay = os.environ.get("HARKPHONE_RELAY", "").strip().rstrip("/")
    token = os.environ.get("HARKPHONE_TOKEN", "").strip()
    if not relay:
        fail("HARKPHONE_RELAY env set karo (relay ka https URL)", 2)
    if not token:
        fail("HARKPHONE_TOKEN env set karo (relay ka ADMIN_TOKEN)", 2)
    if relay.startswith("http://") and not (
        relay.startswith("http://localhost") or relay.startswith("http://127.0.0.1")
    ):
        print(
            "chetaavni: relay http par hai, token khule me jayega — https istemal karo",
            file=sys.stderr,
        )
    return relay, token


class RelayTransientError(Exception):
    """Relay tak pahunchne me asthaayi adchan (network/timeout/502-504).

    Sirf padhne wale command (screen/status/screenshot) is par dobara
    koshish karte hain; tap/type/send jaise command kabhi dobara nahi
    bheje jate — dohraane par nuksaan ho sakta hai (do baar Send!)."""


def request(method, path, body=None, timeout_s=45, raise_transient=False):
    relay, token = config()
    data = None
    headers = {"Authorization": f"Bearer {token}", "User-Agent": "HarkPhoneHelper/1.0"}
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(
        relay + path, data=data, headers=headers, method=method
    )
    try:
        # Relay command ka jawab timeout_ms tak rokta hai, isliye thoda zyada.
        with urllib.request.urlopen(req, timeout=timeout_s) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", "replace")
        try:
            return e.code, json.loads(raw)
        except json.JSONDecodeError:
            return e.code, {"ok": False, "error": raw or e.reason}
    except urllib.error.URLError as e:
        if raise_transient:
            raise RelayTransientError(f"relay tak nahi pahunche: {e.reason}")
        fail(f"relay tak nahi pahunche ({relay}): {e.reason}")
    except (TimeoutError, ConnectionError, http.client.HTTPException, OSError) as e:
        if raise_transient:
            raise RelayTransientError(f"relay ne samay par jawab nahi diya ({e})")
        fail("relay ne samay par jawab nahi diya")


def ensure_ok(status, data):
    if not data.get("ok"):
        message = data.get("error") or f"relay ne HTTP {status} diya"
        # Phone error ke saath candidates/diff aaye hon to woh bhi dikhao.
        if isinstance(data.get("result"), (dict, list)):
            print(json.dumps(data["result"], ensure_ascii=False, indent=2),
                  file=sys.stderr)
        fail(f"{message} (HTTP {status})")
    return data


def print_json(value):
    print(json.dumps(value, ensure_ascii=False, indent=2))


# Sirf ye padhne wale command dobara bheje ja sakte hain — inke dohraane
# se phone par kuch badalta nahi. Baaki sab (tap/type/scroll/back/home/
# open_app/reply/batch/file_*) ek hi baar bheje jate hain.
READ_ONLY_CMDS = {"screen", "status", "screenshot"}
READ_ONLY_ATTEMPTS = 3


def _send_command_once(device, cmd, args, timeout_ms=None):
    """Ek koshish. Asthaayi adchan par RelayTransientError, asal galti par fail."""
    body = {"device": device, "cmd": cmd, "args": args}
    timeout_s = 45
    if timeout_ms:
        body["timeout_ms"] = int(timeout_ms)
        timeout_s = int(timeout_ms) / 1000 + 15
    status, data = request("POST", "/command", body, timeout_s=timeout_s,
                           raise_transient=True)
    if not data.get("ok"):
        code = str(data.get("code") or "")
        # 502/503/504 aur command_timeout asthaayi hain; phone_offline par
        # bhi padhne wala command thodi der me phir parkha ja sakta hai.
        # Pause/accessibility jaisi asal galti dobara bhejne se nahi sudhregi.
        if status in (502, 503, 504) or code in ("command_timeout", "phone_offline"):
            raise RelayTransientError(
                data.get("error") or f"relay ne HTTP {status} diya"
            )
    ensure_ok(status, data)
    return data.get("result")


def _send_command_raw(device, cmd, args, timeout_ms=None):
    """Command bhejo. Padhne wale command par asthaayi adchan aaye to
    ruk-ruk kar kul 3 koshish; baaki command ek hi baar (kabhi dobara nahi)."""
    attempts = READ_ONLY_ATTEMPTS if cmd in READ_ONLY_CMDS else 1
    last_error = None
    for attempt in range(attempts):
        try:
            return _send_command_once(device, cmd, args, timeout_ms)
        except RelayTransientError as e:
            last_error = e
            if attempt + 1 < attempts:
                rukna = 1.0 * (attempt + 1)
                print(
                    f"[retry] {cmd} ki koshish {attempt + 1} fail ({e}); "
                    f"{rukna:.0f}s ruk kar dobara…",
                    file=sys.stderr,
                )
                time.sleep(rukna)
    fail(f"{cmd} nahi ho paya ({attempts} koshish): {last_error}")


def send_command(device, cmd, args, timeout_ms=None, record=True):
    """Phone ko command. Recording chalu ho aur command recordable ho to
    safal kadam raaste me jud jata hai (pehle/baad ki screen fingerprint
    ke saath; type ka text kabhi nahi, sirf khaali slot)."""
    rec = load_recording() if record else None
    if rec is None or cmd not in RECORDABLE_CMDS:
        if rec is not None and record and cmd in ("reply",):
            print(
                f"[record] {cmd} raaste me nahi judta (notification har baar alag hoti hai)",
                file=sys.stderr,
            )
        return _send_command_raw(device, cmd, args, timeout_ms)
    if device not in (rec.get("device"), rec.get("device_id"), rec.get("device_name")):
        print(
            f"[record] ye command dusre phone ka hai, raaste me nahi juda",
            file=sys.stderr,
        )
        return _send_command_raw(device, cmd, args, timeout_ms)
    before = fetch_screen_soft(device)
    result = _send_command_raw(device, cmd, args, timeout_ms)
    after = fetch_screen_soft(device)
    added = record_steps(rec, cmd, args, result, before, after)
    save_recording(rec)
    for step in added:
        print(
            f"[record] kadam {len(rec['steps'])}: {describe_step(step)}",
            file=sys.stderr,
        )
    return result


def need(args, count, usage):
    if len(args) < count:
        fail(f"istemal: harkphone.py {usage}", 2)


def cmd_devices(args):
    status, data = request("GET", "/devices")
    ensure_ok(status, data)
    devices = data.get("devices", [])
    if not devices:
        print("koi paired phone nahi hai")
    for d in devices:
        state = "ONLINE " if d.get("online") else "offline"
        battery = d.get("battery")
        battery_text = f"{battery}%" if battery is not None else "-"
        print(
            f"{state}  {d.get('name')}  id={d.get('device_id')}  "
            f"battery={battery_text}  android={d.get('android') or '-'}  "
            f"aakhri baar={d.get('last_seen') or '-'}"
        )
    for p in data.get("pending", []):
        print(
            f"PENDING  {p.get('name')}  id={p.get('device_id')}  "
            f"code {p.get('expires_at')} tak valid hai"
        )


def cmd_claim(args):
    need(args, 1, "claim <code>")
    code = args[0].strip()
    if len(code) != 6 or not code.isdigit():
        fail("code 6 ank ka hona chahiye", 2)
    status, data = request("POST", "/pair/claim", {"code": code})
    ensure_ok(status, data)
    print(f"jud gaya: {data.get('name')} (id={data.get('device_id')})")


def cmd_unpair(args):
    need(args, 1, "unpair <device>")
    status, data = request("POST", "/unpair", {"device": args[0]})
    ensure_ok(status, data)
    print(f"jodi tod di: {data.get('name')} (id={data.get('device_id')})")


def cmd_cmd(args):
    need(args, 2, "cmd <device> <cmd> [json-args]")
    cmd_args = {}
    if len(args) >= 3:
        try:
            cmd_args = json.loads(args[2])
        except json.JSONDecodeError as e:
            fail(f"json-args theek nahi hai: {e}", 2)
    print_json(send_command(args[0], args[1], cmd_args))


def cmd_screen(args):
    need(args, 1, "screen <device> [--bounds]")
    screen_args = {"bounds": True} if "--bounds" in args[1:] else {}
    print_json(send_command(args[0], "screen", screen_args))


def cmd_tap(args):
    need(args, 2, "tap <device> @e12 | tap <device> <x> <y> | tap <device> --text \"Label\"")
    device, rest = args[0], args[1:]
    if rest[0] == "--text":
        need(rest, 2, 'tap <device> --text "Label"')
        print_json(send_command(device, "tap", {"text": " ".join(rest[1:])}))
        return
    if rest[0].startswith("@") or (rest[0].startswith("e") and rest[0][1:].isdigit()):
        print_json(send_command(device, "tap", {"ref": rest[0]}))
        return
    need(args, 3, "tap <device> <x> <y>")
    try:
        x, y = int(rest[0]), int(rest[1])
    except ValueError:
        fail("tap ke liye @e12 jaisa ref, --text, ya x y ank chahiye", 2)
    print_json(send_command(device, "tap", {"x": x, "y": y}))


def cmd_type(args):
    need(args, 2, "type <device> [--ref @e3] <text...>")
    device, rest = args[0], args[1:]
    type_args = {}
    if rest and rest[0] == "--ref":
        need(rest, 3, "type <device> --ref @e3 <text...>")
        type_args["ref"] = rest[1]
        rest = rest[2:]
    if rest and rest[0] == "--append":
        type_args["append"] = True
        rest = rest[1:]
    if not rest:
        fail("type ke liye text chahiye", 2)
    type_args["text"] = " ".join(rest)
    print_json(send_command(device, "type", type_args))


def cmd_scroll(args):
    need(args, 1, "scroll <device> [up|down|left|right]")
    direction = args[1] if len(args) > 1 else "down"
    print_json(send_command(args[0], "scroll", {"direction": direction}))


def cmd_back(args):
    need(args, 1, "back <device>")
    print_json(send_command(args[0], "back", {}))


def cmd_home(args):
    need(args, 1, "home <device>")
    print_json(send_command(args[0], "home", {}))


def cmd_open(args):
    need(args, 2, "open <device> <app-name...>")
    print_json(
        send_command(args[0], "open_app", {"name": " ".join(args[1:])},
                     timeout_ms=20000)
    )


def cmd_wait(args):
    need(args, 3, 'wait <device> --text "..." | --gone "..." | --package <pkg>')
    device, rest = args[0], args[1:]
    wait_args = {}
    timeout_ms = 8000
    i = 0
    while i < len(rest):
        flag = rest[i]
        if flag in ("--text", "--gone", "--package", "--timeout") and i + 1 < len(rest):
            value = rest[i + 1]
            if flag == "--text":
                wait_args["text"] = value
            elif flag == "--gone":
                wait_args["text_gone"] = value
            elif flag == "--package":
                wait_args["package"] = value
            else:
                try:
                    timeout_ms = int(value)
                except ValueError:
                    fail("--timeout ms ank hona chahiye", 2)
            i += 2
        else:
            fail(f"wait ka anjaan hissa: {flag}", 2)
    if not any(k in wait_args for k in ("text", "text_gone", "package")):
        fail("wait ke liye --text, --gone ya --package chahiye", 2)
    wait_args["timeout_ms"] = timeout_ms
    result = send_command(device, "wait_for", wait_args,
                          timeout_ms=timeout_ms + 10000)
    print_json(result)
    if isinstance(result, dict) and not result.get("matched"):
        raise SystemExit(3)


def cmd_batch(args):
    need(args, 2, "batch <device> '<json steps>' | batch <device> @steps.json")
    raw = args[1]
    if raw.startswith("@"):
        with open(raw[1:], encoding="utf-8") as f:
            raw = f.read()
    try:
        parsed = json.loads(raw)
    except json.JSONDecodeError as e:
        fail(f"batch steps JSON theek nahi hai: {e}", 2)
    steps = parsed.get("steps") if isinstance(parsed, dict) else parsed
    if not isinstance(steps, list) or not steps:
        fail("batch steps ek khali-na-hone wali suchi honi chahiye", 2)
    # Relay timeout: wait_for steps ka samay + har step ka settle samay.
    budget_ms = 5000
    for step in steps:
        step_args = step.get("args", {}) if isinstance(step, dict) else {}
        budget_ms += int(step_args.get("timeout_ms", 0) or 0) + 6000
    result = send_command(args[0], "batch", {"steps": steps},
                          timeout_ms=min(budget_ms, 110000))
    print_json(result)
    if isinstance(result, dict) and not result.get("ok"):
        raise SystemExit(3)


def cmd_notifications(args):
    need(args, 1, "notifications <device>")
    print_json(send_command(args[0], "notifications", {}))


def cmd_reply(args):
    need(args, 3, "reply <device> <notif-id> <text...>")
    # Phone app notification को key/id से भी पहचानता है और सूची के
    # index से भी, इसलिए तीनों रूप भेजो — जो app को चाहिए वो उठा लेगा।
    reply_args = {
        "notification_id": args[1],
        "id": args[1],
        "key": args[1],
        "text": " ".join(args[2:]),
    }
    if args[1].isdigit():
        reply_args["index"] = int(args[1])
    print_json(send_command(args[0], "reply", reply_args))


def cmd_screenshot(args):
    need(args, 2, "screenshot <device> <outfile>")
    # Halka screenshot: 768px chauda, WebP quality 60 — jawab poora pahunche.
    result = send_command(
        args[0], "screenshot",
        {"max_width": 768, "quality": 60, "format": "webp"},
    )
    encoded = None
    if isinstance(result, dict):
        for key in ("base64", "image_base64", "screenshot_base64", "data"):
            if isinstance(result.get(key), str):
                encoded = result[key]
                break
    elif isinstance(result, str):
        encoded = result
    if not encoded:
        fail(f"phone ke jawab me screenshot base64 nahi mila: {result!r}")
    if encoded.startswith("data:") and "," in encoded:
        encoded = encoded.split(",", 1)[1]
    try:
        raw = base64.b64decode(encoded, validate=True)
    except (ValueError, base64.binascii.Error) as e:
        fail(f"screenshot base64 theek nahi hai: {e}")
    outfile = args[1]
    parent = os.path.dirname(os.path.abspath(outfile))
    os.makedirs(parent, exist_ok=True)
    with open(outfile, "wb") as f:
        f.write(raw)
    print(f"screenshot likh diya: {outfile} ({len(raw)} bytes)")
    if isinstance(result, dict) and result.get("format"):
        print(
            f"format={result['format']} tasveer={result.get('width')}x"
            f"{result.get('height')} screen={result.get('screen_width')}x"
            f"{result.get('screen_height')} scale_x={result.get('scale_x')} "
            f"scale_y={result.get('scale_y')} "
            f"(tap_x = image_x * scale_x)"
        )
        ext = os.path.splitext(outfile)[1].lower().lstrip(".")
        fmt = str(result["format"]).lower()
        if ext and ext != fmt and not (ext == "jpg" and fmt == "jpeg"):
            print(
                f"chetaavni: file ka extension .{ext} hai par tasveer {fmt} hai",
                file=sys.stderr,
            )



# ---------------------------------------------------------------------------
# Route memory — raasta yaad rakho, ek command se dobara chalao
#
# Recording helper-side hai (phone app halka rehta hai): `record start` ke
# baad har safal tap/type/scroll/back/home/open/wait kadam state file me
# judta hai, `record stop` par poora raasta relay (DO storage) par save
# hota hai. Har kadam ke saath pehle/baad ki screen fingerprint rehti hai:
# package + app version + har line ka hash (line ka asal text nahi — screen
# par niji cheezein ho sakti hain). Tap/type ka target ref fingerprint se
# yaad rehta hai. Type kiya text KABHI record nahi hota — khaali slot
# (text1, text2...) banta hai jo replay par bhara jata hai.
#
# Replay andha nahi chalta: har kadam se pehle taazi screen fingerprint se
# milayi jati hai (package pakka + line-hash similarity). Mel na khaye to
# wahin rukta hai, taaza screen + candidates dikhata hai. Bhejne/payment
# wale kadam (label me send/pay/confirm jaisa) par hamesha ruk kar jaanch
# maangta hai. App version badla ho to raasta purana (stale) chinhit hota
# hai aur pehle replay par similarity ki seema sakht ho jati hai.
# ---------------------------------------------------------------------------

RECORDABLE_CMDS = {
    "tap", "type", "scroll", "back", "home", "open_app", "wait_for", "batch",
}
ROUTE_NAME_RE = re.compile(r"^[\w .\-]{1,64}$", re.UNICODE)
DANGER_RE = re.compile(
    r"(send|pay|confirm|submit|transfer|checkout|place\s*order|delete|"
    r"bhejo|bhugtan|भेजो|भुगतान|पुष्टि)",
    re.IGNORECASE,
)
REPLAY_SIMILARITY = 0.55        # aam haalat me screen mel ki seema
REPLAY_SIMILARITY_STALE = 0.8   # app version badla ho to sakht jaanch


def state_dir():
    path = os.environ.get("HARKPHONE_HOME", "").strip() or os.path.join(
        os.path.expanduser("~"), ".harkphone"
    )
    os.makedirs(path, exist_ok=True)
    return path


def recording_path():
    return os.path.join(state_dir(), "recording.json")


def load_recording():
    try:
        with open(recording_path(), encoding="utf-8") as f:
            rec = json.load(f)
        return rec if isinstance(rec, dict) and rec.get("name") else None
    except (OSError, json.JSONDecodeError):
        return None


def save_recording(rec):
    tmp = recording_path() + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(rec, f, ensure_ascii=False)
    os.replace(tmp, recording_path())


def clear_recording():
    try:
        os.remove(recording_path())
    except OSError:
        pass


def resolve_device(device):
    """Naam ya id se paired phone ka (device_id, name) nikalo."""
    status, data = request("GET", "/devices")
    ensure_ok(status, data)
    devices = data.get("devices", [])
    for d in devices:
        if d.get("device_id") == device:
            return d["device_id"], d.get("name") or device
    matches = [
        d for d in devices
        if str(d.get("name", "")).lower() == str(device).lower()
    ]
    if len(matches) == 1:
        return matches[0]["device_id"], matches[0].get("name") or device
    if len(matches) > 1:
        fail(f"is naam ke kai phone jude hain, device_id istemal karo: {device}")
    fail(f"is naam/id ka koi paired phone nahi hai: {device}")


def fetch_screen_soft(device):
    """Screen fingerprint ke saath; na mile (surakshit app aadi) to None.
    Recording/replay jaanch ke liye hai — asal command ki galti alag se
    saamne aayegi, isliye yahan chup-chaap None."""
    try:
        status, data = request(
            "POST",
            "/command",
            {"device": device, "cmd": "screen", "args": {"fingerprints": True}},
        )
    except SystemExit:
        return None
    if not data.get("ok") or not isinstance(data.get("result"), dict):
        return None
    return data["result"]


def _normalize_line(line):
    # Ref ank (@e12) jagah ke hisaab se badalta hai, pehchan nahi hai.
    text = re.sub(r"^@\S+\s+", "", str(line).strip())
    text = re.sub(r"\s*\[-?\d+,-?\d+,-?\d+,-?\d+\]$", "", text)
    return text


def screen_fingerprint(screen):
    """Screen jawab -> rakha jaane wala fingerprint (asal line text nahi)."""
    if not isinstance(screen, dict):
        return None
    lines = [_normalize_line(l) for l in screen.get("lines", [])]
    line_hashes = [
        hashlib.sha256(l.encode("utf-8")).hexdigest()[:12] for l in lines
    ]
    digest = hashlib.sha256(
        (str(screen.get("package", "")) + "\n" + "\n".join(lines)).encode("utf-8")
    ).hexdigest()[:16]
    return {
        "package": screen.get("package", ""),
        "app_version": screen.get("app_version", ""),
        "hash": digest,
        "line_hashes": line_hashes,
        "node_count": screen.get("node_count", len(lines)),
        "keyboard_open": bool(screen.get("keyboard_open")),
    }


def screen_similarity(fp_a, fp_b):
    """Do fingerprint ki line-hash similarity (multiset Jaccard, 0..1)."""
    if not fp_a or not fp_b:
        return 0.0
    a = Counter(fp_a.get("line_hashes", []))
    b = Counter(fp_b.get("line_hashes", []))
    if not a and not b:
        return 1.0 if fp_a.get("package") == fp_b.get("package") else 0.0
    inter = sum((a & b).values())
    union = sum((a | b).values())
    return inter / union if union else 0.0


_LINE_RE = re.compile(r'^(@\S+)\s+\[([^\]]+)\]\s+"(.*)"\s*(.*)$', re.DOTALL)


def parse_screen_line(line):
    match = _LINE_RE.match(str(line).strip())
    if not match:
        return None
    return {
        "ref": match.group(1),
        "role": match.group(2),
        "label": match.group(3),
        "suffix": match.group(4).strip(),
        "line": str(line),
    }


def target_from_screen(screen, ref=None, text=None):
    """Screen jawab se tap/type target ki pehchan: fingerprint + occurrence
    (ek jaise kai hon to kaun sa wala) + label/role."""
    if not isinstance(screen, dict):
        return {}
    parsed = [p for p in (parse_screen_line(l) for l in screen.get("lines", [])) if p]
    fingerprints = screen.get("fingerprints") or {}
    chosen = None
    if ref:
        wanted = ref if ref.startswith("@") else "@" + ref
        chosen = next((p for p in parsed if p["ref"] == wanted), None)
    elif text:
        exact = [p for p in parsed if p["label"].lower() == text.lower()]
        contains = [p for p in parsed if text.lower() in p["label"].lower()]
        pool = exact or contains
        chosen = next(
            (p for p in pool if "tap" in p["suffix"] or "type" in p["suffix"]),
            pool[0] if pool else None,
        )
    if chosen is None:
        return {}
    fingerprint = fingerprints.get(chosen["ref"], "")
    occurrence = 0
    for p in parsed:
        if p["ref"] == chosen["ref"]:
            break
        other_fp = fingerprints.get(p["ref"], "")
        if fingerprint and other_fp == fingerprint:
            occurrence += 1
        elif not fingerprint and p["label"] == chosen["label"] and p["role"] == chosen["role"]:
            occurrence += 1
    return {
        "fingerprint": fingerprint,
        "occurrence": occurrence,
        "label": chosen["label"],
        "role": chosen["role"],
    }


def is_danger_label(label):
    return bool(label and DANGER_RE.search(str(label)))


def build_step(cmd, args, result, before, after, alloc_slot):
    """Ek safal command -> raaste ka kadam. Type ka text yahan gir jata hai,
    sirf slot rehta hai. alloc_slot(field_label) -> slot naam."""
    step = {
        "cmd": cmd,
        "args": {},
        "screen_before": screen_fingerprint(before),
        "screen_after": screen_fingerprint(after),
    }
    if cmd == "tap":
        if args.get("ref"):
            target = target_from_screen(before, ref=str(args["ref"]))
        elif args.get("text"):
            target = target_from_screen(before, text=str(args["text"]))
            if not target:
                target = {"label": str(args["text"])}
        elif "x" in args and "y" in args:
            target = {}
            step["args"] = {"x": args["x"], "y": args["y"]}
            step["note"] = "coordinate tap — screen badle to ye kadam nazuk hai"
        else:
            target = {}
        if target.get("fingerprint"):
            step["args"] = {
                "fingerprint": target["fingerprint"],
                "occurrence": target.get("occurrence", 0),
            }
        elif target.get("label") and "x" not in step["args"]:
            step["args"] = {"text": target["label"]}
        if target.get("label"):
            step["label"] = target["label"]
            step["role"] = target.get("role", "")
        step["danger"] = is_danger_label(step.get("label"))
    elif cmd == "type":
        target = {}
        if args.get("ref"):
            target = target_from_screen(before, ref=str(args["ref"]))
        field = target.get("label", "")
        slot = alloc_slot(field)
        step["args"] = {"slot": slot}
        if target.get("fingerprint"):
            step["args"]["fingerprint"] = target["fingerprint"]
            step["args"]["occurrence"] = target.get("occurrence", 0)
        if args.get("append"):
            step["args"]["append"] = True
        if field:
            step["label"] = field
            step["role"] = target.get("role", "")
        step["danger"] = False
    elif cmd == "scroll":
        step["args"] = {"direction": args.get("direction", "down")}
        step["danger"] = False
    elif cmd in ("back", "home"):
        step["danger"] = False
    elif cmd == "open_app":
        result = result if isinstance(result, dict) else {}
        step["args"] = {
            "package": result.get("package") or args.get("package", ""),
            "name": result.get("label") or args.get("name", ""),
        }
        step["label"] = step["args"]["name"]
        step["danger"] = False
    elif cmd == "wait_for":
        step["args"] = {
            k: args[k]
            for k in ("text", "text_gone", "package", "timeout_ms")
            if args.get(k) not in (None, "")
        }
        step["danger"] = False
    else:
        return None
    return step


def describe_step(step):
    label = step.get("label") or ""
    extra = f' "{label}"' if label else ""
    danger = " [bhejne/payment wala kadam]" if step.get("danger") else ""
    slot = step.get("args", {}).get("slot")
    if slot:
        extra += f" <{slot}>"
    return f"{step.get('cmd')}{extra}{danger}"


def record_steps(rec, cmd, args, result, before, after):
    """Safal command ke kadam recording me jodo; jude hue kadam lautao."""
    def alloc_slot(field):
        name = f"text{len(rec.setdefault('slots', [])) + 1}"
        rec["slots"].append({"name": name, "field": field or ""})
        return name

    added = []
    if cmd == "batch":
        sub_steps = args.get("steps", []) if isinstance(args, dict) else []
        for i, sub in enumerate(sub_steps):
            if not isinstance(sub, dict):
                continue
            step = build_step(
                str(sub.get("cmd", "")),
                sub.get("args", {}) or {},
                None,
                before if i == 0 else None,
                after if i == len(sub_steps) - 1 else None,
                alloc_slot,
            )
            if step is None:
                print(
                    f"[record] batch ka {sub.get('cmd')} kadam raaste me nahi juda",
                    file=sys.stderr,
                )
                continue
            rec["steps"].append(step)
            added.append(step)
        if added:
            print(
                "[record] batch ke beech wale kadamon ki screen jaanch replay "
                "par halki rahegi (screen sirf pehle/aakhri kadam ki hai)",
                file=sys.stderr,
            )
        return added
    step = build_step(cmd, args, result, before, after, alloc_slot)
    if step is not None:
        rec["steps"].append(step)
        added.append(step)
    return added


def cmd_record(args):
    need(args, 1, "record start <device> <naam...> | record stop|status|cancel")
    action = args[0]
    if action == "start":
        need(args, 3, "record start <device> <naam...>")
        device = args[1]
        name = " ".join(args[2:]).strip()
        if not ROUTE_NAME_RE.match(name):
            fail("route ka naam 1-64 akshar ka rakho (akshar/ank/space/._-)", 2)
        existing = load_recording()
        if existing:
            fail(
                f"pehle se recording chalu hai: \"{existing['name']}\" "
                f"({len(existing.get('steps', []))} kadam). "
                "Pehle `record stop` ya `record cancel` karo."
            )
        device_id, device_name = resolve_device(device)
        rec = {
            "name": name,
            "device": device,
            "device_id": device_id,
            "device_name": device_name,
            "started_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "steps": [],
            "slots": [],
        }
        save_recording(rec)
        print(
            f"recording chalu: \"{name}\" ({device_name}). Ab tap/type/open "
            "jaise command chalao, safal kadam judte jayenge. "
            "Type kiya text record nahi hoga, khaali slot banega. "
            "Khatm par `record stop`."
        )
        return
    if action == "status":
        rec = load_recording()
        if not rec:
            print("koi recording chalu nahi hai")
            return
        print(
            f"recording: \"{rec['name']}\" phone={rec.get('device_name')} "
            f"kadam={len(rec.get('steps', []))} slots={len(rec.get('slots', []))}"
        )
        for i, step in enumerate(rec.get("steps", [])):
            print(f"  {i}. {describe_step(step)}")
        return
    if action == "cancel":
        rec = load_recording()
        clear_recording()
        print(
            f"recording radd: \"{rec['name']}\" ke {len(rec.get('steps', []))} "
            "kadam phenk diye" if rec else "koi recording chalu nahi thi"
        )
        return
    if action == "stop":
        rec = load_recording()
        if not rec:
            fail("koi recording chalu nahi hai")
        if not rec.get("steps"):
            fail("ek bhi kadam record nahi hua — pehle kuch command chalao, "
                 "ya `record cancel` karo")
        # Raaste ki mukhya app: pehla open_app, warna sabse aam package.
        package = ""
        for step in rec["steps"]:
            if step["cmd"] == "open_app" and step["args"].get("package"):
                package = step["args"]["package"]
                break
        if not package:
            packages = Counter(
                (s.get("screen_after") or s.get("screen_before") or {}).get("package", "")
                for s in rec["steps"]
            )
            packages.pop("", None)
            package = packages.most_common(1)[0][0] if packages else ""
        app_version = ""
        for step in rec["steps"]:
            for key in ("screen_after", "screen_before"):
                fp = step.get(key) or {}
                if fp.get("package") == package and fp.get("app_version"):
                    app_version = fp["app_version"]
        route = {
            "name": rec["name"],
            "device_id": rec["device_id"],
            "package": package,
            "app_version": app_version,
            "created_at": rec.get("started_at"),
            "slots": rec.get("slots", []),
            "steps": rec["steps"],
            "stale": False,
        }
        status, data = request(
            "POST",
            "/routes/put",
            {"device": rec["device_id"], "name": rec["name"], "route": route},
        )
        ensure_ok(status, data)
        clear_recording()
        danger = sum(1 for s in rec["steps"] if s.get("danger"))
        print(
            f"raasta save ho gaya: \"{rec['name']}\" "
            f"({len(rec['steps'])} kadam, app={package or '-'} "
            f"version={app_version or '-'}, slots={len(route['slots'])}, "
            f"bhejne/payment wale kadam={danger})"
        )
        if route["slots"]:
            print(
                "replay par text is kram me dena: "
                + ", ".join(
                    f"<{s['name']}>" + (f" ({s['field']})" if s.get("field") else "")
                    for s in route["slots"]
                )
            )
        return
    fail(f"record ka anjaan hissa: {action}", 2)


def fetch_routes(device=None):
    path = "/routes"
    if device:
        path += "?" + urllib.parse.urlencode({"device": device})
    status, data = request("GET", path)
    ensure_ok(status, data)
    return data.get("routes", [])


def cmd_routes(args):
    routes = fetch_routes(args[0] if args else None)
    if not routes:
        print("koi raasta save nahi hai")
        return
    for r in routes:
        stale = "  [purana: app version badla]" if r.get("stale") else ""
        print(
            f"\"{r.get('name')}\"  phone={r.get('device_name') or r.get('device_id')}  "
            f"app={r.get('package') or '-'} v{r.get('app_version') or '-'}  "
            f"kadam={r.get('step_count')}  slots={len(r.get('slots', []))}{stale}"
        )


def match_route_name(device, words):
    """Naam me space ho sakta hai: save raaston me sabse lamba mel khata
    naam chuno, baaki shabd slot text hain. Na mile to pehla shabd naam."""
    try:
        names = [r.get("name", "") for r in fetch_routes(device)]
    except SystemExit:
        names = []
    best = None
    for name in names:
        parts = name.split()
        if words[: len(parts)] == parts:
            if best is None or len(parts) > len(best.split()):
                best = name
    if best is not None:
        return best, words[len(best.split()):]
    return (words[0] if words else ""), words[1:]


def cmd_route_delete(args):
    need(args, 2, "route-delete <device> <naam...>")
    name, _ = match_route_name(args[0], args[1:])
    status, data = request(
        "POST", "/routes/delete", {"device": args[0], "name": name}
    )
    ensure_ok(status, data)
    print(f"raasta hata diya: \"{name}\"")


def route_meta(device, name, **fields):
    """Replay haalat relay par likho; fail ho to sirf chetaavni."""
    try:
        status, data = request(
            "POST", "/routes/meta", {"device": device, "name": name, **fields}
        )
        if not data.get("ok"):
            print(
                f"chetaavni: route haalat save nahi hui ({data.get('error')})",
                file=sys.stderr,
            )
    except SystemExit:
        print("chetaavni: route haalat save nahi hui", file=sys.stderr)


def verify_step_screen(step, fresh_screen, threshold):
    """Kadam se pehle taazi screen parkho. (ok, similarity, wajah)"""
    expected = step.get("screen_before")
    if not expected:
        return True, None, ""
    if step.get("cmd") == "open_app":
        # App kholna screen par nirbhar nahi hai; wahi context reset karta hai.
        return True, None, ""
    fresh_fp = screen_fingerprint(fresh_screen)
    if fresh_fp is None:
        return False, 0.0, "taazi screen padhi nahi gayi (surakshit app?)"
    if expected.get("package") and fresh_fp.get("package") != expected["package"]:
        return (
            False,
            0.0,
            f"app alag hai: ummeed {expected['package']}, "
            f"saamne {fresh_fp.get('package') or '-'}",
        )
    sim = screen_similarity(expected, fresh_fp)
    if sim < threshold:
        return (
            False,
            sim,
            f"screen mel kam hai ({sim:.0%} < {threshold:.0%}) — "
            "screen badal gayi lagti hai",
        )
    return True, sim, ""


def print_screen_for_inspection(screen, step=None):
    if not isinstance(screen, dict):
        print("taazi screen nahi mili", file=sys.stderr)
        return
    print(
        f"taaza screen: app={screen.get('package')} "
        f"v{screen.get('app_version') or '-'}",
        file=sys.stderr,
    )
    label = (step or {}).get("label", "")
    candidates = []
    for line in screen.get("lines", []):
        print(f"  {line}", file=sys.stderr)
        if label and label.lower() in str(line).lower():
            candidates.append(line)
    if candidates:
        print("candidates (label se milte-julte):", file=sys.stderr)
        for line in candidates:
            print(f"  {line}", file=sys.stderr)


def execute_route_step(device, step, slot_values):
    cmd = step.get("cmd")
    args = step.get("args", {}) or {}
    if cmd == "tap":
        if args.get("fingerprint"):
            tap_args = {
                "fingerprint": args["fingerprint"],
                "occurrence": args.get("occurrence", 0),
            }
        elif args.get("text"):
            tap_args = {"text": args["text"]}
        else:
            tap_args = {"x": args.get("x"), "y": args.get("y")}
        return send_command(device, "tap", tap_args, record=False)
    if cmd == "type":
        type_args = {"text": slot_values[args["slot"]]}
        if args.get("fingerprint"):
            type_args["fingerprint"] = args["fingerprint"]
            type_args["occurrence"] = args.get("occurrence", 0)
        if args.get("append"):
            type_args["append"] = True
        return send_command(device, "type", type_args, record=False)
    if cmd == "open_app":
        open_args = (
            {"package": args["package"]} if args.get("package")
            else {"name": args.get("name", "")}
        )
        return send_command(device, "open_app", open_args,
                            timeout_ms=20000, record=False)
    if cmd == "wait_for":
        timeout_ms = int(args.get("timeout_ms", 8000))
        return send_command(device, "wait_for", dict(args),
                            timeout_ms=timeout_ms + 10000, record=False)
    if cmd == "scroll":
        return send_command(device, "scroll",
                            {"direction": args.get("direction", "down")},
                            record=False)
    if cmd in ("back", "home"):
        return send_command(device, cmd, {}, record=False)
    fail(f"raaste me anjaan kadam hai: {cmd}")


def cmd_replay(args):
    from_step = 0
    confirm_danger = False
    positional = []
    i = 0
    while i < len(args):
        if args[i] == "--from" and i + 1 < len(args):
            try:
                from_step = int(args[i + 1])
            except ValueError:
                fail("--from ke baad kadam ank chahiye", 2)
            i += 2
        elif args[i] == "--confirm-danger":
            confirm_danger = True
            i += 1
        else:
            positional.append(args[i])
            i += 1
    need(positional, 2, "replay <device> <naam> [text...] [--from N] [--confirm-danger]")
    if load_recording():
        fail("recording chalu hai — pehle `record stop` ya `record cancel` karo")
    device = positional[0]
    name, texts = match_route_name(device, positional[1:])

    query = urllib.parse.urlencode({"device": device, "name": name})
    status, data = request("GET", f"/routes/get?{query}")
    ensure_ok(status, data)
    route = data["route"]
    steps = route.get("steps", [])
    slots = route.get("slots", [])
    if len(texts) != len(slots):
        slot_desc = ", ".join(
            f"<{s['name']}>" + (f" ({s['field']})" if s.get("field") else "")
            for s in slots
        ) or "koi slot nahi"
        fail(
            f"raaste ko {len(slots)} text chahiye ({slot_desc}), "
            f"mile {len(texts)} — kram se do: replay {device} \"{name}\" <text...>",
            2,
        )
    slot_values = {s["name"]: texts[i] for i, s in enumerate(slots)}
    if from_step < 0 or from_step >= len(steps):
        fail(f"--from {from_step} seema se bahar hai (kadam 0..{len(steps) - 1})", 2)

    threshold = REPLAY_SIMILARITY_STALE if route.get("stale") else REPLAY_SIMILARITY
    stale_mode = bool(route.get("stale"))
    if stale_mode:
        print(
            "chetaavni: raasta purana chinhit hai (app version badla tha) — "
            "screen jaanch sakht rahegi",
            file=sys.stderr,
        )
    print(f"replay: \"{name}\" kadam {from_step}..{len(steps) - 1}")

    for index in range(from_step, len(steps)):
        step = steps[index]
        fresh = fetch_screen_soft(device)
        # App version badla dikhe to raasta purana chinhit + sakht jaanch.
        if (
            fresh
            and route.get("package")
            and fresh.get("package") == route["package"]
            and route.get("app_version")
            and fresh.get("app_version")
            and fresh["app_version"] != route["app_version"]
            and not stale_mode
        ):
            stale_mode = True
            threshold = REPLAY_SIMILARITY_STALE
            print(
                f"chetaavni: app version badal gaya "
                f"({route['app_version']} -> {fresh['app_version']}) — "
                "raasta purana chinhit, jaanch sakht",
                file=sys.stderr,
            )
            route_meta(device, name, stale=True,
                       seen_app_version=fresh["app_version"])

        ok, sim, wajah = verify_step_screen(step, fresh, threshold)
        if not ok:
            print(
                f"replay ruka kadam {index} par ({describe_step(step)}): {wajah}",
                file=sys.stderr,
            )
            print_screen_for_inspection(fresh, step)
            print(
                "andha replay nahi chalega. Screen theek karke "
                f"`replay {device} \"{name}\" ... --from {index}` se aage badho, "
                "ya raasta dobara record karo.",
                file=sys.stderr,
            )
            raise SystemExit(3)

        if step.get("danger") and not confirm_danger:
            print(
                f"replay ruka kadam {index} par: {describe_step(step)} — "
                "ye bhejne/payment wala kadam hai, jaanch zaroori hai.",
                file=sys.stderr,
            )
            print_screen_for_inspection(fresh, step)
            if sys.stdin.isatty():
                jawab = input("ye kadam chalao? [y/N] ").strip().lower()
                if jawab not in ("y", "yes"):
                    print("kadam nahi chalaya, replay yahi ruka.", file=sys.stderr)
                    raise SystemExit(4)
            else:
                print(
                    "screen dekh kar pakka ho to dobara chalao: "
                    f"replay {device} \"{name}\" <text...> "
                    f"--from {index} --confirm-danger",
                    file=sys.stderr,
                )
                raise SystemExit(4)

        result = execute_route_step(device, step, slot_values)
        if step.get("cmd") == "wait_for" and isinstance(result, dict) \
                and not result.get("matched"):
            print(
                f"replay ruka kadam {index} par: wait_for ka intezaar khatm, "
                "ummeed wali cheez screen par nahi aayi",
                file=sys.stderr,
            )
            print_screen_for_inspection(fetch_screen_soft(device), step)
            raise SystemExit(3)
        sim_text = f" (screen mel {sim:.0%})" if sim is not None else ""
        print(f"  ✓ kadam {index}: {describe_step(step)}{sim_text}")

    # Aakhri kadam ke baad ki screen bhi parkho (halki chetaavni, fail nahi —
    # kaam ho chuka hai; mel kam ho to Elon ko pata chale).
    last = steps[-1] if steps else {}
    if last.get("screen_after"):
        fresh = fetch_screen_soft(device)
        fresh_fp = screen_fingerprint(fresh)
        sim = screen_similarity(last["screen_after"], fresh_fp) if fresh_fp else 0.0
        if fresh_fp and fresh_fp.get("package") == last["screen_after"].get("package") \
                and sim < threshold:
            print(
                f"chetaavni: aakhri screen ka mel kam hai ({sim:.0%}) — "
                "natija khud dekh lo",
                file=sys.stderr,
            )
            print_screen_for_inspection(fresh, last)
    route_meta(device, name, replayed_ok=True,
               **({} if stale_mode else {"stale": False}))
    print(f"replay poora: \"{name}\" ({len(steps) - from_step} kadam)")


# ---------------------------------------------------------------------------
# File transfer — sabse tez raasta: R2 + signed URL, relay beech me nahi
#
# Elon admin token se signed URL banata hai (HMAC, thodi der valid, sirf ek
# file + ek kaam ke liye). Helper aur phone R2 se seedha 8MB tukdon me,
# 4 parallel, chadhate/utaarte hain. Resume: relay status batata hai kaun
# se tukde pahunche, wahi se aage. Har tukde ka sha256 manifest me rehta
# hai, utaarne wala parkhta hai. Phone par file Downloads me utarti hai
# (MediaStore + media scan, gallery me dikhegi). Kaam ke baad R2 ki copy
# delete ho jati hai (--keep se rakho).
#
# Seema imaandaar: relay par aakar seema default 2GB hai (MAX_FILE_BYTES).
# Raftaar phone/helper ke internet par hai — GB wali file me samay lagega;
# pragati har kuch second me dikhti hai aur aakhir me asal MB/s bhi.
# ---------------------------------------------------------------------------

FILE_CHUNK_SIZE = 8 * 1024 * 1024
FILE_PARALLEL = 4


def human_bytes(n):
    n = float(n or 0)
    for unit in ("B", "KB", "MB", "GB"):
        if n < 1024 or unit == "GB":
            return f"{n:.0f}{unit}" if unit == "B" else f"{n:.1f}{unit}"
        n /= 1024
    return f"{n:.1f}GB"


class Progress:
    def __init__(self, label, total):
        self.label = label
        self.total = total or 0
        self.done = 0
        self.lock = threading.Lock()
        self.last_print = 0.0
        self.started = time.time()

    def add(self, amount):
        with self.lock:
            self.done += amount
            now = time.time()
            if now - self.last_print >= 2.0 or self.done >= self.total:
                self.last_print = now
                pct = (self.done * 100 // self.total) if self.total else 100
                elapsed = max(now - self.started, 0.001)
                speed = self.done / elapsed / (1024 * 1024)
                print(
                    f"\r{self.label}: {human_bytes(self.done)}/"
                    f"{human_bytes(self.total)} ({pct}%, {speed:.1f}MB/s)",
                    end="", file=sys.stderr, flush=True,
                )

    def finish(self):
        elapsed = max(time.time() - self.started, 0.001)
        speed = self.done / elapsed / (1024 * 1024)
        print(
            f"\r{self.label}: {human_bytes(self.done)} ho gaya "
            f"({elapsed:.1f}s, {speed:.1f}MB/s)        ",
            file=sys.stderr,
        )


def http_put_bytes(url, data, timeout_s=300):
    req = urllib.request.Request(url, data=data, method="PUT")
    req.add_header("Content-Type", "application/octet-stream")
    with urllib.request.urlopen(req, timeout=timeout_s) as resp:
        return resp.status, resp.read()


def http_get_bytes(url, timeout_s=300):
    req = urllib.request.Request(url, method="GET")
    with urllib.request.urlopen(req, timeout=timeout_s) as resp:
        return resp.read()


def _with_retries(label, fn, attempts=3):
    last_error = None
    for attempt in range(attempts):
        try:
            return fn()
        except (urllib.error.URLError, TimeoutError, OSError) as e:
            last_error = e
            if attempt + 1 < attempts:
                time.sleep(2 ** attempt)
    raise IOError(f"{label} fail ho gaya ({attempts} koshish): {last_error}")


def sign_file(op, **fields):
    status, data = request("POST", "/files/sign", {"op": op, **fields})
    ensure_ok(status, data)
    return data


def relay_file_status(key):
    query = urllib.parse.urlencode({"key": key})
    status, data = request("GET", f"/files/status?{query}")
    ensure_ok(status, data)
    return data


def upload_parts(reader, size, chunks, url_template, present=None, progress=None):
    """Tukde parallel chadhao. reader(index, length) -> bytes.
    present: {index: size} jo tukde R2 par pehle se hain (resume) — sahi
    aakar wale dobara nahi chadhte. Har tukde ka sha256 lautata hai."""
    present = present or {}
    chunk_sha = [None] * chunks

    def one(index):
        length = (
            FILE_CHUNK_SIZE if index < chunks - 1
            else size - FILE_CHUNK_SIZE * (chunks - 1)
        )
        data = reader(index, length)
        if len(data) != length:
            raise IOError(f"tukda {index}: {length} byte chahiye, {len(data)} mile")
        chunk_sha[index] = hashlib.sha256(data).hexdigest()
        if present.get(index) == length:
            if progress:
                progress.add(length)
            return index
        url = url_template.replace("{index}", str(index))
        _with_retries(f"tukda {index} chadhana", lambda: http_put_bytes(url, data))
        if progress:
            progress.add(length)
        return index

    with ThreadPoolExecutor(max_workers=FILE_PARALLEL) as pool:
        futures = [pool.submit(one, i) for i in range(chunks)]
        for future in as_completed(futures):
            future.result()  # galti yahi saamne aayegi
    return chunk_sha


def download_parts(url_template, manifest, outfile, progress=None):
    """Tukde parallel utaaro, sahi jagah likho, sha256 parkho.
    Beech me ruke to <outfile>.part + sidecar se resume hota hai."""
    size = manifest["size"]
    chunks = manifest["chunks"]
    chunk_sha = manifest.get("chunk_sha256") or []
    part_path = outfile + ".part"
    sidecar_path = outfile + ".part.json"
    done = set()
    if os.path.exists(part_path) and os.path.exists(sidecar_path):
        try:
            with open(sidecar_path, encoding="utf-8") as f:
                sidecar = json.load(f)
            if sidecar.get("key") == manifest.get("key") \
                    and sidecar.get("size") == size:
                done = {int(i) for i in sidecar.get("done", [])}
        except (OSError, json.JSONDecodeError, ValueError):
            done = set()
    parent = os.path.dirname(os.path.abspath(outfile))
    os.makedirs(parent, exist_ok=True)
    fd = os.open(part_path, os.O_RDWR | os.O_CREAT, 0o644)
    try:
        os.ftruncate(fd, size)
        lock = threading.Lock()

        def save_sidecar():
            with open(sidecar_path, "w", encoding="utf-8") as f:
                json.dump(
                    {"key": manifest.get("key"), "size": size,
                     "done": sorted(done)},
                    f,
                )

        def one(index):
            length = (
                FILE_CHUNK_SIZE if index < chunks - 1
                else size - FILE_CHUNK_SIZE * (chunks - 1)
            )
            if index in done:
                if progress:
                    progress.add(length)
                return index
            url = url_template.replace("{index}", str(index))
            data = _with_retries(
                f"tukda {index} utaarna", lambda: http_get_bytes(url)
            )
            if len(data) != length:
                raise IOError(
                    f"tukda {index}: {length} byte chahiye, {len(data)} mile"
                )
            expected_sha = chunk_sha[index] if index < len(chunk_sha) else None
            if expected_sha and hashlib.sha256(data).hexdigest() != expected_sha:
                raise IOError(f"tukda {index} ka sha256 nahi mila — file bigdi hai")
            os.pwrite(fd, data, index * FILE_CHUNK_SIZE)
            with lock:
                done.add(index)
                save_sidecar()
            if progress:
                progress.add(length)
            return index

        with ThreadPoolExecutor(max_workers=FILE_PARALLEL) as pool:
            futures = [pool.submit(one, i) for i in range(chunks)]
            for future in as_completed(futures):
                future.result()
        os.fsync(fd)
    finally:
        os.close(fd)
    if os.path.getsize(part_path) != size:
        fail(f"utaari file ka aakar nahi mila ({os.path.getsize(part_path)} != {size})")
    os.replace(part_path, outfile)
    try:
        os.remove(sidecar_path)
    except OSError:
        pass


def delete_r2_file(key, keep=False):
    if keep:
        print(f"R2 par copy rakhi hai (--keep): key={key}", file=sys.stderr)
        return
    try:
        status, data = request("POST", "/files/delete", {"key": key})
        if not data.get("ok"):
            print(
                f"chetaavni: R2 copy delete nahi hui ({data.get('error')}); "
                f"key={key}",
                file=sys.stderr,
            )
    except SystemExit:
        print(f"chetaavni: R2 copy delete nahi hui; key={key}", file=sys.stderr)


def poll_phone_job(device, job_id, total, wait_timeout_s):
    """Phone ke file job ki pragati dekho jab tak ho na jaye."""
    deadline = time.time() + wait_timeout_s
    last_line = ""
    while True:
        result = send_command(device, "file_status", {"job_id": job_id},
                              record=False)
        job = result if isinstance(result, dict) else {}
        state = job.get("state", "")
        done = job.get("bytes_done", 0) or 0
        job_total = job.get("total", total) or total
        pct = (done * 100 // job_total) if job_total else 0
        line = f"phone: {state} {human_bytes(done)}/{human_bytes(job_total)} ({pct}%)"
        if line != last_line:
            print(f"\r{line}", end="", file=sys.stderr, flush=True)
            last_line = line
        if state == "done":
            print("", file=sys.stderr)
            return job
        if state == "error":
            print("", file=sys.stderr)
            fail(f"phone par file kaam fail: {job.get('error') or 'anjaan galti'}")
        if time.time() > deadline:
            print("", file=sys.stderr)
            fail(
                f"phone ka kaam {wait_timeout_s}s me poora nahi hua "
                f"(job {job_id} phone par chalta reh sakta hai; "
                f"`file-status {device} {job_id}` se dekho)"
            )
        time.sleep(2)


def default_wait_timeout(size):
    # 256KB/s ki dheemi raftaar maan kar, kam se kam 2 minute.
    return max(120, int(size / (256 * 1024)) + 60)


def parse_file_flags(args, allowed):
    flags = {}
    positional = []
    i = 0
    while i < len(args):
        if args[i] in allowed and allowed[args[i]] and i + 1 < len(args):
            flags[args[i]] = args[i + 1]
            i += 2
        elif args[i] in allowed:
            flags[args[i]] = True
            i += 1
        else:
            positional.append(args[i])
            i += 1
    return positional, flags


def cmd_send_file(args):
    positional, flags = parse_file_flags(
        args,
        {"--name": True, "--key": True, "--keep": False,
         "--no-wait": False, "--wait-timeout": True},
    )
    need(positional, 2, "send-file <device> <path> [--name X] [--key K] [--keep] [--no-wait]")
    device, path = positional[0], positional[1]
    if not os.path.isfile(path):
        fail(f"file nahi mili: {path}", 2)
    size = os.path.getsize(path)
    filename = flags.get("--name") or os.path.basename(path)
    content_type = mimetypes.guess_type(filename)[0] or "application/octet-stream"
    chunks = max(1, -(-size // FILE_CHUNK_SIZE))
    print(
        f"bhej raha hoon: {filename} ({human_bytes(size)}, {chunks} tukde) "
        f"-> {device} (R2 se seedha, relay beech me nahi)"
    )
    if size >= 1024 * 1024 * 1024:
        print(
            "chetaavni: GB wali file hai — internet ki raftaar par samay "
            "lagega, pragati dikhti rahegi",
            file=sys.stderr,
        )
    sign = sign_file("put", size=size, filename=filename,
                     **({"key": flags["--key"]} if flags.get("--key") else {}))
    key = sign["key"]
    present = {}
    if flags.get("--key"):
        status = relay_file_status(key)
        present = {p["index"]: p["size"] for p in status.get("parts", [])}
        if present:
            print(f"resume: {len(present)}/{chunks} tukde pehle se R2 par hain")

    def reader(index, length):
        with open(path, "rb") as f:
            f.seek(index * FILE_CHUNK_SIZE)
            return f.read(length)

    progress = Progress("R2 par chadhai", size)
    try:
        chunk_sha = upload_parts(reader, size, chunks, sign["url_template"],
                                 present=present, progress=progress)
    except IOError as e:
        print("", file=sys.stderr)
        fail(
            f"{e}\nresume ke liye wahi key rakho: "
            f"send-file {device} {path} --key {key}"
        )
    progress.finish()
    status, data = request(
        "POST", "/files/complete",
        {"key": key, "filename": filename, "size": size, "chunks": chunks,
         "chunk_size": FILE_CHUNK_SIZE, "content_type": content_type,
         "chunk_sha256": chunk_sha},
    )
    ensure_ok(status, data)

    print(f"R2 par taiyaar hai (key={key})")
    get_sign = sign_file("get", key=key)
    result = send_command(
        device, "file_download",
        {"key": key, "filename": filename, "size": size,
         "manifest_url": get_sign["manifest_url"],
         "url_template": get_sign["url_template"]},
        record=False,
    )
    job_id = (result or {}).get("job_id")
    if not job_id:
        fail(f"phone ne file job shuru nahi kiya: {result!r}")
    print(f"phone par utrai shuru (job {job_id}), Downloads me jayegi")
    if flags.get("--no-wait"):
        print(
            f"intezaar nahi kar raha. Haalat: file-status {device} {job_id} "
            f"(R2 key={key}, kaam ke baad delete khud karna hoga)"
        )
        return
    wait_timeout = int(flags.get("--wait-timeout") or default_wait_timeout(size))
    job = poll_phone_job(device, job_id, size, wait_timeout)
    saved = (job.get("result") or {}).get("saved_name") or filename
    print(f"ho gaya: {saved} phone ke Downloads me hai ({human_bytes(size)})")
    delete_r2_file(key, keep=bool(flags.get("--keep")))


def media_source_args(source):
    """media id (123 / img:123 / vid:123) ya path -> phone command args."""
    if source.startswith("img:") and source[4:].isdigit():
        return {"media_id": int(source[4:]), "media_kind": "image"}
    if source.startswith("vid:") and source[4:].isdigit():
        return {"media_id": int(source[4:]), "media_kind": "video"}
    if source.isdigit():
        return {"media_id": int(source)}
    if "/" in source:
        return {"path": source}
    fail(
        "source media id (123, img:123, vid:123) ya phone ka path "
        "(/storage/emulated/0/Download/...) hona chahiye",
        2,
    )


def cmd_get_file(args):
    positional, flags = parse_file_flags(
        args, {"--keep": False, "--wait-timeout": True}
    )
    need(positional, 3, "get-file <device> <media-id|/path> <outfile> [--keep]")
    device, source, outfile = positional[0], positional[1], positional[2]
    source_args = media_source_args(source)
    info = send_command(device, "file_info", source_args, record=False)
    if not isinstance(info, dict) or "size" not in info:
        fail(f"phone se file jaankari nahi mili: {info!r}")
    size = int(info["size"])
    filename = info.get("filename") or os.path.basename(outfile)
    content_type = info.get("content_type") or "application/octet-stream"
    chunks = max(1, -(-size // FILE_CHUNK_SIZE))
    print(
        f"le raha hoon: {filename} ({human_bytes(size)}, {chunks} tukde) "
        f"<- {device} (R2 se seedha)"
    )
    if size >= 1024 * 1024 * 1024:
        print(
            "chetaavni: GB wali file hai — samay lagega, pragati dikhti rahegi",
            file=sys.stderr,
        )
    sign = sign_file("put", size=size, filename=filename)
    key = sign["key"]
    print(f"R2 jagah taiyaar hai (key={key})")
    result = send_command(
        device, "file_upload",
        {**source_args, "key": key, "url_template": sign["url_template"],
         "complete_url": sign["complete_url"], "chunk_size": FILE_CHUNK_SIZE},
        record=False,
    )
    job_id = (result or {}).get("job_id")
    if not job_id:
        fail(f"phone ne file job shuru nahi kiya: {result!r}")
    wait_timeout = int(flags.get("--wait-timeout") or default_wait_timeout(size))
    poll_phone_job(device, job_id, size, wait_timeout)

    get_sign = sign_file("get", key=key)
    status = relay_file_status(key)
    manifest = status.get("manifest")
    if not manifest:
        fail("phone ki chadhai ke baad manifest nahi mila — file adhoori hai")
    progress = Progress("R2 se utrai", size)
    try:
        download_parts(get_sign["url_template"], manifest, outfile,
                       progress=progress)
    except IOError as e:
        print("", file=sys.stderr)
        fail(f"{e}\nR2 par copy rakhi hai (key={key}), dobara koshish par resume hoga")
    progress.finish()
    print(f"ho gaya: {outfile} ({human_bytes(size)}, sha256 parkha gaya)")
    delete_r2_file(key, keep=bool(flags.get("--keep")))


def cmd_media(args):
    positional, flags = parse_file_flags(
        args, {"--limit": True, "--type": True}
    )
    need(positional, 1, "media <device> [--limit N] [--type image|video|all]")
    media_args = {
        "limit": int(flags.get("--limit") or 50),
        "type": flags.get("--type") or "all",
    }
    result = send_command(positional[0], "media_list", media_args, record=False)
    items = (result or {}).get("items", []) if isinstance(result, dict) else []
    if not items:
        print("koi photo/video nahi mila (media permission hai?)")
        return
    for item in items:
        kind = "img" if item.get("kind") == "image" else "vid"
        print(
            f"{kind}:{item.get('id')}  {item.get('name')}  "
            f"{human_bytes(item.get('size', 0))}  {item.get('date_added', '')}"
        )
    print(f"kul {len(items)} — lene ke liye: get-file <device> img:<id> <outfile>")


def cmd_file_info(args):
    need(args, 2, "file-info <device> <media-id|/path>")
    print_json(send_command(args[0], "file_info", media_source_args(args[1]),
                            record=False))


def cmd_file_status(args):
    need(args, 1, "file-status <device> [job-id]")
    status_args = {"job_id": args[1]} if len(args) > 1 else {}
    print_json(send_command(args[0], "file_status", status_args, record=False))


COMMANDS = {
    "devices": cmd_devices,
    "claim": cmd_claim,
    "unpair": cmd_unpair,
    "cmd": cmd_cmd,
    "screen": cmd_screen,
    "tap": cmd_tap,
    "type": cmd_type,
    "scroll": cmd_scroll,
    "back": cmd_back,
    "home": cmd_home,
    "open": cmd_open,
    "wait": cmd_wait,
    "wait_for": cmd_wait,
    "batch": cmd_batch,
    "notifications": cmd_notifications,
    "record": cmd_record,
    "routes": cmd_routes,
    "route-delete": cmd_route_delete,
    "replay": cmd_replay,
    "send-file": cmd_send_file,
    "get-file": cmd_get_file,
    "media": cmd_media,
    "file-info": cmd_file_info,
    "file-status": cmd_file_status,
    "reply": cmd_reply,
    "screenshot": cmd_screenshot,
}


def main(argv):
    if not argv or argv[0] in ("-h", "--help", "help"):
        print(USAGE)
        return 0 if argv else 2
    handler = COMMANDS.get(argv[0])
    if handler is None:
        print(USAGE, file=sys.stderr)
        fail(f"anjaan command: {argv[0]}", 2)
    handler(argv[1:])
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
