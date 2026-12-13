# HarkPhone — relay + Elon helper

HarkPhone Abhijit ke phone-control app ka relay hai: phone WebSocket से
Cloudflare Worker (Durable Object `PhoneHub`) से जुड़ता है, और Elon
helper से admin token के साथ command भेजता है। कोई dependency नहीं,
कोई बाहरी tracker/log नहीं, CORS नहीं (browser नहीं आएगा)।

```
phone app ──WebSocket──▶ relay (Worker + PhoneHub DO) ◀──HTTPS── harkphone.py (Elon)
```

## Files

| File | काम |
|---|---|
| `relay/src/index.js` | Worker + `PhoneHub` Durable Object (सारा logic) |
| `relay/wrangler.toml` | DO binding `PHONE_HUB` + migration `v1` + R2 binding `FILES` |
| `relay/test/relay.test.mjs` | local test (नकली WebSocket/storage/R2) |
| `relay/package.json` | `npm test` / `wrangler dev` / `wrangler deploy` |
| `helper/harkphone.py` | Elon helper, Python 3, सिर्फ stdlib |
| `helper/test_harkphone.py` | helper local test (route jaanch + file tukde/resume) |
| `android/.../FileTransfer.kt` | phone par media suchi + R2 chunk download/upload job |

## Deploy (Elon करेगा)

```bash
cd ~/workspace/harkphone/relay
# 1) लंबा random admin token बनाकर secret में दो (नाम: ADMIN_TOKEN)
wrangler secret put ADMIN_TOKEN
# 2) file transfer ke liye R2 bucket banao (ek hi baar)
wrangler r2 bucket create harkphone-files
#    salah: bucket par lifecycle rule lagao (jaise 7 din me delete),
#    taaki bhooli hui file padi na rahe
# 3) deploy — पहली बार migration v1 PhoneHub class बना देगी
wrangler deploy
# 4) जाँच:  curl https://<worker-url>/health   → {"ok":true,"service":"harkphone-relay"}
```

`cf` CLI से भी वही काम होगा; ज़रूरी चीज़ें बस इतनी हैं: Worker
`harkphone-relay`, DO binding `PHONE_HUB` → class `PhoneHub`,
migration `new_sqlite_classes = ["PhoneHub"]`, और secret `ADMIN_TOKEN`।
चाहो तो var `COMMAND_TIMEOUT_MS` से command इंतज़ार बदल सकते हो
(default 30000)।

Helper के लिए env:

```bash
export HARKPHONE_RELAY="https://harkphone-relay.<account>.workers.dev"
export HARKPHONE_TOKEN="<wahi ADMIN_TOKEN>"
python3 ~/workspace/harkphone/helper/harkphone.py devices
```

## Pairing का क्रम

1. Phone app एक `device_id` (स्थायी), एक लंबा `secret` (कम से कम 16
   अक्षर, phone पर ही रखा रहे) और 6 अंकों का `code` बनाता है, code
   screen पर दिखाता है।
2. Phone `GET /device` WebSocket खोलकर पहला message भेजता है:
   `{"type":"pair","code":"123456","device_id":"...","secret":"...","name":"Pixel","battery":82,"android":"15"}`
   Relay जवाब देता है `{"type":"pair_pending","expires_at":"...","expires_in_seconds":600}`।
   Code **10 मिनट** valid है और phone को जुड़ा रहना है; समय निकल जाए
   तो phone नया code बनाकर दोबारा pair भेजे।
3. Elon helper से claim करता है: `harkphone.py claim 123456`
   (relay पर `POST /pair/claim`, admin token ज़रूरी)।
4. Relay device को पक्का जोड़ता है — storage में सिर्फ secret का
   **SHA-256 hash** रहता है, secret साफ़ रूप में कभी नहीं — और phone
   को `{"type":"paired","device_id":"...","name":"Pixel"}` भेजता है।
   वही socket अब command लेने के लिए तैयार है। Code एक ही बार चलता है।
5. अगली बार phone सीधे hello भेजता है:
   `{"type":"hello","device_id":"...","secret":"...","name":"Pixel","battery":55,"android":"15"}`
   Hash मिले तो `{"type":"hello_ok",...}`, न मिले तो error
   (`bad_secret` / `not_paired`) और socket बंद।

पहला message 15 second में न आए, या pair/hello के अलावा कुछ आए, तो
relay socket बंद कर देता है। एक device का एक ही ज़िंदा socket रहता
है — नया hello पुराने socket को `{"type":"replaced"}` भेजकर बंद करता है।

