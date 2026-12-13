#!/usr/bin/env python3
"""Helper ka local test: route recording/replay jaanch aur file tukde
(chadhai, resume, jodna, sha256) nakli server ke saath parkhta hai.
Chalao:  python3 -m unittest test_harkphone -v   (helper folder se)

Asli R2/phone raftaar deploy + APK ke baad parkhegi; yahan sirf helper
ka hisaab parkha jata hai. Signed token ki jaanch relay test me hai.
"""

import hashlib
import importlib.util
import io
import json
import os
import sys
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

SPEC = importlib.util.spec_from_file_location(
    "harkphone", os.path.join(os.path.dirname(__file__), "harkphone.py")
)
hp = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(hp)


def screen(package="com.whatsapp", version="2.24.1", lines=None, fingerprints=None):
    lines = lines if lines is not None else [
        '@e0 [input] "Message" type',
        '@e1 [button] "Send" tap',
        '@e2 [text] "Chat" ',
    ]
    return {
        "package": package,
        "app_version": version,
        "node_count": len(lines),
        "keyboard_open": False,
        "lines": lines,
        "fingerprints": fingerprints or {
            "@e0": "com.whatsapp|EditText|input|message",
            "@e1": "com.whatsapp|Button|button|send",
            "@e2": "com.whatsapp|TextView|text|chat",
        },
    }


class RouteStepTest(unittest.TestCase):
    def test_type_kadam_me_text_nahi_slot(self):
        slots = []

        def alloc(field):
            name = f"text{len(slots) + 1}"
            slots.append({"name": name, "field": field})
            return name

        step = hp.build_step(
            "type", {"ref": "@e0", "text": "gupt sandesh 12345"}, {},
            screen(), screen(), alloc,
        )
        self.assertEqual(step["args"]["slot"], "text1")
        self.assertEqual(
            step["args"]["fingerprint"], "com.whatsapp|EditText|input|message"
        )
        self.assertNotIn("gupt sandesh", json.dumps(step))
        self.assertEqual(slots[0]["field"], "Message")

    def test_tap_fingerprint_occurrence_danger(self):
        dup = screen(
            lines=[
                '@e0 [button] "Send" tap',
                '@e1 [button] "Send" tap',
                '@e2 [button] "Pay now" tap',
            ],
            fingerprints={
                "@e0": "com.whatsapp|Button|button|send",
                "@e1": "com.whatsapp|Button|button|send",
                "@e2": "com.whatsapp|Button|button|pay now",
            },
        )
        step = hp.build_step("tap", {"ref": "@e1"}, {}, dup, dup, lambda f: "text1")
        self.assertEqual(step["args"]["occurrence"], 1)
        self.assertTrue(step["danger"])
        pay = hp.build_step("tap", {"ref": "@e2"}, {}, dup, dup, lambda f: "text1")
        self.assertTrue(pay["danger"])
        self.assertTrue(hp.is_danger_label("Confirm payment"))
        self.assertFalse(hp.is_danger_label("Settings"))

    def test_screen_fingerprint_me_line_text_nahi(self):
        fp = hp.screen_fingerprint(screen())
        self.assertEqual(fp["package"], "com.whatsapp")
        self.assertNotIn("Message", json.dumps(fp))
        # Ref ank badle to bhi fingerprint wahi (pehchan label/role hai).
        renumbered = screen(lines=[
            '@e5 [input] "Message" type',
            '@e9 [button] "Send" tap',
            '@e3 [text] "Chat" ',
        ])
        self.assertEqual(fp["hash"], hp.screen_fingerprint(renumbered)["hash"])
        self.assertEqual(
            hp.screen_similarity(fp, hp.screen_fingerprint(renumbered)), 1.0
        )

    def test_verify_mismatch_rukta_hai(self):
        step = {"cmd": "tap", "screen_before": hp.screen_fingerprint(screen())}
        ok, sim, _ = hp.verify_step_screen(step, screen(), 0.55)
        self.assertTrue(ok)
        other_app = screen(package="com.other", lines=['@e0 [text] "Alag" '])
        ok, sim, wajah = hp.verify_step_screen(step, other_app, 0.55)
        self.assertFalse(ok)
        self.assertIn("app alag", wajah)
        badli = screen(lines=[
            '@e0 [text] "Bilkul" ', '@e1 [text] "Nayi" ',
            '@e2 [text] "Screen" ', '@e3 [text] "Hai" ',
        ])
        ok, sim, wajah = hp.verify_step_screen(step, badli, 0.55)
        self.assertFalse(ok)


