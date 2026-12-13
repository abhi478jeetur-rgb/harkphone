// HarkPhone relay — Cloudflare Worker + Durable Object (PhoneHub).
//
// Phone WebSocket se judta hai (GET /device), Elon helper admin token ke
// saath HTTP se command bhejta hai. Koi dependency nahi, koi bahari
// tracker/log nahi. Secret kabhi saaf roop me store nahi hota —
// sirf uska SHA-256 hash Durable Object storage me rehta hai.
//
// Protocol ka poora varnan: ../../README.md

const PAIR_TTL_MS = 10 * 60 * 1000; // pair code 10 minute valid
const FIRST_MESSAGE_TIMEOUT_MS = 15 * 1000; // bina pair/hello ke socket band
const DEFAULT_COMMAND_TIMEOUT_MS = 30 * 1000;
const MAX_PENDING_PAIRS = 20;
const MAX_ADMIN_BODY_BYTES = 1024 * 1024;
// DO (PhoneHub) tak jaane wale admin raaste: phone command + route memory.
const ADMIN_PATHS = new Set([
  "/devices",
  "/pair/claim",
  "/command",
  "/unpair",
  "/routes",
  "/routes/get",
  "/routes/put",
  "/routes/delete",
  "/routes/meta",
  "/result/piece",
]);
// File transfer Worker par hi chalta hai (R2 binding FILES), DO nahi jagta.
// /files/sign aur /files/delete sirf admin ke hain; blob/manifest/status/
// complete signed token se chalte hain (phone ke paas admin token nahi hai).
const FILE_ADMIN_PATHS = new Set(["/files/sign", "/files/delete"]);
const FILE_TOKEN_PATHS = new Set([
  "/files/manifest",
  "/files/status",
  "/files/complete",
]);

// Route memory seema: ek route zyada se zyada 200 kadam, 256KB JSON.
const MAX_ROUTE_STEPS = 200;
const MAX_ROUTE_BYTES = 256 * 1024;

// File transfer: 8MB tukde, parallel chadhai/utrai helper/phone karte hain.
// Aakar seema env MAX_FILE_BYTES se badal sakti hai (default 2GB).
const FILE_CHUNK_SIZE = 8 * 1024 * 1024;
// Bada command-jawab: relay se helper tak ek bada HTTP jawab beech me girta
// tha (asli naap: 1,369 B ke gunaank par toot). Helper `pieces: true` bheje
// to 900 B se bada nateeja gzip karke DO storage me rakho (10 min), aur
// chhota lifafa do; helper /result/piece se gine hue tukde (har ek ka
// sha256) kheenchta hai, gira tukda hi dobara.
const RESULT_INLINE_BYTES = 900;
const RESULT_CHUNK = 3072;
const RESULT_TTL_MS = 10 * 60 * 1000;
const RESULT_PART_BYTES = 96 * 1024; // storage value seema se neeche
const RELAY_FEATURES = ["result-pieces"];
const DEFAULT_MAX_FILE_BYTES = 2 * 1024 * 1024 * 1024;
const MAX_FILE_CHUNKS = 512; // 512 * 8MB = 4GB ki chhat
const DEFAULT_FILE_TOKEN_TTL_S = 2 * 60 * 60; // 2 ghante
const MAX_FILE_TOKEN_TTL_S = 24 * 60 * 60; // 24 ghante se zyada nahi

// ---------- chhote helpers ----------

async function gzipBytes(bytes) {
  const reader = new Blob([bytes]).stream().pipeThrough(new CompressionStream("gzip")).getReader();
  const parts = [];
  let total = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    parts.push(value);
    total += value.byteLength;
  }
  const out = new Uint8Array(total);
  let at = 0;
  for (const p of parts) { out.set(p, at); at += p.byteLength; }
  return out;
}

async function sha256HexBytes(bytes) {
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return [...new Uint8Array(digest)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

function bytesToB64(bytes) {
  let s = "";
  for (let i = 0; i < bytes.length; i += 0x8000) {
    s += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
  }
  return btoa(s);
}

function json(data, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { "content-type": "application/json; charset=utf-8" },
  });
}

function errorJson(status, code, error, extra = {}) {
  return json({ ok: false, code, error, ...extra }, status);
}