## Elon के रास्ते (सब पर `Authorization: Bearer <ADMIN_TOKEN>`)

| रास्ता | काम | जवाब |
|---|---|---|
| `GET /devices` | paired phone की सूची + pending pair | `{ok, devices:[{device_id,name,online,battery,android,paired_at,last_seen}], pending:[...]}` |
| `POST /pair/claim` `{code}` | जोड़ी पक्की करो | `{ok, device_id, name, paired_at}`; गलत code 404 `code_not_found`, पुराना 410 `code_expired` |
| `POST /command` `{device_id\|name\|device, cmd, args}` | phone को command, जवाब का इंतज़ार (30s) | `{ok, id, device_id, result}` |
| `POST /unpair` `{device_id}` | जोड़ी तोड़ो, socket बंद, उस phone के raaste भी saaf | `{ok, device_id, name}` |
| `GET /routes[?device=]` | raaston ki suchi (meta, steps nahi) | `{ok, routes:[...]}` |
| `GET /routes/get?device=&name=` | poora raasta | `{ok, route}` |
| `POST /routes/put` `{device, name, route}` | raasta save (type kadam me asal text ho to 400) | `{ok, route: meta}` |
| `POST /routes/delete` `{device, name}` | raasta hatao | `{ok, device_id, name}` |
| `POST /routes/meta` `{device, name, stale?, seen_app_version?, replayed_ok?}` | replay haalat likho | `{ok, route: meta}` |
| `POST /files/sign` `{op:"put"\|"get", size?, key?, ttl_s?}` | signed chunk URL banao (HMAC, default 2 ghante, zyada se zyada 24) | `{ok, key, chunk_size, chunks, url_template, status_url, complete_url\|manifest_url}` |
| `POST /files/delete` `{key}` | R2 se file ke tukde + manifest saaf | `{ok, key, deleted}` |
| `GET /health` | बिना token की जाँच | `{ok:true, service:"harkphone-relay"}` |

File ke signed-token raaste (admin token nahi, sirf usi file ka token):
`PUT|GET /files/blob/<key>/<index>?t=...` (8MB tukda),
`GET /files/status?key=&t=...` (kaun se tukde pahunche — resume),
`GET /files/manifest?key=&t=...`, `POST /files/complete?t=...`
(saare tukde sahi aakar ke hon tabhi manifest banta hai).
Token galat/purana/dusri file ka ho to 401; put token se get nahi hota.

`/command` की गलतियाँ: device न मिले तो 404 `device_not_found`, एक
नाम के कई phone हों तो 409 `ambiguous_device` (candidates के साथ),
phone offline हो तो **409 `phone_offline` — "phone offline hai"**,
phone जवाब न दे तो 504 `command_timeout`, phone खुद error दे तो
502 `phone_error`। नाम से चुनने में बड़े-छोटे अक्षर का फ़र्क़ नहीं पड़ता।
Token गलत/गायब हो तो 401; relay पर `ADMIN_TOKEN` secret ही न हो तो
500 (fail-closed)।

## Phone को मिलने वाले command और उसका जवाब

Relay phone को भेजता है: `{"id":"<uuid>","cmd":"tap","args":{"x":10,"y":20}}`

Phone उसी `id` के साथ जवाब दे:

```json
{"id":"<uuid>","ok":true,"result":{ ... }}
{"id":"<uuid>","ok":false,"error":"screen band hai"}
```

Helper के सुविधा-command ये `cmd`/`args` बनाते हैं — phone app को
इन्हीं नामों पर काम करना है:

| Helper | `cmd` | `args` | `result` में अपेक्षित |
|---|---|---|---|
| `screen <device>` | `screen` | `{}` | screen की जानकारी (JSON, जैसा app दे) |
| `tap <device> <x> <y>` | `tap` | `{x, y}` | कोई भी JSON |
| `type <device> <text>` | `type` | `{text}` | कोई भी JSON |
| `notifications <device>` | `notifications` | `{}` | notification सूची (हर एक का id समेत) |
| `reply <device> <notif-id> <text>` | `reply` | `{notification_id, id, key, text}` (अंक हो तो `index` भी) | कोई भी JSON |
| `screenshot <device> <outfile>` | `screenshot` | `{max_width:768, quality:60, format:"webp"}` | `{base64: "...", format: "webp", width, height, screen_width, screen_height, scale_x, scale_y}` |
| `media <device>` | `media_list` | `{limit, type}` | `{count, items:[{id,kind,name,size,date_added,mime_type}], permission}` |
| `file-info <device> <src>` | `file_info` | `{media_id, media_kind?}` ya `{path}` | `{filename, size, content_type}` |
| `send-file` (andar) | `file_download` | `{key, filename, size, manifest_url, url_template}` | `{job_id, state}` |
| `get-file` (andar) | `file_upload` | `{media_id\|path, key, url_template, complete_url, chunk_size}` | `{job_id, state, filename, size}` |
| `file-status <device> [job]` | `file_status` | `{job_id?}` | `{job_id, kind, state, bytes_done, total, result?}` ya `{jobs:[...]}` |