class ReadOnlyRetryTest(unittest.TestCase):
    """Padhne wale command dobara koshish karein; badlaav wale kabhi nahi."""

    def setUp(self):
        self.old_once = hp._send_command_once
        self.old_sleep = hp.time.sleep
        hp.time.sleep = lambda _s: None
        self.calls = []

    def tearDown(self):
        hp._send_command_once = self.old_once
        hp.time.sleep = self.old_sleep

    def test_screen_retry_se_safal(self):
        def flaky(device, cmd, args, timeout_ms=None):
            self.calls.append(cmd)
            if len(self.calls) < 3:
                raise hp.RelayTransientError("timeout")
            return {"lines": []}
        hp._send_command_once = flaky
        result = hp._send_command_raw("Pixel", "screen", {})
        self.assertEqual(result, {"lines": []})
        self.assertEqual(len(self.calls), 3)

    def test_tap_kabhi_dobara_nahi(self):
        def always_fail(device, cmd, args, timeout_ms=None):
            self.calls.append(cmd)
            raise hp.RelayTransientError("timeout")
        hp._send_command_once = always_fail
        with self.assertRaises(SystemExit):
            hp._send_command_raw("Pixel", "tap", {"ref": "@e1"})
        self.assertEqual(len(self.calls), 1)

    def test_screenshot_retry_aur_status_retry(self):
        for cmd in ("screenshot", "status"):
            self.calls = []
            def flaky(device, c, args, timeout_ms=None):
                self.calls.append(c)
                if len(self.calls) == 1:
                    raise hp.RelayTransientError("502")
                return {"ok": True}
            hp._send_command_once = flaky
            hp._send_command_raw("Pixel", cmd, {})
            self.assertEqual(len(self.calls), 2, cmd)


class RecordingHookTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.old_home = os.environ.get("HARKPHONE_HOME")
        os.environ["HARKPHONE_HOME"] = self.tmp.name
        self.old_raw = hp._send_command_raw
        self.old_fetch = hp.fetch_screen_soft
        self.screens = [screen(), screen(), screen(), screen()]
        hp.fetch_screen_soft = lambda device: self.screens.pop(0)
        hp._send_command_raw = lambda device, cmd, args, timeout_ms=None: {"ok": True}
        hp.save_recording({
            "name": "test raasta", "device": "Pixel", "device_id": "phone-1",
            "device_name": "Pixel", "steps": [], "slots": [],
        })

    def tearDown(self):
        hp._send_command_raw = self.old_raw
        hp.fetch_screen_soft = self.old_fetch
        if self.old_home is None:
            os.environ.pop("HARKPHONE_HOME", None)
        else:
            os.environ["HARKPHONE_HOME"] = self.old_home
        self.tmp.cleanup()

    def test_safal_kadam_judte_hain_text_nahi(self):
        hp.send_command("Pixel", "tap", {"ref": "@e0"})
        hp.send_command("Pixel", "type", {"ref": "@e0", "text": "mera gupt text"})
        rec = hp.load_recording()
        self.assertEqual(len(rec["steps"]), 2)
        self.assertEqual(rec["slots"], [{"name": "text1", "field": "Message"}])
        with open(hp.recording_path(), encoding="utf-8") as f:
            saved = f.read()
        self.assertNotIn("mera gupt text", saved)

    def test_dusre_phone_ka_kadam_nahi_judta(self):
        hp.send_command("Dusra", "tap", {"ref": "@e0"})
        self.assertEqual(hp.load_recording()["steps"], [])