async function sha256Hex(text) {
  const digest = await crypto.subtle.digest(
    "SHA-256",
    new TextEncoder().encode(text),
  );
  return [...new Uint8Array(digest)]
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

// Lambai alag ho tab bhi poora loop chalao, taaki samay se andaza na lage.
function timingSafeEqual(a, b) {
  const len = Math.max(a.length, b.length);
  let diff = a.length ^ b.length;
  for (let i = 0; i < len; i++) {
    diff |= (a.charCodeAt(i) || 0) ^ (b.charCodeAt(i) || 0);
  }
  return diff === 0;
}

function isAdmin(request, env) {
  const token = env && env.ADMIN_TOKEN;
  if (!token || typeof token !== "string") return false;
  const header = request.headers.get("authorization") || "";
  if (!header.startsWith("Bearer ")) return false;
  return timingSafeEqual(header.slice("Bearer ".length), token);
}

function validDeviceId(v) {
  return typeof v === "string" && /^[A-Za-z0-9._-]{1,128}$/.test(v);
}

function cleanName(v) {
  if (typeof v !== "string") return null;
  const name = v.trim().slice(0, 100);
  return name.length > 0 ? name : null;
}

function validSecret(v) {
  return typeof v === "string" && v.length >= 16 && v.length <= 512;
}

function validCode(v) {
  return typeof v === "string" && /^\d{6}$/.test(v);
}

function cleanBattery(v) {
  return typeof v === "number" && v >= 0 && v <= 100 ? Math.round(v) : null;
}

// Device kind: phone (default, purane app) ya desktop (HarkDesktop).
function cleanKind(v) {
  return v === "desktop" ? "desktop" : "phone";
}

function cleanOs(v) {
  return typeof v === "string" && v.trim() ? v.trim().slice(0, 80) : null;
}

function cleanAndroid(v) {
  if (typeof v === "string" && v.trim()) return v.trim().slice(0, 50);
  if (typeof v === "number") return String(v);
  return null;
}

function deviceKey(deviceId) {
  return `device:${deviceId}`;
}

// Route ka naam: akshar/ank/space/._- , 64 tak. Colon/slash nahi, taaki
// storage key `route:<device_id>:<naam>` saaf banti rahe.
function validRouteName(v) {
  return (
    typeof v === "string" &&
    v.trim().length >= 1 &&
    v.trim().length <= 64 &&
    /^[\p{L}\p{N}._ -]+$/u.test(v.trim())
  );
}

function routeKey(deviceId, name) {
  return `route:${deviceId}:${name}`;
}

// ---------- file transfer: signed token (HMAC) ----------
//
// Token = base64url(payloadJSON) + "." + base64url(HMAC-SHA256(payload))
// Payload: {v:1, k:<file key>, op:"put"|"get", exp:<epoch s>,
//           chunks:<kul tukde>, chunk_size:<bytes>}
// Kunji env FILE_SECRET, na ho to ADMIN_TOKEN. Token thodi der valid hai
// aur sirf ek file + ek kaam (put ya get) ke liye hai — phone ko admin
// token kabhi nahi milta, sirf ye seemit URL milta hai.

function b64urlEncode(bytes) {
  let bin = "";
  for (const b of bytes) bin += String.fromCharCode(b);
  return btoa(bin).replaceAll("+", "-").replaceAll("/", "_").replace(/=+$/, "");
}

function b64urlDecode(text) {
  const b64 = text.replaceAll("-", "+").replaceAll("_", "/");
  const padded = b64 + "=".repeat((4 - (b64.length % 4)) % 4);
  const bin = atob(padded);
  return Uint8Array.from(bin, (c) => c.charCodeAt(0));
}

function fileSecret(env) {
  const secret = (env && (env.FILE_SECRET || env.ADMIN_TOKEN)) || null;
  return typeof secret === "string" && secret.length >= 16 ? secret : null;
}

async function hmacHex(secret, text) {
  const key = await crypto.subtle.importKey(
    "raw",
    new TextEncoder().encode(secret),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"],
  );
  const sig = await crypto.subtle.sign(
    "HMAC",
    key,
    new TextEncoder().encode(text),
  );
  return b64urlEncode(new Uint8Array(sig));
}

async function signFileToken(env, payload) {
  const secret = fileSecret(env);
  if (!secret) return null;
  const body = b64urlEncode(new TextEncoder().encode(JSON.stringify(payload)));
  const sig = await hmacHex(secret, body);
  return `${body}.${sig}`;
}

// Token parkho: sahi dastakhat, miyad ke andar, aur wahi file/kaam jiske
// liye bana tha. Kuch bhi na mile to null (caller 401 dega).
async function verifyFileToken(env, token, { key, op } = {}) {
  const secret = fileSecret(env);
  if (!secret || typeof token !== "string") return null;
  const dot = token.lastIndexOf(".");
  if (dot <= 0) return null;
  const body = token.slice(0, dot);
  const sig = token.slice(dot + 1);
  const expected = await hmacHex(secret, body);
  if (!timingSafeEqual(sig, expected)) return null;
  let payload;
  try {
    payload = JSON.parse(new TextDecoder().decode(b64urlDecode(body)));
  } catch {
    return null;
  }
  if (!payload || payload.v !== 1) return null;
  if (typeof payload.exp !== "number" || payload.exp * 1000 <= Date.now()) {
    return null;
  }
  if (key !== undefined && payload.k !== key) return null;
  if (op !== undefined && payload.op !== op) return null;
  if (!validFileKey(payload.k)) return null;
  return payload;
}

// File key relay khud banata hai: f/<uuid>. Bahar se aaya key yahi roop
// rakhe tabhi chalega (path ghusane ka raasta band).
function validFileKey(v) {
  return typeof v === "string" && /^f\/[A-Za-z0-9-]{8,64}$/.test(v);
}

function partObjectKey(key, index) {
  return `${key}/p/${String(index).padStart(6, "0")}`;
}

function manifestObjectKey(key) {
  return `${key}/manifest.json`;
}

function maxFileBytes(env) {
  const fromEnv = Number(env && env.MAX_FILE_BYTES);
  return fromEnv > 0 ? fromEnv : DEFAULT_MAX_FILE_BYTES;
}

function chunksForSize(size) {
  return Math.max(1, Math.ceil(size / FILE_CHUNK_SIZE));
}

// ---------- Durable Object: PhoneHub ----------

export class PhoneHub {
  constructor(state, env) {
    this.state = state;
    this.env = env || {};
    // id -> { resolve, reject, timer, device_id }
    // Command ka intezaar zyada se zyada 30 second ka hai; is dauran
    // admin request chal rahi hoti hai, isliye ye Map memory me surakshit hai.
    this.pendingCommands = new Map();
    // Hibernation ke dauran ping ka jawab DO ko jagaye bina mile.
    // Sirf exact {"type":"ping"} par auto-pong; battery ke saath wala
    // ping/status message handler tak aayega aur last_seen taaza karega.
    // Phone ka OkHttp protocol-ping (25s) Cloudflare khud sambhalta hai.
    try {
      if (
        state.setWebSocketAutoResponse &&
        typeof WebSocketRequestResponsePair !== "undefined"
      ) {
        state.setWebSocketAutoResponse(
          new WebSocketRequestResponsePair(
            '{"type":"ping"}',
            '{"type":"pong"}',
          ),
        );
      }
    } catch {
      // Auto-response na lage to handler wala pong raasta phir bhi hai.
    }
  }

  // ----- socket sahayata -----

  sockets() {
    if (!this.state.getWebSockets) return [];
    return this.state.getWebSockets().filter(
      (ws) => ws.readyState === undefined || ws.readyState === 1,
    );
  }

  attachment(ws) {
    try {
      return ws.deserializeAttachment() || {};
    } catch {
      return {};
    }
  }

  setAttachment(ws, data) {
    try {
      ws.serializeAttachment(data);
    } catch {
      // attachment na lage to socket bekaar hai; band kar do
      this.closeSocket(ws, 1011, "attachment failed");
    }
  }

  send(ws, obj) {
    ws.send(JSON.stringify(obj));
  }

  trySend(ws, obj) {
    try {
      this.send(ws, obj);
      return true;
    } catch {
      return false;
    }
  }

  closeSocket(ws, code, reason) {
    try {
      ws.close(code, reason);
    } catch {
      /* pehle se band */
    }
  }

  authedSocketFor(deviceId, except = null) {
    return (
      this.sockets().find((ws) => {
        if (ws === except) return false;
        const att = this.attachment(ws);
        return att.state === "authed" && att.device_id === deviceId;
      }) || null
    );
  }

  // Ek device ka ek hi zinda socket: purana band karo (reconnect par).
  closeOtherSocketsFor(deviceId, except) {
    for (const ws of this.sockets()) {
      if (ws === except) continue;
      const att = this.attachment(ws);
      if (att.device_id === deviceId && att.state === "authed") {
        this.trySend(ws, { type: "replaced" });
        this.closeSocket(ws, 4000, "replaced by new connection");
      }
    }
  }

  // onlyWs diya ho to sirf usi socket par gaye command radd karo —
  // reconnect par purana socket band hone se naye socket ka command na mare.
  rejectCommandsFor(deviceId, message, onlyWs = null) {
    for (const [id, pending] of this.pendingCommands) {
      if (pending.device_id !== deviceId) continue;
      if (onlyWs && pending.ws !== onlyWs) continue;
      this.pendingCommands.delete(id);
      clearTimeout(pending.timer);
      const err = new Error(message);
      err.code = "phone_disconnected";
      pending.reject(err);
    }
  }

  // ----- HTTP raaste -----

  async fetch(request) {
    const url = new URL(request.url);
    const path = url.pathname;

    if (path === "/device") {
      if (request.method !== "GET") {
        return errorJson(405, "method_not_allowed", "GET chahiye");
      }
      return this.handleDeviceUpgrade(request);
    }

    if (!ADMIN_PATHS.has(path)) {
      return errorJson(404, "not_found", "ye raasta nahi hai");
    }
    if (!this.env.ADMIN_TOKEN) {
      return errorJson(
        500,
        "admin_token_missing",
        "relay par ADMIN_TOKEN secret set nahi hai",
      );
    }
    if (!isAdmin(request, this.env)) {
      return errorJson(401, "unauthorized", "admin token galat ya gayab hai");
    }

    if (path === "/devices") {
      if (request.method !== "GET") {
        return errorJson(405, "method_not_allowed", "GET chahiye");
      }
      return this.handleDevices();
    }

    // Route memory: suchi/get GET se, put/delete/meta POST se.
    if (path === "/routes" || path === "/routes/get") {
      if (request.method !== "GET") {
        return errorJson(405, "method_not_allowed", "GET chahiye");
      }
      return path === "/routes"
        ? this.handleRouteList(url)
        : this.handleRouteGet(url);
    }

    if (request.method !== "POST") {
      return errorJson(405, "method_not_allowed", "POST chahiye");
    }
    const body = await this.readJsonBody(request);
    if (body.error) return body.error;

    if (path === "/pair/claim") return this.handleClaim(body.data);
    if (path === "/command") return this.handleCommand(body.data);
    if (path === "/unpair") return this.handleUnpair(body.data);
    if (path === "/routes/put") return this.handleRoutePut(body.data);
    if (path === "/routes/delete") return this.handleRouteDelete(body.data);
    if (path === "/routes/meta") return this.handleRouteMeta(body.data);
    if (path === "/result/piece") return this.handleResultPiece(body.data);
    return errorJson(404, "not_found", "ye raasta nahi hai");
  }

  async readJsonBody(request) {
    const length = Number(request.headers.get("content-length") || 0);
    if (length > MAX_ADMIN_BODY_BYTES) {
      return {
        error: errorJson(413, "body_too_large", "body bahut badi hai"),
      };
    }
    try {
      const text = await request.text();
      if (text.length > MAX_ADMIN_BODY_BYTES) {
        return {
          error: errorJson(413, "body_too_large", "body bahut badi hai"),
        };
      }
      return { data: text ? JSON.parse(text) : {} };
    } catch {
      return { error: errorJson(400, "bad_json", "JSON theek nahi hai") };
    }
  }

  handleDeviceUpgrade(request) {
    const upgrade = (request.headers.get("upgrade") || "").toLowerCase();
    if (upgrade !== "websocket") {
      return errorJson(
        426,
        "upgrade_required",
        "WebSocket upgrade chahiye (GET /device)",
      );
    }
    const pair = new WebSocketPair();
    const client = pair[0];
    const server = pair[1];
    // Hibernation API: phone juda rahe, DO so sakta hai; haalat
    // attachment me rehti hai, isliye jaagne par bhi sab yaad rehta hai.
    this.state.acceptWebSocket(server);
    this.setAttachment(server, {
      state: "new",
      connected_at: Date.now(),
    });
    const timer = setTimeout(() => {
      if (this.attachment(server).state === "new") {
        this.trySend(server, {
          type: "error",
          code: "first_message_timeout",
          error: "pehla message (pair/hello) samay par nahi aaya",
        });
        this.closeSocket(server, 4001, "first message timeout");
      }
    }, FIRST_MESSAGE_TIMEOUT_MS);
    if (timer && typeof timer.unref === "function") timer.unref();
    return new Response(null, { status: 101, webSocket: client });
  }

  // ----- phone ke message -----

  async webSocketMessage(ws, message) {
    let text;
    if (typeof message === "string") {
      text = message;
    } else {
      text = new TextDecoder().decode(message);
    }
    let msg;
    try {
      msg = JSON.parse(text);
    } catch {
      this.trySend(ws, {
        type: "error",
        code: "bad_json",
        error: "JSON theek nahi hai",
      });
      if (this.attachment(ws).state === "new") {
        this.closeSocket(ws, 4002, "bad json");
      }
      return;
    }

    const att = this.attachment(ws);
    if (att.state === "new") {
      if (msg.type === "pair") return this.handlePair(ws, msg);
      if (msg.type === "hello") return this.handleHello(ws, msg);
      this.trySend(ws, {
        type: "error",
        code: "expected_pair_or_hello",
        error: 'pehla message {type:"pair"} ya {type:"hello"} hona chahiye',
      });
      this.closeSocket(ws, 4002, "expected pair or hello");
      return;
    }

    if (att.state === "pending") {
      if (Date.now() > att.expires_at) {
        this.trySend(ws, {
          type: "error",
          code: "pair_expired",
          error: "pair code purana ho gaya hai, naya code banao",
        });
        this.closeSocket(ws, 4004, "pair code expired");
        return;
      }
      if (msg.type === "ping") {
        this.trySend(ws, { type: "pong", state: "pending" });
        return;
      }
      this.trySend(ws, {
        type: "error",
        code: "waiting_for_claim",
        error: "code dikh raha hai, Elon ke claim ka intezaar karo",
      });
      return;
    }

    if (att.state === "authed") {
      if (msg.type === "ping" || msg.type === "status") {
        const battery = cleanBattery(msg.battery);
        const next = { ...att, last_seen: Date.now() };
        if (battery !== null) next.battery = battery;
        this.setAttachment(ws, next);
        this.trySend(ws, { type: "pong" });
        return;
      }
      if (typeof msg.id === "string" && this.pendingCommands.has(msg.id)) {
        const pending = this.pendingCommands.get(msg.id);
        if (pending.device_id !== att.device_id) return; // dusre phone ka jawab nahi chalega
        this.pendingCommands.delete(msg.id);
        clearTimeout(pending.timer);
        const ok =
          msg.ok === true || (msg.ok === undefined && msg.error === undefined);
        pending.resolve({
          ok,
          result: msg.result === undefined ? null : msg.result,
          error: typeof msg.error === "string" ? msg.error : null,
        });
        return;
      }
      // Bina id wala ya purana jawab: chup-chaap chhod do.
      return;
    }
  }

  async webSocketClose(ws) {
    const att = this.attachment(ws);
    if (att.state === "authed" && att.device_id) {
      this.rejectCommandsFor(
        att.device_id,
        "phone beech me disconnect ho gaya",
        ws,
      );
      const record = await this.state.storage.get(deviceKey(att.device_id));
      if (record) {
        record.last_seen = new Date().toISOString();
        if (att.battery !== undefined && att.battery !== null) {
          record.battery = att.battery;
        }
        await this.state.storage.put(deviceKey(att.device_id), record);
      }
    }
  }

  async webSocketError(ws) {
    const att = this.attachment(ws);
    if (att.state === "authed" && att.device_id) {
      this.rejectCommandsFor(
        att.device_id,
        "phone beech me disconnect ho gaya",
        ws,
      );
    }
  }

  validateIdentity(msg) {
    if (!validDeviceId(msg.device_id)) {
      return "device_id theek nahi hai (1-128 akshar: A-Z a-z 0-9 . _ -)";
    }
    if (!validSecret(msg.secret)) {
      return "secret theek nahi hai (kam se kam 16 akshar ka rakho)";
    }
    if (!cleanName(msg.name)) return "name chahiye";
    return null;
  }

  async handlePair(ws, msg) {
    const fail = (code, error) => {
      this.trySend(ws, { type: "error", code, error });
      this.closeSocket(ws, 4002, code);
    };
    const identityError = this.validateIdentity(msg);
    if (identityError) return fail("invalid_pair", identityError);
    if (!validCode(msg.code)) {
      return fail("invalid_code", "code 6 ank ka hona chahiye");
    }

    const name = cleanName(msg.name);
    const secretHash = await sha256Hex(msg.secret);
    const existing = await this.state.storage.get(deviceKey(msg.device_id));

    // Wahi device, wahi secret: jodi pehle se pakki hai, dobara claim nahi chahiye.
    if (existing && timingSafeEqual(existing.secret_hash, secretHash)) {
      existing.name = name;
      existing.last_seen = new Date().toISOString();
      const battery = cleanBattery(msg.battery);
      const android = cleanAndroid(msg.android);
      if (battery !== null) existing.battery = battery;
      if (android !== null) existing.android = android;
      existing.kind = cleanKind(msg.kind);
      const os = cleanOs(msg.os);
      if (os !== null) existing.os = os;
      await this.state.storage.put(deviceKey(msg.device_id), existing);
      this.markAuthed(ws, msg.device_id, name, battery, android, existing.kind, existing.os);
      this.trySend(ws, {
        type: "paired",
        already_paired: true,
        device_id: msg.device_id,
        name,
      });
      return;
    }

    const now = Date.now();
    let pendingCount = 0;
    for (const other of this.sockets()) {
      if (other === ws) continue;
      const att = this.attachment(other);
      if (att.state !== "pending" || att.expires_at <= now) continue;
      pendingCount++;
      if (att.code === msg.code) {
        return fail(
          "code_in_use",
          "ye code abhi kisi aur phone par chal raha hai, naya code banao",
        );
      }
    }
    if (pendingCount >= MAX_PENDING_PAIRS) {
      return fail("too_many_pending", "bahut saare pair intezaar me hain");
    }

    const expiresAt = now + PAIR_TTL_MS;
    this.setAttachment(ws, {
      state: "pending",
      device_id: msg.device_id,
      secret_hash: secretHash,
      name,
      code: msg.code,
      expires_at: expiresAt,
      battery: cleanBattery(msg.battery),
      android: cleanAndroid(msg.android),
      kind: cleanKind(msg.kind),
      os: cleanOs(msg.os),
    });
    this.trySend(ws, {
      type: "pair_pending",
      device_id: msg.device_id,
      expires_at: new Date(expiresAt).toISOString(),
      expires_in_seconds: PAIR_TTL_MS / 1000,
    });
  }

  async handleHello(ws, msg) {
    const fail = (code, error) => {
      this.trySend(ws, { type: "error", code, error });
      this.closeSocket(ws, 4003, code);
    };
    const identityError = this.validateIdentity(msg);
    if (identityError) return fail("invalid_hello", identityError);

    const record = await this.state.storage.get(deviceKey(msg.device_id));
    if (!record) {
      return fail(
        "not_paired",
        "ye phone juda hua nahi hai, pehle pair karo",
      );
    }
    const secretHash = await sha256Hex(msg.secret);
    if (!timingSafeEqual(record.secret_hash, secretHash)) {
      return fail("bad_secret", "secret nahi mila, dobara pair karo");
    }

    const name = cleanName(msg.name) || record.name;
    const battery = cleanBattery(msg.battery);
    const android = cleanAndroid(msg.android);
    record.name = name;
    record.last_seen = new Date().toISOString();
    if (battery !== null) record.battery = battery;
    if (android !== null) record.android = android;
    record.kind = cleanKind(msg.kind);
    const os = cleanOs(msg.os);
    if (os !== null) record.os = os;
    await this.state.storage.put(deviceKey(msg.device_id), record);

    this.markAuthed(ws, msg.device_id, name, battery, android, record.kind, record.os);
    this.trySend(ws, {
      type: "hello_ok",
      device_id: msg.device_id,
      name,
      server_time: new Date().toISOString(),
    });
  }

  markAuthed(ws, deviceId, name, battery, android, kind, os) {
    this.closeOtherSocketsFor(deviceId, ws);
    this.setAttachment(ws, {
      state: "authed",
      device_id: deviceId,
      name,
      battery: battery ?? null,
      android: android ?? null,
      kind: kind ?? "phone",
      os: os ?? null,
      connected_at: Date.now(),
      last_seen: Date.now(),
    });
  }

  // ----- Elon ke kaam -----

  async pairedDevices() {
    const map = await this.state.storage.list({ prefix: "device:" });
    const devices = [];
    for (const [key, record] of map) {
      devices.push({ device_id: key.slice("device:".length), ...record });
    }
    return devices;
  }

  async handleDevices() {
    const paired = await this.pairedDevices();
    const online = new Map();
    const pending = [];
    const now = Date.now();
    for (const ws of this.sockets()) {
      const att = this.attachment(ws);
      if (att.state === "authed") online.set(att.device_id, att);
      if (att.state === "pending" && att.expires_at > now) {
        pending.push({
          device_id: att.device_id,
          name: att.name,
          kind: att.kind ?? "phone",
          expires_at: new Date(att.expires_at).toISOString(),
        });
      }
    }
    const devices = paired
      .map((d) => {
        const att = online.get(d.device_id);
        return {
          device_id: d.device_id,
          name: d.name,
          online: Boolean(att),
          battery: att?.battery ?? d.battery ?? null,
          android: att?.android ?? d.android ?? null,
          kind: att?.kind ?? d.kind ?? "phone",
          os: att?.os ?? d.os ?? null,
          paired_at: d.paired_at,
          last_seen: att
            ? new Date(att.last_seen || att.connected_at).toISOString()
            : d.last_seen || null,
        };
      })
      .sort((a, b) => a.name.localeCompare(b.name));
    return json({ ok: true, devices, pending });
  }

  async handleClaim(body) {
    if (!validCode(body.code)) {
      return errorJson(400, "invalid_code", "code 6 ank ka hona chahiye");
    }
    const now = Date.now();
    let expiredSocket = null;
    for (const ws of this.sockets()) {
      const att = this.attachment(ws);
      if (att.state !== "pending" || att.code !== body.code) continue;
      if (att.expires_at <= now) {
        expiredSocket = ws;
        continue;
      }
      // Code ek hi baar: socket pending se authed ho jayega,
      // isliye dusra claim is code ko nahi payega.
      const record = {
        secret_hash: att.secret_hash,
        name: att.name,
        paired_at: new Date().toISOString(),
        last_seen: new Date().toISOString(),
        battery: att.battery ?? null,
        android: att.android ?? null,
        kind: att.kind ?? "phone",
        os: att.os ?? null,
      };
      await this.state.storage.put(deviceKey(att.device_id), record);
      this.markAuthed(ws, att.device_id, att.name, att.battery, att.android, record.kind, record.os);
      this.trySend(ws, {
        type: "paired",
        device_id: att.device_id,
        name: att.name,
      });
      return json({
        ok: true,
        device_id: att.device_id,
        name: att.name,
        paired_at: record.paired_at,
      });
    }
    if (expiredSocket) {
      this.trySend(expiredSocket, {
        type: "error",
        code: "pair_expired",
        error: "pair code purana ho gaya hai, naya code banao",
      });
      this.closeSocket(expiredSocket, 4004, "pair code expired");
      return errorJson(
        410,
        "code_expired",
        "code purana ho gaya hai — phone par naya code banao",
      );
    }
    return errorJson(
      404,
      "code_not_found",
      "code nahi mila — phone par code dikh raha hai ya nahi, aur 10 minute ke andar hai ya nahi, ye dekho",
    );
  }

  // device_id pehle, phir naam (bade-chhote akshar ka farq nahi).
  async resolveDevice(selector) {
    const devices = await this.pairedDevices();
    const byId = devices.find((d) => d.device_id === selector);
    if (byId) return { device: byId };
    const wanted = String(selector).toLowerCase();
    const byName = devices.filter(
      (d) => d.name.toLowerCase() === wanted,
    );
    if (byName.length === 1) return { device: byName[0] };
    if (byName.length > 1) return { ambiguous: byName };
    return {};
  }

  async handleCommand(body) {
    const selector = body.device_id || body.name || body.device;
    if (typeof selector !== "string" || !selector.trim()) {
      return errorJson(
        400,
        "device_missing",
        "device_id ya name chahiye",
      );
    }
    if (
      typeof body.cmd !== "string" ||
      !body.cmd.trim() ||
      body.cmd.length > 64
    ) {
      return errorJson(400, "cmd_missing", "cmd chahiye (64 akshar tak)");
    }
    const args = body.args === undefined ? {} : body.args;

    const { device, ambiguous } = await this.resolveDevice(selector.trim());
    if (ambiguous) {
      return errorJson(
        409,
        "ambiguous_device",
        "is naam ke kai phone jude hain, device_id istemal karo",
        { candidates: ambiguous.map((d) => d.device_id) },
      );
    }
    if (!device) {
      return errorJson(
        404,
        "device_not_found",
        "is naam/id ka koi paired phone nahi hai",
      );
    }
    const ws = this.authedSocketFor(device.device_id);
    if (!ws) {
      return errorJson(
        409,
        "phone_offline",
        `phone offline hai (${device.name})`,
        { device_id: device.device_id },
      );
    }

    const id = crypto.randomUUID();
    // Batch/wait_for lambe chal sakte hain, isliye admin per-command
    // timeout_ms de sakta hai (1s..120s ke beech bandha hua).
    const timeoutMs = Math.min(
      Math.max(
        Number(body.timeout_ms) ||
          Number(this.env.COMMAND_TIMEOUT_MS) ||
          DEFAULT_COMMAND_TIMEOUT_MS,
        1000,
      ),
      120000,
    );
    let reply;
    try {
      reply = await new Promise((resolve, reject) => {
        const timer = setTimeout(() => {
          this.pendingCommands.delete(id);
          const err = new Error(
            `phone ne ${Math.round(timeoutMs / 1000)} second me jawab nahi diya`,
          );
          err.code = "command_timeout";
          reject(err);
        }, timeoutMs);
        this.pendingCommands.set(id, {
          resolve,
          reject,
          timer,
          device_id: device.device_id,
          ws,
        });
        if (!this.trySend(ws, { id, cmd: body.cmd, args })) {
          this.pendingCommands.delete(id);
          clearTimeout(timer);
          const err = new Error(`phone offline hai (${device.name})`);
          err.code = "phone_offline";
          reject(err);
        }
      });
    } catch (err) {
      if (err.code === "command_timeout") {
        return errorJson(504, err.code, err.message, {
          id,
          device_id: device.device_id,
        });
      }
      return errorJson(409, err.code || "phone_offline", err.message, {
        id,
        device_id: device.device_id,
      });
    }

    if (!reply.ok) {
      // Phone error ke saath details (candidates/diff) bheje to woh bhi do.
      const extra = { id, device_id: device.device_id };
      if (reply.result !== null && reply.result !== undefined) {
        extra.result = reply.result;
      }
      return errorJson(
        502,
        "phone_error",
        reply.error || "phone ne command fail kiya",
        extra,
      );
    }
    let result = reply.result;
    if (body.pieces === true) result = await this.maybeStoreResult(result);
    return json({
      ok: true,
      id,
      device_id: device.device_id,
      result,
    });
  }

  // ----- bada jawab: relay par rakho, helper tukdon me kheenche -----

  async maybeStoreResult(result) {
    const raw = new TextEncoder().encode(JSON.stringify(result));
    if (raw.byteLength <= RESULT_INLINE_BYTES) return result;
    const data = await gzipBytes(raw);
    const id = crypto.randomUUID().replace(/-/g, "").slice(0, 16);
    const parts = Math.max(1, Math.ceil(data.byteLength / RESULT_PART_BYTES));
    const puts = {};
    for (let i = 0; i < parts; i++) {
      puts[`rbig:${id}:${i}`] = data.slice(i * RESULT_PART_BYTES, (i + 1) * RESULT_PART_BYTES);
    }
    puts[`rbig:${id}:meta`] = { bytes: data.byteLength, parts, at: Date.now() };
    await this.state.storage.put(puts);
    await this.pruneResults();
    return {
      _rbig: id,
      v: 2,
      bytes: data.byteLength,
      raw_bytes: raw.byteLength,
      sha256: await sha256HexBytes(data),
      chunk: RESULT_CHUNK,
      chunks: Math.max(1, Math.ceil(data.byteLength / RESULT_CHUNK)),
      enc: "gzip",
    };
  }

  async pruneResults() {
    const metas = await this.state.storage.list({ prefix: "rbig:" });
    const now = Date.now();
    const drop = [];
    for (const [key, val] of metas) {
      if (!key.endsWith(":meta") || now - val.at < RESULT_TTL_MS) continue;
      const id = key.split(":")[1];
      drop.push(key);
      for (let i = 0; i < val.parts; i++) drop.push(`rbig:${id}:${i}`);
    }
    if (drop.length) await this.state.storage.delete(drop.slice(0, 128));
  }

  async handleResultPiece(body) {
    const id = typeof body.id === "string" ? body.id : "";
    if (!/^[a-f0-9]{16}$/.test(id)) return errorJson(400, "bad_id", "id galat");
    const meta = await this.state.storage.get(`rbig:${id}:meta`);
    if (!meta || Date.now() - meta.at > RESULT_TTL_MS) {
      return errorJson(404, "big_expired", "ye jawab relay par nahi raha (10 min) — command dobara padho");
    }
    const seq = Number(body.seq);
    const chunks = Math.max(1, Math.ceil(meta.bytes / RESULT_CHUNK));
    if (!Number.isInteger(seq) || seq < 0 || seq >= chunks) {
      return errorJson(400, "bad_seq", `tukda ${body.seq} nahi hai (kul ${chunks})`);
    }
    const sub = Number.isInteger(body.sub) && body.sub > 0 ? body.sub : 0;
    let start = seq * RESULT_CHUNK + sub;
    let end = Math.min((seq + 1) * RESULT_CHUNK, meta.bytes);
    if (Number.isInteger(body.len) && body.len > 0) end = Math.min(end, start + body.len);
    if (start >= end) return errorJson(400, "bad_sub", "sub/len galat");
    const out = new Uint8Array(end - start);
    let filled = 0;
    while (start < end) {
      const pi = Math.floor(start / RESULT_PART_BYTES);
      const part = await this.state.storage.get(`rbig:${id}:${pi}`);
      if (!part) return errorJson(404, "big_expired", "tukda gayab");
      const bytes = part instanceof Uint8Array ? part : new Uint8Array(part);
      const from = start - pi * RESULT_PART_BYTES;
      const take = Math.min(bytes.byteLength - from, end - start);
      out.set(bytes.subarray(from, from + take), filled);
      filled += take;
      start += take;
    }
    return json({
      ok: true,
      id,
      seq,
      offset: seq * RESULT_CHUNK + sub,
      len: out.byteLength,
      sha256: await sha256HexBytes(out),
      b64: bytesToB64(out),
    });
  }

  // ----- route memory (raaste DO storage me, phone ke hisaab se) -----
  //
  // Route helper banata hai (recording helper-side hai, phone halka rehta
  // hai): {name, device_id, package, app_version, steps:[...], slots:[...],
  // created_at, stale?, ...}. Relay sirf rakhta/deta hai aur seema parkhta
  // hai; replay ki jaanch helper karta hai. Type kiya niji text route me
  // nahi hota — helper khaali slot rakhta hai, relay usi roop ko rakhta hai.

  routeMeta(route) {
    const { steps, ...meta } = route;
    return { ...meta, step_count: Array.isArray(steps) ? steps.length : 0 };
  }

  // device selector (naam ya id) -> paired device, ya error response.
  async resolveDeviceOrError(selector) {
    if (typeof selector !== "string" || !selector.trim()) {
      return {
        error: errorJson(400, "device_missing", "device_id ya name chahiye"),
      };
    }
    const { device, ambiguous } = await this.resolveDevice(selector.trim());
    if (ambiguous) {
      return {
        error: errorJson(
          409,
          "ambiguous_device",
          "is naam ke kai phone jude hain, device_id istemal karo",
          { candidates: ambiguous.map((d) => d.device_id) },
        ),
      };
    }
    if (!device) {
      return {
        error: errorJson(
          404,
          "device_not_found",
          "is naam/id ka koi paired phone nahi hai",
        ),
      };
    }
    return { device };
  }

  async handleRouteList(url) {
    const selector =
      url.searchParams.get("device") || url.searchParams.get("device_id");
    let prefix = "route:";
    if (selector) {
      const { device, error } = await this.resolveDeviceOrError(selector);
      if (error) return error;
      prefix = `route:${device.device_id}:`;
    }
    const map = await this.state.storage.list({ prefix });
    const routes = [...map.values()]
      .map((r) => this.routeMeta(r))
      .sort((a, b) => String(a.name).localeCompare(String(b.name)));
    return json({ ok: true, routes });
  }

  async handleRouteGet(url) {
    const selector =
      url.searchParams.get("device") || url.searchParams.get("device_id");
    const name = (url.searchParams.get("name") || "").trim();
    if (!validRouteName(name)) {
      return errorJson(400, "invalid_route_name", "route ka naam theek nahi hai");
    }
    const { device, error } = await this.resolveDeviceOrError(selector);
    if (error) return error;
    const route = await this.state.storage.get(routeKey(device.device_id, name));
    if (!route) {
      return errorJson(
        404,
        "route_not_found",
        `is phone par "${name}" naam ka raasta nahi hai`,
      );
    }
    return json({ ok: true, route });
  }

  async handleRoutePut(body) {
    const name = typeof body.name === "string" ? body.name.trim() : "";
    if (!validRouteName(name)) {
      return errorJson(400, "invalid_route_name", "route ka naam theek nahi hai");
    }
    const { device, error } = await this.resolveDeviceOrError(
      body.device_id || body.name_device || body.device,
    );
    if (error) return error;
    const route = body.route;
    if (!route || typeof route !== "object" || Array.isArray(route)) {
      return errorJson(400, "route_missing", "route object chahiye");
    }
    if (!Array.isArray(route.steps) || route.steps.length === 0) {
      return errorJson(400, "route_steps_missing", "route me steps chahiye");
    }
    if (route.steps.length > MAX_ROUTE_STEPS) {
      return errorJson(
        413,
        "route_too_long",
        `route me zyada se zyada ${MAX_ROUTE_STEPS} kadam rahenge`,
      );
    }
    // Niji text route me ghusne se roko: type kadam me text nahi, slot hoga.
    for (const step of route.steps) {
      if (
        step &&
        step.cmd === "type" &&
        step.args &&
        typeof step.args.text === "string" &&
        step.args.text.length > 0
      ) {
        return errorJson(
          400,
          "route_has_text",
          "route ke type kadam me asal text nahi chalega — khaali slot rakho",
        );
      }
    }
    const stored = {
      ...route,
      name,
      device_id: device.device_id,
      device_name: device.name,
      updated_at: new Date().toISOString(),
    };
    if (JSON.stringify(stored).length > MAX_ROUTE_BYTES) {
      return errorJson(
        413,
        "route_too_big",
        `route ${Math.round(MAX_ROUTE_BYTES / 1024)}KB se bada hai`,
      );
    }
    await this.state.storage.put(routeKey(device.device_id, name), stored);
    return json({ ok: true, route: this.routeMeta(stored) });
  }

  async handleRouteDelete(body) {
    const name = typeof body.name === "string" ? body.name.trim() : "";
    if (!validRouteName(name)) {
      return errorJson(400, "invalid_route_name", "route ka naam theek nahi hai");
    }
    const { device, error } = await this.resolveDeviceOrError(
      body.device_id || body.device,
    );
    if (error) return error;
    const existed = await this.state.storage.delete(
      routeKey(device.device_id, name),
    );
    if (!existed) {
      return errorJson(
        404,
        "route_not_found",
        `is phone par "${name}" naam ka raasta nahi hai`,
      );
    }
    return json({ ok: true, device_id: device.device_id, name });
  }

  // Replay ke baad helper haalat likhta hai: app version badla ho to
  // stale=true (purana chinhit), safal replay par stale saaf + samay.
  async handleRouteMeta(body) {
    const name = typeof body.name === "string" ? body.name.trim() : "";
    if (!validRouteName(name)) {
      return errorJson(400, "invalid_route_name", "route ka naam theek nahi hai");
    }
    const { device, error } = await this.resolveDeviceOrError(
      body.device_id || body.device,
    );
    if (error) return error;
    const key = routeKey(device.device_id, name);
    const route = await this.state.storage.get(key);
    if (!route) {
      return errorJson(
        404,
        "route_not_found",
        `is phone par "${name}" naam ka raasta nahi hai`,
      );
    }
    if (typeof body.stale === "boolean") route.stale = body.stale;
    if (typeof body.seen_app_version === "string") {
      route.seen_app_version = body.seen_app_version.slice(0, 50);
    }
    if (body.replayed_ok === true) {
      route.last_replay_ok_at = new Date().toISOString();
      route.replay_count = (route.replay_count || 0) + 1;
    }
    route.updated_at = new Date().toISOString();
    await this.state.storage.put(key, route);
    return json({ ok: true, route: this.routeMeta(route) });
  }

  async handleUnpair(body) {
    const selector = body.device_id || body.name || body.device;
    if (typeof selector !== "string" || !selector.trim()) {
      return errorJson(400, "device_missing", "device_id chahiye");
    }
    const { device, ambiguous } = await this.resolveDevice(selector.trim());
    if (ambiguous) {
      return errorJson(
        409,
        "ambiguous_device",
        "is naam ke kai phone jude hain, device_id istemal karo",
        { candidates: ambiguous.map((d) => d.device_id) },
      );
    }
    if (!device) {
      return errorJson(
        404,
        "device_not_found",
        "is naam/id ka koi paired phone nahi hai",
      );
    }
    await this.state.storage.delete(deviceKey(device.device_id));
    // Jodi tooti to us phone ke raaste bhi saaf — niji screen-jaankari
    // bina phone ke relay par na padi rahe.
    const routeMap = await this.state.storage.list({
      prefix: `route:${device.device_id}:`,
    });
    for (const key of routeMap.keys()) {
      await this.state.storage.delete(key);
    }
    this.rejectCommandsFor(device.device_id, "phone ki jodi tod di gayi");
    for (const ws of this.sockets()) {
      const att = this.attachment(ws);
      if (att.device_id === device.device_id && att.state !== "new") {
        this.trySend(ws, { type: "unpaired", device_id: device.device_id });
        this.closeSocket(ws, 4003, "unpaired");
      }
    }
    return json({ ok: true, device_id: device.device_id, name: device.name });
  }
}

// ---------- file transfer (Worker + R2, DO beech me nahi) ----------
//
// Badi file relay ke WebSocket/DO se kabhi nahi guzregi. Elon (admin) signed
// URL banata hai; helper aur phone R2 se seedha 8MB tukdon me, 4 parallel,
// chadhate/utaarte hain. Tukde R2 me `<key>/p/000000`... aur aakhir me
// `<key>/manifest.json` (naam, aakar, tukde, har tukde ka sha256). Resume:
// /files/status batata hai kaun se tukde pahunche, wahi se aage badho.
// File R2 me padi na rahe: helper kaam ke baad /files/delete karta hai,
// aur bucket par lifecycle rule (jaise 7 din) Elon laga sakta hai.

function filesUnavailable(env) {
  if (!env.FILES) {
    return errorJson(
      500,
      "files_not_configured",
      "relay par R2 binding FILES nahi hai — wrangler.toml me [[r2_buckets]] jodo aur bucket banao",
    );
  }
  if (!fileSecret(env)) {
    return errorJson(
      500,
      "admin_token_missing",
      "relay par ADMIN_TOKEN secret set nahi hai",
    );
  }
  return null;
}

async function readSmallJson(request) {
  try {
    const text = await request.text();
    if (text.length > 64 * 1024) return null;
    return text ? JSON.parse(text) : {};
  } catch {
    return null;
  }
}

async function handleFileSign(request, env, url) {
  const unavailable = filesUnavailable(env);
  if (unavailable) return unavailable;
  if (request.method !== "POST") {
    return errorJson(405, "method_not_allowed", "POST chahiye");
  }
  const body = await readSmallJson(request);
  if (!body) return errorJson(400, "bad_json", "JSON theek nahi hai");
  const op = body.op;
  if (op !== "put" && op !== "get") {
    return errorJson(400, "invalid_op", 'op "put" ya "get" hona chahiye');
  }
  const ttlS = Math.min(
    Math.max(Number(body.ttl_s) || DEFAULT_FILE_TOKEN_TTL_S, 60),
    MAX_FILE_TOKEN_TTL_S,
  );
  const exp = Math.floor(Date.now() / 1000) + ttlS;

  let key = body.key;
  let chunks;
  let chunkSize = FILE_CHUNK_SIZE;
  if (op === "put") {
    const size = Number(body.size);
    if (!Number.isFinite(size) || size < 0) {
      return errorJson(400, "size_missing", "file ka aakar (size) chahiye");
    }
    if (size > maxFileBytes(env)) {
      return errorJson(
        413,
        "file_too_big",
        `file seema se badi hai (zyada se zyada ${Math.round(maxFileBytes(env) / (1024 * 1024))}MB)`,
      );
    }
    chunks = chunksForSize(size);
    if (chunks > MAX_FILE_CHUNKS) {
      return errorJson(413, "file_too_big", "file bahut badi hai");
    }
    if (key === undefined || key === null || key === "") {
      key = `f/${crypto.randomUUID()}`;
    } else if (!validFileKey(key)) {
      return errorJson(400, "invalid_key", "file key theek nahi hai");
    }
  } else {
    // get sirf taiyaar file ka: manifest hona chahiye, tukde wahi se.
    if (!validFileKey(key)) {
      return errorJson(400, "invalid_key", "file key theek nahi hai");
    }
    const manifest = await readManifest(env, key);
    if (!manifest) {
      return errorJson(
        404,
        "manifest_not_found",
        "file taiyaar nahi hai (manifest nahi mila) — chadhai poori hui?",
      );
    }
    chunks = manifest.chunks;
    chunkSize = manifest.chunk_size || FILE_CHUNK_SIZE;
  }

  const token = await signFileToken(env, {
    v: 1,
    k: key,
    op,
    exp,
    chunks,
    chunk_size: chunkSize,
  });
  const origin = url.origin;
  const out = {
    ok: true,
    key,
    op,
    chunk_size: chunkSize,
    chunks,
    expires_at: new Date(exp * 1000).toISOString(),
    // {index} ki jagah tukde ka ank rakho: .../files/blob/f/<id>/3?t=...
    url_template: `${origin}/files/blob/${key}/{index}?t=${token}`,
    status_url: `${origin}/files/status?key=${encodeURIComponent(key)}&t=${token}`,
  };
  if (op === "get") {
    out.manifest_url =
      `${origin}/files/manifest?key=${encodeURIComponent(key)}&t=${token}`;
  } else {
    out.complete_url = `${origin}/files/complete?t=${token}`;
  }
  return json(out);
}

async function readManifest(env, key) {
  const obj = await env.FILES.get(manifestObjectKey(key));
  if (!obj) return null;
  try {
    const text =
      typeof obj.text === "function"
        ? await obj.text()
        : new TextDecoder().decode(await obj.arrayBuffer());
    return JSON.parse(text);
  } catch {
    return null;
  }
}

async function listParts(env, key) {
  const listed = await env.FILES.list({
    prefix: `${key}/p/`,
    limit: MAX_FILE_CHUNKS + 16,
  });
  const parts = [];
  for (const obj of listed.objects || []) {
    const index = Number(obj.key.slice(`${key}/p/`.length));
    if (Number.isInteger(index) && index >= 0) {
      parts.push({ index, size: obj.size });
    }
  }
  parts.sort((a, b) => a.index - b.index);
  return parts;
}

// status/complete/manifest: admin token ya usi file ka signed token.
async function fileAuth(request, env, url, key, op, bodyToken) {
  if (isAdmin(request, env)) return { admin: true };
  const token = url.searchParams.get("t") || bodyToken || "";
  const payload = await verifyFileToken(env, token, { key, op });
  return payload ? { payload } : null;
}

async function handleFileStatus(request, env, url) {
  const unavailable = filesUnavailable(env);
  if (unavailable) return unavailable;
  if (request.method !== "GET") {
    return errorJson(405, "method_not_allowed", "GET chahiye");
  }
  const key = url.searchParams.get("key") || "";
  if (!validFileKey(key)) {
    return errorJson(400, "invalid_key", "file key theek nahi hai");
  }
  // put ya get, dono token se haalat dekh sakte hain (resume ke liye).
  const auth =
    (await fileAuth(request, env, url, key, "put")) ||
    (await fileAuth(request, env, url, key, "get"));
  if (!auth) {
    return errorJson(401, "unauthorized", "signed token galat ya purana hai");
  }
  const parts = await listParts(env, key);
  const manifest = await readManifest(env, key);
  return json({
    ok: true,
    key,
    parts,
    part_count: parts.length,
    bytes_present: parts.reduce((sum, p) => sum + p.size, 0),
    complete: Boolean(manifest),
    manifest,
  });
}

async function handleFileManifest(request, env, url) {
  const unavailable = filesUnavailable(env);
  if (unavailable) return unavailable;
  if (request.method !== "GET") {
    return errorJson(405, "method_not_allowed", "GET chahiye");
  }
  const key = url.searchParams.get("key") || "";
  if (!validFileKey(key)) {
    return errorJson(400, "invalid_key", "file key theek nahi hai");
  }
  const auth = await fileAuth(request, env, url, key, "get");
  if (!auth) {
    return errorJson(401, "unauthorized", "signed token galat ya purana hai");
  }
  const manifest = await readManifest(env, key);
  if (!manifest) {
    return errorJson(404, "manifest_not_found", "manifest nahi mila");
  }
  return json({ ok: true, manifest });
}

async function handleFileComplete(request, env, url) {
  const unavailable = filesUnavailable(env);
  if (unavailable) return unavailable;
  if (request.method !== "POST") {
    return errorJson(405, "method_not_allowed", "POST chahiye");
  }
  const body = await readSmallJson(request);
  if (!body) return errorJson(400, "bad_json", "JSON theek nahi hai");
  const key = body.key || "";
  if (!validFileKey(key)) {
    return errorJson(400, "invalid_key", "file key theek nahi hai");
  }
  const auth = await fileAuth(request, env, url, key, "put", body.token);
  if (!auth) {
    return errorJson(401, "unauthorized", "signed token galat ya purana hai");
  }
  const size = Number(body.size);
  const chunks = Number(body.chunks);
  const chunkSize = Number(body.chunk_size) || FILE_CHUNK_SIZE;
  if (!Number.isFinite(size) || size < 0 || size > maxFileBytes(env)) {
    return errorJson(400, "invalid_size", "file ka aakar theek nahi hai");
  }
  if (
    !Number.isInteger(chunks) ||
    chunks < 1 ||
    chunks > MAX_FILE_CHUNKS ||
    chunks !== chunksForSize(size) ||
    chunkSize !== FILE_CHUNK_SIZE
  ) {
    return errorJson(
      400,
      "invalid_chunks",
      `tukdon ka hisaab theek nahi hai (chunk_size ${FILE_CHUNK_SIZE} rakho)`,
    );
  }
  if (auth.payload && auth.payload.chunks !== chunks) {
    return errorJson(
      400,
      "invalid_chunks",
      "tukdon ki ginati signed token se nahi milti",
    );
  }
  const filename =
    typeof body.filename === "string" && body.filename.trim()
      ? body.filename.trim().slice(0, 255)
      : "file";
  const contentType =
    typeof body.content_type === "string" && body.content_type.trim()
      ? body.content_type.trim().slice(0, 100)
      : "application/octet-stream";
  const chunkSha = Array.isArray(body.chunk_sha256)
    ? body.chunk_sha256
        .slice(0, chunks)
        .map((s) => (typeof s === "string" ? s.slice(0, 64) : null))
    : null;

  // Saare tukde sahi aakar ke saath pahunche hon tabhi manifest bane.
  const parts = await listParts(env, key);
  const byIndex = new Map(parts.map((p) => [p.index, p.size]));
  const missing = [];
  for (let i = 0; i < chunks; i++) {
    const expected =
      i < chunks - 1 ? chunkSize : size - chunkSize * (chunks - 1);
    if (byIndex.get(i) !== expected) missing.push(i);
  }
  if (missing.length > 0) {
    return errorJson(
      409,
      "parts_missing",
      "kuch tukde abhi nahi pahunche ya aakar galat hai",
      { missing: missing.slice(0, 64), missing_count: missing.length },
    );
  }
  const manifest = {
    key,
    filename,
    size,
    content_type: contentType,
    chunk_size: chunkSize,
    chunks,
    chunk_sha256: chunkSha,
    completed_at: new Date().toISOString(),
  };
  await env.FILES.put(manifestObjectKey(key), JSON.stringify(manifest), {
    httpMetadata: { contentType: "application/json" },
  });
  return json({ ok: true, manifest });
}

async function handleFileDelete(request, env) {
  const unavailable = filesUnavailable(env);
  if (unavailable) return unavailable;
  if (request.method !== "POST") {
    return errorJson(405, "method_not_allowed", "POST chahiye");
  }
  const body = await readSmallJson(request);
  if (!body || !validFileKey(body.key || "")) {
    return errorJson(400, "invalid_key", "file key theek nahi hai");
  }
  const listed = await env.FILES.list({
    prefix: `${body.key}/`,
    limit: MAX_FILE_CHUNKS + 16,
  });
  const keys = (listed.objects || []).map((o) => o.key);
  if (keys.length > 0) await env.FILES.delete(keys);
  return json({ ok: true, key: body.key, deleted: keys.length });
}

// PUT/GET /files/blob/f/<id>/<index>?t=<token>
async function handleFileBlob(request, env, url) {
  const unavailable = filesUnavailable(env);
  if (unavailable) return unavailable;
  const match = url.pathname.match(/^\/files\/blob\/(f\/[A-Za-z0-9-]{8,64})\/(\d{1,6})$/);
  if (!match) return errorJson(404, "not_found", "ye raasta nahi hai");
  const key = match[1];
  const index = Number(match[2]);
  const token = url.searchParams.get("t") || "";

  if (request.method === "PUT") {
    const payload = await verifyFileToken(env, token, { key, op: "put" });
    if (!payload) {
      return errorJson(401, "unauthorized", "signed token galat ya purana hai");
    }
    if (index >= payload.chunks) {
      return errorJson(400, "invalid_index", "tukde ka ank seema se bahar hai");
    }
    const bytes = await request.arrayBuffer();
    if (bytes.byteLength > (payload.chunk_size || FILE_CHUNK_SIZE)) {
      return errorJson(413, "chunk_too_big", "tukda 8MB se bada hai");
    }
    await env.FILES.put(partObjectKey(key, index), bytes, {
      httpMetadata: { contentType: "application/octet-stream" },
    });
    return json({ ok: true, key, index, size: bytes.byteLength });
  }

  if (request.method === "GET") {
    const payload = await verifyFileToken(env, token, { key, op: "get" });
    if (!payload) {
      return errorJson(401, "unauthorized", "signed token galat ya purana hai");
    }
    if (index >= payload.chunks) {
      return errorJson(400, "invalid_index", "tukde ka ank seema se bahar hai");
    }
    const obj = await env.FILES.get(partObjectKey(key, index));
    if (!obj) {
      return errorJson(404, "part_not_found", "ye tukda R2 me nahi hai");
    }
    const body = obj.body !== undefined ? obj.body : await obj.arrayBuffer();
    return new Response(body, {
      status: 200,
      headers: {
        "content-type": "application/octet-stream",
        "content-length": String(obj.size),
        "cache-control": "no-store",
      },
    });
  }

  return errorJson(405, "method_not_allowed", "PUT ya GET chahiye");
}

// ---------- Worker entry ----------

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const path = url.pathname;
    if (path === "/" || path === "/health") {
      return json({ ok: true, service: "harkphone-relay", features: RELAY_FEATURES });
    }

    // File transfer Worker par hi: R2 seedha, DO beech me nahi.
    if (path.startsWith("/files/blob/")) {
      return handleFileBlob(request, env, url);
    }
    if (FILE_TOKEN_PATHS.has(path)) {
      if (path === "/files/status") return handleFileStatus(request, env, url);
      if (path === "/files/manifest") {
        return handleFileManifest(request, env, url);
      }
      return handleFileComplete(request, env, url);
    }
    if (FILE_ADMIN_PATHS.has(path)) {
      if (!env.ADMIN_TOKEN) {
        return errorJson(
          500,
          "admin_token_missing",
          "relay par ADMIN_TOKEN secret set nahi hai",
        );
      }
      if (!isAdmin(request, env)) {
        return errorJson(401, "unauthorized", "admin token galat ya gayab hai");
      }
      return path === "/files/sign"
        ? handleFileSign(request, env, url)
        : handleFileDelete(request, env);
    }

    if (path !== "/device" && !ADMIN_PATHS.has(path)) {
      return errorJson(404, "not_found", "ye raasta nahi hai");
    }
    // Bina token wali admin request ko DO tak jagana hi mat.
    if (ADMIN_PATHS.has(path)) {
      if (!env.ADMIN_TOKEN) {
        return errorJson(
          500,
          "admin_token_missing",
          "relay par ADMIN_TOKEN secret set nahi hai",
        );
      }
      if (!isAdmin(request, env)) {
        return errorJson(
          401,
          "unauthorized",
          "admin token galat ya gayab hai",
        );
      }
    }
    if (!env.PHONE_HUB) {
      return errorJson(500, "hub_missing", "PHONE_HUB binding nahi mili");
    }
    // Ek hi hub rakha hai, jaan-boojhkar: pairing code se claim aur naam se
    // phone dhoondhna tabhi chalta hai jab saare phone ek DO me hon.
    // Ek DO per phone karne par code/naam khoj ke liye alag registry DO
    // chahiye hoga aur phone ko judte samay apna DO pata bhi chahiye hoga
    // (abhi pehchan pehle message me aati hai) — isliye hub hi sahi hai.
    // locationHint sirf pehli baar bante samay lagta hai; phone Bharat me
    // hai isliye apac.
    const stub = env.PHONE_HUB.get(env.PHONE_HUB.idFromName("main"), {
      locationHint: "apac",
    });
    return stub.fetch(request);
  },
};
