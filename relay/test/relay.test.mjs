// Relay ka local test: nakli WebSocket/storage ke saath poora
// pair -> claim -> hello -> command -> jawab aur error raaste parkhta hai.
// Chalao:  cd relay && npm test   (ya node --test test/)
//
// Asli Cloudflare par jo parkhega: WebSocketPair/101 upgrade, hibernation
// attachment ka asal bartav, DO storage, wrangler deploy + secret.

import test from "node:test";
import assert from "node:assert/strict";

// Node ka Response 101 nahi leta aur WebSocketPair nahi hai — nakli banao.
// index.js inhe call ke samay global se uthata hai, isliye ye kaam karta hai.
class FakeResponse {
  constructor(body, init = {}) {
    this._body = body;
    this.status = init.status ?? 200;
    this.webSocket = init.webSocket;
    this.headers = new Headers(init.headers || {});
  }
  async text() {
    if (this._body instanceof Uint8Array) {
      return new TextDecoder().decode(this._body);
    }
    if (this._body instanceof ArrayBuffer) {
      return new TextDecoder().decode(new Uint8Array(this._body));
    }
    return this._body ?? "";
  }
  async json() {
    return JSON.parse(await this.text());
  }
  async arrayBuffer() {
    if (this._body instanceof Uint8Array) {
      return this._body.buffer.slice(
        this._body.byteOffset,
        this._body.byteOffset + this._body.byteLength,
      );
    }
    if (this._body instanceof ArrayBuffer) return this._body;
    return new TextEncoder().encode(this._body ?? "").buffer;
  }
}

// Nakli R2 bucket: put/get/list/delete, asal R2 jaisa roop.
class FakeR2 {
  constructor() {
    this.map = new Map(); // key -> Uint8Array
  }
  async put(key, value) {
    let bytes;
    if (typeof value === "string") bytes = new TextEncoder().encode(value);
    else if (value instanceof ArrayBuffer) bytes = new Uint8Array(value);
    else if (value instanceof Uint8Array) bytes = value;
    else throw new Error("FakeR2: anjaan value roop");
    this.map.set(key, new Uint8Array(bytes));
    return { key, size: bytes.byteLength };
  }
  async get(key) {
    const bytes = this.map.get(key);
    if (!bytes) return null;
    return {
      key,
      size: bytes.byteLength,
      body: bytes,
      async text() {
        return new TextDecoder().decode(bytes);
      },
      async arrayBuffer() {
        return bytes.buffer.slice(
          bytes.byteOffset,
          bytes.byteOffset + bytes.byteLength,
        );
      },
    };
  }
  async list({ prefix = "", limit = 1000 } = {}) {
    const objects = [...this.map.entries()]
      .filter(([k]) => k.startsWith(prefix))
      .sort(([a], [b]) => a.localeCompare(b))
      .slice(0, limit)
      .map(([key, bytes]) => ({ key, size: bytes.byteLength }));
    return { objects, truncated: false };
  }
  async delete(keys) {
    for (const k of Array.isArray(keys) ? keys : [keys]) this.map.delete(k);
  }
}
globalThis.Response = FakeResponse;

let currentHub = null;

class FakeSocket {
  constructor(isClient) {
    this.isClient = isClient;
    this.readyState = 1;
    this.inbox = [];
    this.waiters = [];
    this.attachment = null;
    this.peer = null;
    this.closeCode = null;
  }
  serializeAttachment(data) {
    this.attachment = structuredClone(data);
  }
  deserializeAttachment() {
    return this.attachment ? structuredClone(this.attachment) : null;
  }
  send(text) {
    if (this.readyState !== 1) throw new Error("socket band hai");
    if (this.isClient) {
      const server = this.peer;
      queueMicrotask(() => currentHub.webSocketMessage(server, text));
    } else {
      this.peer.inbox.push(JSON.parse(text));
      this.peer.wake();
    }
  }
  close(code = 1000, _reason = "") {
    if (this.readyState !== 1) return;
    this.readyState = 3;
    this.closeCode = code;
    const peer = this.peer;
    if (peer && peer.readyState === 1) {
      peer.readyState = 3;
      peer.closeCode = code;
      peer.wake();
    }
    // Cloudflare me server ke band karne par bhi webSocketClose aata hai.
    const server = this.isClient ? peer : this;
    queueMicrotask(() => currentHub.webSocketClose(server, code, ""));
  }
  wake() {
    for (const w of this.waiters.splice(0)) w();
  }
  async next(timeoutMs = 3000) {
    const deadline = Date.now() + timeoutMs;
    while (this.inbox.length === 0) {
      if (this.readyState !== 1) {
        throw new Error(`socket band ho gaya (code ${this.closeCode})`);
      }
      if (Date.now() > deadline) throw new Error("message ka intezaar khatm");
      await new Promise((resolve) => {
        this.waiters.push(resolve);
        setTimeout(resolve, 25);
      });
    }
    return this.inbox.shift();
  }
  sendJson(obj) {
    this.send(JSON.stringify(obj));
  }
}