इसके अलावा phone कभी भी `{"type":"status","battery":55}` या
`{"type":"ping"}` भेज सकता है; relay battery/last_seen ताज़ा करके
`{"type":"pong"}` देता है। Relay की तरफ़ से आने वाले अन्य message:
`pair_pending`, `paired`, `hello_ok`, `unpaired`, `replaced`,
और `{"type":"error","code":"...","error":"..."}`।

## Helper commands

```bash
harkphone.py devices
harkphone.py claim <code>
harkphone.py unpair <device>
harkphone.py cmd <device> <cmd> [json-args]
harkphone.py screen|notifications <device>
harkphone.py tap <device> <x> <y>
harkphone.py type <device> <text...>
harkphone.py reply <device> <notif-id> <text...>
harkphone.py screenshot <device> <outfile>
harkphone.py record start <device> <naam...> | record stop|status|cancel
harkphone.py routes [device]
harkphone.py route-delete <device> <naam...>
harkphone.py replay <device> <naam> [text...] [--from N] [--confirm-danger]
harkphone.py send-file <device> <path> [--name X] [--key K] [--keep] [--no-wait]
harkphone.py get-file <device> <media-id|img:id|vid:id|/path> <outfile> [--keep]
harkphone.py media <device> [--limit N] [--type image|video|all]
harkphone.py file-info <device> <media-id|/path>
harkphone.py file-status <device> [job-id]
```

`<device>` नाम या device_id, दोनों चलेगा। Screenshot का base64 file
में उतरता है (data-URL prefix हो तो वह भी संभलता है)।

## Screen / action protocol (P0 tez roop)

`screen` pruned ek-line tree deta hai — invisible node, khali dabbe aur
single-child chain hat jate hain, bachche ka label clickable parent par
uth jata hai (hoist), keyboard ek line me simat jata hai, aur bounds
jawab me nahi aate (phone par ref ke saath yaad rehte hain;
`{"bounds":true}` maangne par hi aate hain). Password text kabhi nahi aata.

```json
{"package":"com.example.app","node_count":3,"keyboard_open":false,
 "lines":["@e0 [input] \"Search\" type focused",
          "@e1 [button] \"Send\" tap",
          "@kb [keyboard] \"keyboard open\""]}
```

- `tap {"ref":"@e1"}` — ref taaze tree me fingerprint (label+class+package+role)
  se dobara milta hai; na mile to error ke saath `result.candidates` aur
  taaza `result.diff` aata hai. `tap {"index":1}`, `tap {"text":"Send"}` aur
  `tap {"x":..,"y":..}` bhi chalte hain. Node-first: `ACTION_CLICK` pehle,
  gesture fallback. `type {"text":..,"ref":"@e0"}` SET_TEXT pehle karta hai;
  `scroll` node action pehle, swipe fallback.
- Har action (`tap/type/scroll/back/home/open_app`) ke jawab me verdict +
  `settled` + `diff` (`+ naya`, `- gaya`, `~ badla` ek-line suchi) aata hai.
  Settle event-debounce se parkha jata hai (event shaant hone tak, adhiktam
  seema ke saath) — fixed sleep nahi. Lagataar hilti screen par
  `settled:false` imaandaari se aata hai.
- `wait_for {"text":"Search","timeout_ms":8000}` (ya `text_gone` / `package`):
  milne par `{matched:true, settled, diff}`; timeout par error nahi,
  `{matched:false, settled:false, timeout:true}`.
- `batch {"steps":[{"cmd":"tap","args":{"ref":"@e0"}},
  {"cmd":"wait_for","args":{"text":"Results"}},
  {"cmd":"type","args":{"text":"hello"}},
  {"cmd":"tap","args":{"text":"Send"}}]}` — steps phone par kram se chalte
  hain; jawab me har step ka verdict + sirf antim diff. Step fail ho ya
  `wait_for` timeout ho to batch wahi rukta hai (`ok:false`, `stopped_at`).
  Lambe batch/wait ke liye relay `/command` me `timeout_ms` (1s–120s) de
  sakte ho; helper ye khud hisaab karke bhejta hai.