SAMPLE_ROUTE = {
    "name": "whatsapp bhejo",
    "device_id": "phone-1",
    "package": "com.whatsapp",
    "app_version": "2.24.1",
    "slots": [{"name": "text1", "field": "Message"}],
    "stale": False,
    "steps": [
        {"cmd": "type",
         "args": {"slot": "text1",
                  "fingerprint": "com.whatsapp|EditText|input|message",
                  "occurrence": 0},
         "label": "Message", "danger": False,
         "screen_before": hp.screen_fingerprint(screen()),
         "screen_after": hp.screen_fingerprint(screen())},
        {"cmd": "tap",
         "args": {"fingerprint": "com.whatsapp|Button|button|send",
                  "occurrence": 0},
         "label": "Send", "danger": True,
         "screen_before": hp.screen_fingerprint(screen()),
         "screen_after": hp.screen_fingerprint(screen())},
    ],
}


class ReplayTest(unittest.TestCase):
    def setUp(self):
        self.old_request = hp.request
        self.old_raw = hp._send_command_raw
        self.old_fetch = hp.fetch_screen_soft
        self.old_stdin = hp.sys.stdin
        hp.sys.stdin = io.StringIO("")  # tty nahi: danger par rukna chahiye
        self.executed = []
        self.meta_calls = []
        self.fresh_screens = []

        def fake_request(method, path, body=None, timeout_s=45):
            if path.startswith("/routes/get"):
                return 200, {"ok": True, "route": json.loads(json.dumps(SAMPLE_ROUTE))}
            if path.startswith("/routes?"):
                return 200, {"ok": True, "routes": [{"name": "whatsapp bhejo"}]}
            if path == "/routes/meta":
                self.meta_calls.append(body)
                return 200, {"ok": True}
            raise AssertionError(f"anjaan request: {method} {path}")

        hp.request = fake_request
        hp._send_command_raw = lambda device, cmd, args, timeout_ms=None: (
            self.executed.append((cmd, args)) or {"ok": True}
        )
        hp.fetch_screen_soft = lambda device: (
            self.fresh_screens.pop(0) if self.fresh_screens else screen()
        )
        # Recording chalu na ho, ye pakka karo.
        self.tmp = tempfile.TemporaryDirectory()
        self.old_home = os.environ.get("HARKPHONE_HOME")
        os.environ["HARKPHONE_HOME"] = self.tmp.name

    def tearDown(self):
        hp.request = self.old_request
        hp._send_command_raw = self.old_raw
        hp.fetch_screen_soft = self.old_fetch
        hp.sys.stdin = self.old_stdin
        if self.old_home is None:
            os.environ.pop("HARKPHONE_HOME", None)
        else:
            os.environ["HARKPHONE_HOME"] = self.old_home
        self.tmp.cleanup()

    def test_replay_slot_bharta_hai_danger_confirm_se(self):
        hp.cmd_replay(
            ["Pixel", "whatsapp", "bhejo", "hello dost", "--confirm-danger"]
        )
        self.assertEqual([c for c, _ in self.executed], ["type", "tap"])
        self.assertEqual(self.executed[0][1]["text"], "hello dost")
        self.assertTrue(any(m.get("replayed_ok") for m in self.meta_calls))

    def test_danger_par_rukta_hai(self):
        with self.assertRaises(SystemExit) as ctx:
            hp.cmd_replay(["Pixel", "whatsapp", "bhejo", "hello"])
        self.assertEqual(ctx.exception.code, 4)
        # Type ho gaya, Send wala kadam NAHI chala.
        self.assertEqual([c for c, _ in self.executed], ["type"])

    def test_screen_mel_na_khaye_to_andha_nahi_chalta(self):
        self.fresh_screens = [
            screen(package="com.other", lines=['@e0 [text] "Alag app" '])
        ]
        with self.assertRaises(SystemExit) as ctx:
            hp.cmd_replay(
                ["Pixel", "whatsapp", "bhejo", "hello", "--confirm-danger"]
            )
        self.assertEqual(ctx.exception.code, 3)
        self.assertEqual(self.executed, [])

    def test_slot_text_kam_ho_to_galti(self):
        with self.assertRaises(SystemExit):
            hp.cmd_replay(["Pixel", "whatsapp", "bhejo"])
        self.assertEqual(self.executed, [])