globalThis.WebSocketRequestResponsePair = class {
  constructor(request, response) {
    this.request = request;
    this.response = response;
  }
};

globalThis.WebSocketPair = class {
  constructor() {
    const client = new FakeSocket(true);
    const server = new FakeSocket(false);
    client.peer = server;
    server.peer = client;
    this[0] = client;
    this[1] = server;
  }
};

class FakeStorage {
  constructor() {
    this.map = new Map();
  }
  async get(key) {
    const v = this.map.get(key);
    return v === undefined ? undefined : structuredClone(v);
  }
  async put(key, value) {
    // Asli DO storage jaisa: put(key, value) ya put({key: value, ...}).
    if (typeof key === "object") {
      for (const [k, v] of Object.entries(key)) this.map.set(k, structuredClone(v));
      return;
    }
    this.map.set(key, structuredClone(value));
  }
  async delete(key) {
    if (Array.isArray(key)) return key.filter((k) => this.map.delete(k)).length;
    return this.map.delete(key);
  }
  async list({ prefix = "" } = {}) {
    const out = new Map();
    for (const [k, v] of this.map) {
      if (k.startsWith(prefix)) out.set(k, structuredClone(v));
    }
    return out;
  }
}

const { default: worker, PhoneHub } = await import("../src/index.js");

const TOKEN = "test-admin-token-0123456789";
const SECRET = "phone-secret-0123456789abcdef";

function makeRelay(envExtra = {}) {
  const storage = new FakeStorage();
  const sockets = new Set();
  const state = {
    storage,
    autoResponse: null,
    setWebSocketAutoResponse(pair) {
      this.autoResponse = pair;
    },
    acceptWebSocket(ws) {
      sockets.add(ws);
    },
    getWebSockets() {
      return [...sockets].filter((ws) => ws.readyState === 1);
    },
  };
  const env = { ADMIN_TOKEN: TOKEN, FILES: new FakeR2(), ...envExtra };
  const hub = new PhoneHub(state, env);
  currentHub = hub;
  env.PHONE_HUB = {
    idFromName: () => "main",
    get: () => ({ fetch: (req) => hub.fetch(req) }),
  };
  return { hub, env, storage };
}

async function admin(env, method, path, body, token = TOKEN) {
  const res = await worker.fetch(
    new Request(`https://relay.test${path}`, {
      method,
      headers: {
        authorization: `Bearer ${token}`,
        "content-type": "application/json",
      },
      body: body === undefined ? undefined : JSON.stringify(body),
    }),
    env,
  );
  return { status: res.status, data: await res.json() };
}

async function connectPhone(env) {
  const res = await worker.fetch(
    new Request("https://relay.test/device", {
      headers: { upgrade: "websocket" },
    }),
    env,
  );
  assert.equal(res.status, 101);
  return res.webSocket;
}