- `screenshot` default WebP quality 60, 768px chauda, sirf maangne par.
  Aakar bandha hai (380KB): bhari nikle to quality/chaudi ghata kar
  dobara banta hai, taaki base64 jawab relay se poora pahunche.
  Glow/floating button tasveer me nahi aate (pal bhar chhup jate hain).
  Jawab me coordinate contract hai: `width/height` (tasveer),
  `screen_width/screen_height` (asal), `scale_x/scale_y` —
  `tap_x = image_x * scale_x`. Base64 hi hai (binary frame baaki hai).
- Relay: phone OkHttp protocol-ping 25s par bhejta hai; DO hibernation me
  exact `{"type":"ping"}` ka auto-pong bina jaage milta hai
  (`setWebSocketAutoResponse`). Ek hi hub DO rakha hai, jaan-boojhkar:
  pairing-code claim aur naam se phone-khoj ek DO me hi chalta hai;
  ek DO per phone ke liye registry DO + judte samay DO-pata chahiye hoga.
  Hub `locationHint:"apac"` ke saath banta hai (sirf pehli baar lagta hai).
- Foreground service `specialUse` type ki hai (`dataSync` ki samay-seema
  nahi lagti), manifest me subtype property ke saath. App me Setup Health
  hissa hai: Accessibility / Notification / Battery-whitelist haalat ek
  jagah, battery chhoot maangne ka button, aur brand
  (`Build.MANUFACTURER`) ke hisaab se ek-line salah.
- Route memory ke liye screen jawab me `app_version` hamesha aata hai;
  `screen {"fingerprints":true}` par `fingerprints` map (ref →
  `package|class|role|label`) bhi. `tap`/`type`
  `{"fingerprint":"...","occurrence":0}` lete hain — taaze tree me wahi
  node, na mile to error + candidates (andha tap nahi).

Helper ke naye command: `tap <device> @e12`, `tap <device> --text "Send"`,
`type <device> --ref @e0 <text>`, `screen <device> --bounds`,
`scroll/back/home/open`, `wait <device> --text "..."`,
`batch <device> '<json steps>'` ya `batch <device> @steps.json`.

## Route memory — raasta yaad rakho, ek command se chalao

Recording **helper-side** hai (phone app halka rehta hai); raaste relay ke
DO storage me phone ke hisaab se rehte hain (`route:<device_id>:<naam>`),
jodi todne par saaf ho jate hain.

```bash
harkphone.py record start Pixel "whatsapp bhejo"
harkphone.py open Pixel WhatsApp
harkphone.py tap Pixel @e5
harkphone.py type Pixel --ref @e0 "hello dost"   # text record NAHI hoga
harkphone.py tap Pixel --text Send
harkphone.py record stop
# agli baar ek command:
harkphone.py replay Pixel "whatsapp bhejo" "dusra sandesh"
```

- Har kadam ke saath: app package + version, pehle/baad ki **screen
  fingerprint** (package + har line ka hash — line ka asal text nahi,
  screen par niji cheezein ho sakti hain), aur action ki pehchan —
  tap/type ka target **ref fingerprint** (package|class|role|label) +
  occurrence (ek jaise kai hon to kaun sa wala). Coordinate tap bhi
  record hota hai par nazuk chinhit rehta hai.
- **Type kiya text kabhi record nahi hota** — khaali slot (`text1`,
  `text2`...) banta hai; replay par `text...` kram se bharte hain.
  Relay bhi type kadam me asal text wala raasta lene se mana karta hai.
- Replay **andha nahi chalta**: har kadam se pehle taazi screen
  fingerprint se milayi jati hai (package pakka + line-hash similarity
  ≥55%). Mel na khaye to wahin rukta hai (exit 3), taaza screen +
  label se milte candidates dikhata hai; screen theek karke
  `--from <kadam>` se aage badho. `open_app` kadam screen-jaanch se
  bahar hai (wahi context reset karta hai).
- **Bhejne/payment wale kadam** (label me send/pay/confirm/submit/
  transfer/delete jaisa) par replay hamesha ruk kar jaanch maangta hai
  (exit 4): taaza screen dikhta hai, terminal ho to wahin haan/na,
  warna screen dekh kar `--from N --confirm-danger` se dobara chalao.