class FakeBlobServer:
    """Nakli R2: tukde rakhta hai, ek tukda pehli baar fail karta hai."""

    def __init__(self):
        self.parts = {}
        self.put_counts = {}
        self.get_counts = {}
        self.fail_first_put = {1}
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def _index(self):
                return int(self.path.rsplit("/", 1)[1].split("?")[0])

            def do_PUT(self):
                index = self._index()
                outer.put_counts[index] = outer.put_counts.get(index, 0) + 1
                length = int(self.headers.get("Content-Length", 0))
                data = self.rfile.read(length)
                if index in outer.fail_first_put:
                    outer.fail_first_put.discard(index)
                    self.send_response(500)
                    self.end_headers()
                    return
                outer.parts[index] = data
                self.send_response(200)
                self.end_headers()
                self.wfile.write(b'{"ok":true}')

            def do_GET(self):
                index = self._index()
                outer.get_counts[index] = outer.get_counts.get(index, 0) + 1
                data = outer.parts.get(index)
                if data is None:
                    self.send_response(404)
                    self.end_headers()
                    return
                self.send_response(200)
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.template = (
            f"http://127.0.0.1:{self.server.server_address[1]}/blob/{{index}}"
        )

    def stop(self):
        self.server.shutdown()


class ChunkTransferTest(unittest.TestCase):
    def setUp(self):
        self.old_chunk = hp.FILE_CHUNK_SIZE
        hp.FILE_CHUNK_SIZE = 1024
        self.blob = FakeBlobServer()
        self.data = bytes((i * 7) % 256 for i in range(2500))  # 3 tukde
        self.chunks = 3

    def tearDown(self):
        hp.FILE_CHUNK_SIZE = self.old_chunk
        self.blob.stop()

    def reader(self, index, length):
        start = index * hp.FILE_CHUNK_SIZE
        return self.data[start:start + length]

    def test_chadhai_retry_resume_jodna_sha(self):
        # Tukda 0 pehle se R2 par hai (resume): dobara nahi chadhna chahiye.
        self.blob.parts[0] = self.data[:1024]
        sha = hp.upload_parts(
            self.reader, len(self.data), self.chunks, self.blob.template,
            present={0: 1024},
        )
        self.assertNotIn(0, self.blob.put_counts)
        # Tukda 1 pehli baar fail hua, retry se chadha.
        self.assertEqual(self.blob.put_counts[1], 2)
        joined = b"".join(self.blob.parts[i] for i in range(3))
        self.assertEqual(joined, self.data)
        self.assertEqual(
            sha[2], hashlib.sha256(self.data[2048:]).hexdigest()
        )

        # Utarai: tukda 0 local resume se, baaki server se; jod sahi bane.
        manifest = {
            "key": "f/test", "size": len(self.data), "chunks": self.chunks,
            "chunk_size": 1024, "chunk_sha256": sha,
        }
        with tempfile.TemporaryDirectory() as tmp:
            outfile = os.path.join(tmp, "out.bin")
            with open(outfile + ".part", "wb") as f:
                f.write(self.data[:1024])
                f.truncate(len(self.data))
            with open(outfile + ".part.json", "w", encoding="utf-8") as f:
                json.dump({"key": "f/test", "size": len(self.data), "done": [0]}, f)
            hp.download_parts(self.blob.template, manifest, outfile)
            self.assertNotIn(0, self.blob.get_counts)
            with open(outfile, "rb") as f:
                self.assertEqual(f.read(), self.data)
            self.assertFalse(os.path.exists(outfile + ".part"))

    def test_bigda_tukda_sha_se_pakda_jata_hai(self):
        sha = hp.upload_parts(
            self.reader, len(self.data), self.chunks, self.blob.template
        )
        self.blob.parts[1] = b"X" * 1024  # R2 par tukda bigad gaya
        manifest = {
            "key": "f/test", "size": len(self.data), "chunks": self.chunks,
            "chunk_size": 1024, "chunk_sha256": sha,
        }
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(IOError):
                hp.download_parts(
                    self.blob.template, manifest, os.path.join(tmp, "out.bin")
                )


if __name__ == "__main__":
    unittest.main()