async function pairAndClaim(env, { code = "123456", name = "Pixel" } = {}) {
  const phone = await connectPhone(env);
  phone.sendJson({
    type: "pair",
    code,
    device_id: "phone-1",
    secret: SECRET,
    name,
    battery: 82,
    android: "15",
  });
  const pending = await phone.next();
  assert.equal(pending.type, "pair_pending");
  const claim = await admin(env, "POST", "/pair/claim", { code });
  assert.equal(claim.status, 200);
  assert.equal(claim.data.device_id, "phone-1");
  const paired = await phone.next();
  assert.equal(paired.type, "paired");
  return phone;
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

test("pair -> claim -> devices -> command -> jawab; code ek hi baar", async () => {
  const { env, storage } = makeRelay();
  const phone = await pairAndClaim(env);

  // Secret saaf roop me kahin store nahi hai, sirf hash hai.
  const stored = JSON.stringify([...storage.map.values()]);
  assert.ok(!stored.includes(SECRET), "secret saaf roop me store ho gaya!");
  const record = storage.map.get("device:phone-1");
  assert.match(record.secret_hash, /^[0-9a-f]{64}$/);

  // Wahi code dobara claim nahi hoga.
  const again = await admin(env, "POST", "/pair/claim", { code: "123456" });
  assert.equal(again.status, 404);
  assert.equal(again.data.code, "code_not_found");

  const devices = await admin(env, "GET", "/devices");
  assert.equal(devices.data.devices.length, 1);
  assert.equal(devices.data.devices[0].online, true);
  assert.equal(devices.data.devices[0].battery, 82);
  assert.equal(devices.data.devices[0].name, "Pixel");

  // Naam se command, phone jawab deta hai.
  const commandPromise = admin(env, "POST", "/command", {
    name: "pixel", // bade-chhote akshar ka farq nahi
    cmd: "tap",
    args: { x: 10, y: 20 },
  });
  const sent = await phone.next();
  assert.equal(sent.cmd, "tap");
  assert.deepEqual(sent.args, { x: 10, y: 20 });
  phone.sendJson({ id: sent.id, ok: true, result: { tapped: true } });
  const command = await commandPromise;
  assert.equal(command.status, 200);
  assert.deepEqual(command.data.result, { tapped: true });
});

test("galat code 404, purana code 410, ek code do phone par nahi", async () => {
  const { env, hub } = makeRelay();
  const phone = await connectPhone(env);
  phone.sendJson({
    type: "pair",
    code: "654321",
    device_id: "phone-1",
    secret: SECRET,
    name: "Pixel",
  });
  assert.equal((await phone.next()).type, "pair_pending");

  const wrong = await admin(env, "POST", "/pair/claim", { code: "000000" });
  assert.equal(wrong.status, 404);
  assert.equal(wrong.data.code, "code_not_found");

  // Dusra phone wahi code maange to mana.
  const other = await connectPhone(env);
  other.sendJson({
    type: "pair",
    code: "654321",
    device_id: "phone-2",
    secret: SECRET,
    name: "Dusra",
  });
  const clash = await other.next();
  assert.equal(clash.code, "code_in_use");

  // Code ki miyad khatm karke claim karo.
  hub.sockets()[0].attachment.expires_at = Date.now() - 1000;
  const expired = await admin(env, "POST", "/pair/claim", { code: "654321" });
  assert.equal(expired.status, 410);
  assert.equal(expired.data.code, "code_expired");
  assert.equal((await phone.next()).code, "pair_expired");
});

test("hello: galat secret band, sahi secret judta hai; offline par 409", async () => {
  const { env } = makeRelay();
  const phone = await pairAndClaim(env);
  phone.close();
  await sleep(20);

  // Offline phone ko command: saaf 409 "phone offline hai".
  const offline = await admin(env, "POST", "/command", {
    device_id: "phone-1",
    cmd: "screen",
    args: {},
  });
  assert.equal(offline.status, 409);
  assert.match(offline.data.error, /phone offline hai/);

  // Anjaan device: 404.
  const unknown = await admin(env, "POST", "/command", {
    device_id: "nahi-hai",
    cmd: "screen",
  });
  assert.equal(unknown.status, 404);

  const bad = await connectPhone(env);
  bad.sendJson({
    type: "hello",
    device_id: "phone-1",
    secret: "galat-secret-0123456789",
    name: "Pixel",
  });
  assert.equal((await bad.next()).code, "bad_secret");
  await sleep(20);
  assert.equal(bad.readyState, 3);

  const good = await connectPhone(env);
  good.sendJson({
    type: "hello",
    device_id: "phone-1",
    secret: SECRET,
    name: "Pixel",
    battery: 55,
    android: "15",
  });
  assert.equal((await good.next()).type, "hello_ok");
  const devices = await admin(env, "GET", "/devices");
  assert.equal(devices.data.devices[0].online, true);
  assert.equal(devices.data.devices[0].battery, 55);
});

test("bina/galat admin token 401; phone error 502; unpair ke baad hello mana", async () => {
  const { env } = makeRelay();
  const phone = await pairAndClaim(env);

  const noAuth = await admin(env, "GET", "/devices", undefined, "galat");
  assert.equal(noAuth.status, 401);

  const commandPromise = admin(env, "POST", "/command", {
    device_id: "phone-1",
    cmd: "tap",
    args: { x: 1, y: 2 },
  });
  const sent = await phone.next();
  phone.sendJson({ id: sent.id, ok: false, error: "screen band hai" });
  const failed = await commandPromise;
  assert.equal(failed.status, 502);
  assert.match(failed.data.error, /screen band hai/);

  const unpair = await admin(env, "POST", "/unpair", { device_id: "phone-1" });
  assert.equal(unpair.status, 200);
  assert.equal((await phone.next()).type, "unpaired");
  const devices = await admin(env, "GET", "/devices");
  assert.equal(devices.data.devices.length, 0);

  const again = await connectPhone(env);
  again.sendJson({
    type: "hello",
    device_id: "phone-1",
    secret: SECRET,
    name: "Pixel",
  });
  assert.equal((await again.next()).code, "not_paired");
});

test("command ka jawab na aaye to timeout 504", async () => {
  const { env } = makeRelay({ COMMAND_TIMEOUT_MS: "1000" });
  const phone = await pairAndClaim(env);
  const commandPromise = admin(env, "POST", "/command", {
    device_id: "phone-1",
    cmd: "screen",
    args: {},
  });
  const sent = await phone.next();
  assert.equal(sent.cmd, "screen");
  // Jawab nahi bhejte.
  const result = await commandPromise;
  assert.equal(result.status, 504);
  assert.equal(result.data.code, "command_timeout");
});

test("auto-response ping/pong, error details aur per-command timeout", async () => {
  const { env, hub } = makeRelay();
  // Hibernation ping: exact {"type":"ping"} par bina jaage pong.
  assert.equal(hub.state.autoResponse.request, '{"type":"ping"}');
  assert.equal(hub.state.autoResponse.response, '{"type":"pong"}');

  const phone = await pairAndClaim(env);
  // Phone error ke saath candidates/diff bheje to admin tak pahunche.
  const commandPromise = admin(env, "POST", "/command", {
    device_id: "phone-1",
    cmd: "tap",
    args: { ref: "@e9" },
  });
  const sent = await phone.next();
  phone.sendJson({
    id: sent.id,
    ok: false,
    error: "ref nahi mila",
    result: { candidates: ['@e1 [button] "OK" tap'], diff: ["+ @e1"] },
  });
  const failed = await commandPromise;
  assert.equal(failed.status, 502);
  assert.deepEqual(failed.data.result.candidates, ['@e1 [button] "OK" tap']);

  // Per-command timeout_ms (batch/wait_for ke liye), env default 30s hai.
  const started = Date.now();
  const slowPromise = admin(env, "POST", "/command", {
    device_id: "phone-1",
    cmd: "batch",
    args: { steps: [] },
    timeout_ms: 1000,
  });
  const slowSent = await phone.next();
  assert.equal(slowSent.cmd, "batch");
  const slow = await slowPromise;
  assert.equal(slow.status, 504);
  assert.ok(Date.now() - started < 5000, "timeout_ms lagu nahi hua");
});

// ---------- route memory ----------

const SAMPLE_ROUTE = {
  name: "whatsapp bhejo",
  package: "com.whatsapp",
  app_version: "2.24.1",
  created_at: "2026-12-13T00:00:00.000Z",
  slots: [{ name: "text1", field: "Message" }],
  steps: [
    {
      cmd: "open_app",
      args: { package: "com.whatsapp" },
      screen_before: null,
      screen_after: { package: "com.whatsapp", hash: "aaa", line_hashes: ["x"] },
    },
    {
      cmd: "type",
      args: { slot: "text1", fingerprint: "com.whatsapp|EditText|input|message" },
      screen_before: { package: "com.whatsapp", hash: "aaa", line_hashes: ["x"] },
      screen_after: { package: "com.whatsapp", hash: "bbb", line_hashes: ["x", "y"] },
    },
    {
      cmd: "tap",
      args: { fingerprint: "com.whatsapp|Button|button|send" },
      label: "Send",
      danger: true,
      screen_before: { package: "com.whatsapp", hash: "bbb", line_hashes: ["x", "y"] },
      screen_after: { package: "com.whatsapp", hash: "aaa", line_hashes: ["x"] },
    },
  ],
};

test("route memory: put/list/get/meta/delete, text wala type mana, unpair saaf", async () => {
  const { env } = makeRelay();
  await pairAndClaim(env);

  const put = await admin(env, "POST", "/routes/put", {
    device: "Pixel",
    name: "whatsapp bhejo",
    route: SAMPLE_ROUTE,
  });
  assert.equal(put.status, 200);
  assert.equal(put.data.route.step_count, 3);
  assert.equal(put.data.route.device_id, "phone-1");
  assert.equal(put.data.route.steps, undefined); // suchi/meta me steps nahi

  const list = await admin(env, "GET", "/routes?device=Pixel");
  assert.equal(list.data.routes.length, 1);
  assert.equal(list.data.routes[0].app_version, "2.24.1");

  const got = await admin(
    env,
    "GET",
    "/routes/get?device=phone-1&name=" + encodeURIComponent("whatsapp bhejo"),
  );
  assert.equal(got.status, 200);
  assert.equal(got.data.route.steps.length, 3);
  // Niji text route me kahin nahi hai.
  assert.ok(!JSON.stringify(got.data.route).includes("gupt sandesh"));

  // Type kadam me asal text ghusane ki koshish: relay mana karega.
  const badRoute = structuredClone(SAMPLE_ROUTE);
  badRoute.steps[1].args = { text: "gupt sandesh" };
  const bad = await admin(env, "POST", "/routes/put", {
    device: "Pixel",
    name: "bura",
    route: badRoute,
  });
  assert.equal(bad.status, 400);
  assert.equal(bad.data.code, "route_has_text");

  // App version badla: stale chinhit; safal replay par saaf.
  const stale = await admin(env, "POST", "/routes/meta", {
    device: "Pixel",
    name: "whatsapp bhejo",
    stale: true,
    seen_app_version: "2.25.0",
  });
  assert.equal(stale.data.route.stale, true);
  const replayed = await admin(env, "POST", "/routes/meta", {
    device: "Pixel",
    name: "whatsapp bhejo",
    stale: false,
    replayed_ok: true,
  });
  assert.equal(replayed.data.route.stale, false);
  assert.equal(replayed.data.route.replay_count, 1);
  assert.ok(replayed.data.route.last_replay_ok_at);

  const missing = await admin(
    env,
    "GET",
    "/routes/get?device=Pixel&name=nahi-hai",
  );
  assert.equal(missing.status, 404);
  assert.equal(missing.data.code, "route_not_found");

  // Bina admin token route nahi milega.
  const noAuth = await admin(env, "GET", "/routes", undefined, "galat");
  assert.equal(noAuth.status, 401);

  // Unpair par raaste bhi saaf.
  await admin(env, "POST", "/unpair", { device_id: "phone-1" });
  const after = await admin(env, "GET", "/routes");
  assert.equal(after.data.routes.length, 0);
});

// ---------- file transfer (R2 + signed token) ----------

async function rawFetch(env, method, url, { body, token } = {}) {
  const headers = {};
  if (token) headers.authorization = `Bearer ${token}`;
  if (body !== undefined && !(body instanceof Uint8Array)) {
    headers["content-type"] = "application/json";
  }
  const res = await worker.fetch(
    new Request(url, {
      method,
      headers,
      body:
        body === undefined
          ? undefined
          : body instanceof Uint8Array
            ? body
            : JSON.stringify(body),
    }),
    env,
  );
  return res;
}

test("file transfer: sign -> tukde put -> status/resume -> complete -> get -> delete", async () => {
  const { env } = makeRelay();
  const chunkSize = 8 * 1024 * 1024;
  // 2 tukde: pehla poora 8MB, dusra chhota. (Nakli R2 memory me hai.)
  const size = chunkSize + 5;
  const sign = await admin(env, "POST", "/files/sign", {
    op: "put",
    size,
    filename: "video.mp4",
  });
  assert.equal(sign.status, 200);
  assert.equal(sign.data.chunks, 2);
  assert.equal(sign.data.chunk_size, chunkSize);
  const { key, url_template, status_url, complete_url } = sign.data;
  assert.match(key, /^f\/[A-Za-z0-9-]+$/);

  // Dusra tukda pehle chadhao (kram ulta bhi chalega).
  const part1 = new Uint8Array([1, 2, 3, 4, 5]);
  let res = await rawFetch(env, "PUT", url_template.replace("{index}", "1"), {
    body: part1,
  });
  assert.equal(res.status, 200);

  // Status (signed token se, bina admin): sirf tukda 1 pahuncha — resume yahi se.
  res = await rawFetch(env, "GET", status_url);
  let data = await res.json();
  assert.deepEqual(data.parts, [{ index: 1, size: 5 }]);
  assert.equal(data.complete, false);

  // Adhoori file par complete mana, missing suchi ke saath.
  res = await rawFetch(env, "POST", complete_url, {
    body: { key, filename: "video.mp4", size, chunks: 2, chunk_size: chunkSize },
  });
  assert.equal(res.status, 409);
  data = await res.json();
  assert.deepEqual(data.missing, [0]);

  // Pehla tukda chadhao, phir complete.
  const part0 = new Uint8Array(chunkSize).fill(7);
  res = await rawFetch(env, "PUT", url_template.replace("{index}", "0"), {
    body: part0,
  });
  assert.equal(res.status, 200);
  res = await rawFetch(env, "POST", complete_url, {
    body: {
      key,
      filename: "video.mp4",
      size,
      chunks: 2,
      chunk_size: chunkSize,
      content_type: "video/mp4",
      chunk_sha256: ["a".repeat(64), "b".repeat(64)],
    },
  });
  assert.equal(res.status, 200);
  data = await res.json();
  assert.equal(data.manifest.filename, "video.mp4");

  // Get sign (admin) -> manifest + tukde signed URL se, bina admin token.
  const getSign = await admin(env, "POST", "/files/sign", { op: "get", key });
  assert.equal(getSign.status, 200);
  res = await rawFetch(env, "GET", getSign.data.manifest_url);
  assert.equal(res.status, 200);
  assert.equal((await res.json()).manifest.size, size);

  res = await rawFetch(
    env,
    "GET",
    getSign.data.url_template.replace("{index}", "1"),
  );
  assert.equal(res.status, 200);
  assert.deepEqual([...new Uint8Array(await res.arrayBuffer())], [1, 2, 3, 4, 5]);
  res = await rawFetch(
    env,
    "GET",
    getSign.data.url_template.replace("{index}", "0"),
  );
  const got0 = new Uint8Array(await res.arrayBuffer());
  assert.equal(got0.byteLength, chunkSize);
  assert.equal(got0[0], 7);
  assert.equal(got0[chunkSize - 1], 7);

  // Put token se get nahi, get token se put nahi.
  res = await rawFetch(env, "GET", url_template.replace("{index}", "0"));
  assert.equal(res.status, 401);
  res = await rawFetch(
    env,
    "PUT",
    getSign.data.url_template.replace("{index}", "0"),
    { body: part1 },
  );
  assert.equal(res.status, 401);

  // Bina admin sign nahi banta; delete ke baad kuch nahi bachta.
  const noAuth = await admin(
    env,
    "POST",
    "/files/sign",
    { op: "put", size: 10 },
    "galat",
  );
  assert.equal(noAuth.status, 401);
  const del = await admin(env, "POST", "/files/delete", { key });
  assert.equal(del.data.deleted, 3); // 2 tukde + manifest
  assert.equal(env.FILES.map.size, 0);
});

test("file token: chhedchhaad, purana token, dusri file ka token — sab mana", async () => {
  const { env } = makeRelay();
  const sign = await admin(env, "POST", "/files/sign", { op: "put", size: 10 });
  const url = sign.data.url_template.replace("{index}", "0");

  // Dastakhat bigaado.
  const tampered = url.slice(0, -2) + (url.endsWith("aa") ? "bb" : "aa");
  let res = await rawFetch(env, "PUT", tampered, { body: new Uint8Array(10) });
  assert.equal(res.status, 401);

  // Token hi nahi.
  res = await rawFetch(env, "PUT", url.split("?")[0], {
    body: new Uint8Array(10),
  });
  assert.equal(res.status, 401);

  // Dusri file ke pate par wahi token.
  const other = url.replace(sign.data.key, "f/aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
  res = await rawFetch(env, "PUT", other, { body: new Uint8Array(10) });
  assert.equal(res.status, 401);

  // Seema se bada tukda / ank.
  res = await rawFetch(env, "PUT", sign.data.url_template.replace("{index}", "5"), {
    body: new Uint8Array(10),
  });
  assert.equal(res.status, 400);

  // Aakar seema: 2GB se badi file sign hi nahi hogi.
  const tooBig = await admin(env, "POST", "/files/sign", {
    op: "put",
    size: 3 * 1024 * 1024 * 1024,
  });
  assert.equal(tooBig.status, 413);
  assert.equal(tooBig.data.code, "file_too_big");

  // R2 binding na ho to saaf 500, chup-chaap fail nahi.
  const noR2 = makeRelay({ FILES: undefined });
  const unavailable = await admin(noR2.env, "POST", "/files/sign", {
    op: "put",
    size: 10,
  });
  assert.equal(unavailable.status, 500);
  assert.equal(unavailable.data.code, "files_not_configured");
});

test("bada jawab relay par: lifafa + gine hue tukde (sha256) se poora wapas", async () => {
  const { env } = makeRelay();
  const phone = await pairAndClaim(env);
  const { randomBytes } = await import("node:crypto");
  const big = { base64: randomBytes(62000).toString("base64") };
  const commandPromise = admin(env, "POST", "/command", { name: "pixel", cmd: "screenshot", args: {}, pieces: true });
  const sent = await phone.next();
  phone.sendJson({ id: sent.id, ok: true, result: big });
  const command = await commandPromise;
  assert.equal(command.status, 200);
  const env2 = command.data.result;
  assert.ok(env2._rbig && env2.v === 2, "lifafa aana chahiye");
  assert.ok(JSON.stringify(command.data).length < 600, "lifafa chhota");
  const { createHash } = await import("node:crypto");
  const { gunzipSync } = await import("node:zlib");
  const parts = [];
  for (let seq = 0; seq < env2.chunks; seq++) {
    const p = await admin(env, "POST", "/result/piece", { id: env2._rbig, seq });
    assert.equal(p.status, 200);
    const bytes = Buffer.from(p.data.b64, "base64");
    assert.equal(createHash("sha256").update(bytes).digest("hex"), p.data.sha256);
    assert.equal(p.data.offset, seq * env2.chunk);
    parts.push(bytes);
  }
  // Gira tukda chhote hisson me (har jawab < 1,369 B).
  const sub = await admin(env, "POST", "/result/piece", { id: env2._rbig, seq: 1, sub: 768, len: 768 });
  assert.equal(sub.status, 200, JSON.stringify(sub.data));
  assert.ok(JSON.stringify(sub.data).length < 1369);
  assert.deepEqual(Buffer.from(sub.data.b64, "base64"), parts[1].subarray(768, 1536));
  const all = Buffer.concat(parts);
  assert.equal(createHash("sha256").update(all).digest("hex"), env2.sha256);
  assert.deepEqual(JSON.parse(gunzipSync(all).toString()), big);
  // Chhota jawab waisa hi, bina lifafe; pieces na maange to purana bartav.
  const small = admin(env, "POST", "/command", { name: "pixel", cmd: "status", args: {}, pieces: true });
  const s2 = await phone.next();
  phone.sendJson({ id: s2.id, ok: true, result: { ok: 1 } });
  assert.deepEqual((await small).data.result, { ok: 1 });
  const missing = await admin(env, "POST", "/result/piece", { id: "0123456789abcdef", seq: 0 });
  assert.equal(missing.status, 404);
  assert.equal(missing.data.code, "big_expired");
});