- **App version badle** to raasta purana (stale) chinhit hota hai aur
  pehle replay par similarity seema sakht (≥80%) ho jati hai; safal
  replay par stale saaf + samay/ginti likh jati hai.
- Seema: ek raasta ≤200 kadam, ≤256KB; naam 1–64 akshar. `batch` ke
  kadam bhi judte hain, par beech wale kadamon ki screen sirf pehle/
  aakhri ki hoti hai (jaanch halki — helper chetaavni deta hai).
  `reply` record nahi hota (notification har baar alag hoti hai).
- Phone side sirf itna juda hai: `screen {"fingerprints":true}` par
  ref→fingerprint map + har screen jawab me `app_version`, aur
  `tap`/`type` me `{fingerprint, occurrence}` (na mile to error +
  candidates, andha tap nahi). Recording haalat helper ki state file
  (`~/.harkphone/recording.json`, `HARKPHONE_HOME` se badle) me rehti hai.

## File transfer — sabse tez raasta (R2 + signed URL)

File relay/DO/WebSocket se **kabhi nahi guzregi**. Elon admin token se
signed URL banata hai (HMAC token, default 2 ghante, zyada se zyada 24,
sirf ek file + ek kaam ke liye; phone ko admin token kabhi nahi milta).
Helper aur phone R2 se seedha **8MB tukdon me, 4 parallel** chadhate/
utaarte hain; har tukde ka sha256 manifest me rehta hai aur utaarne
wala parkhta hai. **Resume**: status batata hai kaun se tukde pahunche,
wahi se aage (`send-file --key <key>`; `get-file` me local `.part`
sidecar se). Kaam ke baad R2 ki copy delete ho jati hai (`--keep` se rakho).

```bash
harkphone.py send-file Pixel ~/video.mp4        # -> phone ke Downloads me
harkphone.py media Pixel --limit 20             # taaza photo/video suchi
harkphone.py get-file Pixel vid:123 ~/video.mp4 # phone se yahan
harkphone.py get-file Pixel /storage/emulated/0/Download/report.pdf ~/report.pdf
```

- Elon → phone: helper R2 par chadhata hai, phone ko `file_download`
  command jata hai, phone signed URL se seedha **Downloads** me utaarta
  hai (MediaStore, Android 10+ bina permission) + media scan, taaki
  photo/video gallery me dikhe. Ek hi naam ki file ho to asal saved
  naam jawab me aata hai.
- Phone → Elon: `media_list` (naam, aakar, tareekh, id) se chuno ya
  path do; `file_upload` phone se R2 par chadhata hai, helper utaarta
  hai. Path guard: sirf Downloads/DCIM/Pictures/Movies/Documents/Music —
  app ke niji folder (`Android/data`, `Android/obb`, apna package) mana.
- Phone par download/upload **async job** hain (relay command timeout
  badi file par na mare); pragati `file_status` se milti hai, helper
  khud poll karke % dikhata hai. App band ho jaye to job gaya — R2 par
  pahunche tukde resume ke kaam aayenge.
- Permission: media padhne ke liye Android 13+ par
  `READ_MEDIA_IMAGES`/`READ_MEDIA_VIDEO`, purane par
  `READ_EXTERNAL_STORAGE` (maxSdk 32). MainActivity ke Setup Health me
  haalat + button hai; `status` command me bhi `media_images_on` /
  `media_videos_on` aata hai.
- **Seema imaandaar**: aakar seema default **2GB** (relay var
  `MAX_FILE_BYTES` se badle; tukde ≤512). Raftaar helper/phone ke
  internet par hai — **GB wali file me samay lagega** (helper pehle
  chetaavni + pragati + aakhir me asal MB/s deta hai). Signed token
  miyad ke andar hi chalega; bahut dheemi raftaar par token purana ho
  jaye to naya sign karke resume karo (tukde R2 par bache rehte hain).

## Test

```bash
cd ~/workspace/harkphone/relay && npm test
cd ~/workspace/harkphone/helper && python3 -m unittest test_harkphone -v
python3 -m py_compile ~/workspace/harkphone/helper/harkphone.py
```

Relay test (नकली WebSocket/storage/R2): pair→claim→command→जवाब, code
एक ही बार, गलत/पुराना code, hello का सही/गलत secret, offline 409,
token 401, phone error 502, unpair और timeout 504; secret साफ़ रूप में
storage में नहीं है। साथ में route memory (put/list/get/meta/delete,
type-text wala raasta mana, unpair par saaf) और file transfer
(sign→tukde put→status/resume→complete→get→delete, put/get token alag,
chhedchhaad/dusri file ka token mana, aakar seema, R2 binding na ho to
saaf 500)।

Helper test: type kadam me text nahi slot, fingerprint/occurrence/danger
pehchan, screen fingerprint me line text nahi, recording hook (dusre
phone ka kadam nahi judta), replay slot bharta hai, danger par rukta
है, screen mel na khaye to andha nahi chalta, aur nakli blob server par
chunk chadhai (retry + resume) / utrai (local resume) / jodna / sha256
bigda tukda pakda jata hai।

असली Cloudflare/phone पर जो परखेगा: WebSocketPair/101 upgrade,
hibernation के बाद attachment से हालत लौटना, DO storage का असली
बर्ताव, R2 ki asal raftaar (deploy ke baad), aur APK ke baad phone se
asli pair/hello/command, media permission, Downloads me utrai + gallery
scan, aur route replay asal app par। Kotlin yahan compile nahi hota —
APK CI (GitHub Actions) se banega, wahi pehli asal compile jaanch hai।

## v0.3.0 — screen par nishan, floating button, nayi pehchan

- **Neela glow kinara:** agent command chala raha ho to screen ke
  chaaron kinaare halki neeli roshni (dheemi pulse, touch-through),
  khatm ke ~1.5 second baad band. Sirf kaam ke samay — battery halki.
- **Floating button:** gol button screen par tairta hai, ghaseet kar
  jagah badlo (yaad rehti hai). Rang = haalat (juda neela / kaam
  chamakta neela / Pause amber / offline grey). Tap = Pause on/off
  turant, lamba dabaye = app khule. App me toggle (default ON).
  Teeno nishan Accessibility overlay
  (`TYPE_ACCESSIBILITY_OVERLAY`) se bante hain — alag "draw over
  apps" permission nahi chahiye.
- **Tap nishaan:** jahan agent tap kare wahan kuch pal gol ripple.
- **Copy button:** jodi-code ke paas, ek tap me code copy.
- **Setup Guide:** app ke andar kadam-dar-kadam checklist, permission
  ki haalat ke saath. Poora setup guide doston ke agent ke liye
  `SKILL.md` me hai.
- **Pakka jawab:** helper padhne wale command (`screen`/`status`/
  `screenshot`) asthaayi adchan par 3 baar tak dobara koshish karta
  hai; tap/type/send kabhi dobara nahi bheje jate.
- **UI/UX:** gehra kaala canvas + ek neela accent (`#3B82F6`), gol
  kone wale card, saaf typography — main screen, floating button aur
  glow ek hi pehchan me. Update load par skeleton patti.
- **Halka app:** koi asset/font download nahi, glow pulse alpha se
  (dobara draw nahi), release APK R8 minify + resource shrink se chhota.
- **Background screen** (agent peeche kaam kare, user YouTube chalaye)
  bina Shizuku/root ke poora sambhav nahi hai — research, design aur
  seema `VIRTUAL-DISPLAY.md` me hai; agle version ka raasta wahi hai.

## App update (button) aur signing

App me Setup Health ke neeche **Update check karo** button hai: GitHub
releases (`releases/latest`) se taaza tag dekhta hai, `versionName` se
tulna karta hai (tag `v0.2.0` = versionName `0.2.0` rakho), naya ho to
release ka APK `cache/updates/` me download karke FileProvider se
Android installer kholta hai (`REQUEST_INSTALL_PACKAGES`; pehli baar
user ko settings se ijazat ON karni padti hai, app wahi page khol deta
hai). Naya na ho to "sabse naya version hai" saaf bolta hai.

**Signing ki seema:** update tabhi lagega jab naye APK ki signing key
lage hue app wali hi ho. Workflow ab GitHub secrets se apni keystore
leta hai — `KEYSTORE_BASE64` (keystore file ka base64),
`KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` rakho to har build ek
hi key se sign hoga. Secrets na hon to debug key se sign hoga: APK
lagega, par update purane app par nahi chadhega (purana hata kar naya
lagana padega, jodi dobara hogi). Keystore ek baar bana kar surakshit
rakho; kho gayi to update ka raasta band.

Dusre AI agent / dost ke setup ke liye repo me `SKILL.md` hai — repo
link dete hi agent poora setup kar dega (apna relay, apna APK, jodi,
parakh).
