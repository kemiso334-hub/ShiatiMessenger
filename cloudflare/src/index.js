import { DurableObject } from "cloudflare:workers";

/**
 * Shiati Messenger — خادم Cloudflare Workers + D1 + Durable Object للدفع الفوري.
 * نفس واجهات خادم Node تماماً: /health, /api/register, /api/login, /api/users,
 * /api/conversations, /api/messages (GET/POST), /api/messages/read, /ws
 */
const TOKEN_TTL_MS = 30 * 24 * 60 * 60 * 1000;
const MAX_MESSAGE_CHARS = 2000;
const PBKDF2_ITERATIONS = 20000; // حد CPU المجاني 10ms للطلب الواحد

function jsonResponse(obj, status = 200) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Access-Control-Allow-Origin": "*",
      "Access-Control-Allow-Methods": "GET,POST,OPTIONS",
      "Access-Control-Allow-Headers": "Content-Type,Authorization",
    },
  });
}

function b64url(bytes) {
  let s = "";
  const buf = new Uint8Array(bytes);
  for (let i = 0; i < buf.length; i++) s += String.fromCharCode(buf[i]);
  return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function fromB64url(s) {
  const b64 = s.replace(/-/g, "+").replace(/_/g, "/");
  const padded = b64 + "=".repeat((4 - (b64.length % 4)) % 4);
  const bin = atob(padded);
  const bytes = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
  return bytes;
}

async function hmacSign(secret, data) {
  const key = await crypto.subtle.importKey(
    "raw", new TextEncoder().encode(secret),
    { name: "HMAC", hash: "SHA-256" }, false, ["sign", "verify"]
  );
  const sig = await crypto.subtle.sign("HMAC", key, new TextEncoder().encode(data));
  return b64url(sig);
}

async function getTokenSecret(env) {
  if (env.TOKEN_SECRET) return env.TOKEN_SECRET;
  const row = await env.DB.prepare("SELECT value FROM settings WHERE key='token_secret'").first();
  if (row) return row.value;
  const generated = Array.from(crypto.getRandomValues(new Uint8Array(32)))
    .map((b) => b.toString(16).padStart(2, "0")).join("");
  await env.DB.prepare(
    "INSERT INTO settings(key,value) VALUES('token_secret',?) ON CONFLICT(key) DO NOTHING"
  ).bind(generated).run();
  const again = await env.DB.prepare("SELECT value FROM settings WHERE key='token_secret'").first();
  return again ? again.value : generated;
}

async function signToken(env, userId, username) {
  const secret = await getTokenSecret(env);
  const payload = b64url(new TextEncoder().encode(
    JSON.stringify({ uid: userId, usr: username, exp: Date.now() + TOKEN_TTL_MS })));
  const sig = await hmacSign(secret, payload);
  return payload + "." + sig;
}

async function verifyToken(env, token) {
  if (!token || typeof token !== "string") return null;
  const dot = token.indexOf(".");
  if (dot <= 0) return null;
  const payload = token.slice(0, dot);
  const sig = token.slice(dot + 1);
  const secret = await getTokenSecret(env);
  const expected = await hmacSign(secret, payload);
  if (sig.length !== expected.length) return null;
  let mismatch = 0;
  for (let i = 0; i < sig.length; i++) mismatch |= sig.charCodeAt(i) ^ expected.charCodeAt(i);
  if (mismatch !== 0) return null;
  try {
    const data = JSON.parse(new TextDecoder().decode(fromB64url(payload)));
    if (!data.exp || Date.now() > data.exp) return null;
    return data;
  } catch (e) {
    return null;
  }
}

async function hashPassword(password) {
  const saltBytes = crypto.getRandomValues(new Uint8Array(16));
  const saltHex = Array.from(saltBytes).map((b) => b.toString(16).padStart(2, "0")).join("");
  const key = await crypto.subtle.importKey(
    "raw", new TextEncoder().encode(password), "PBKDF2", false, ["deriveBits"]);
  const bits = await crypto.subtle.deriveBits(
    { name: "PBKDF2", salt: saltBytes, iterations: PBKDF2_ITERATIONS, hash: "SHA-256" },
    key, 512);
  const hashHex = Array.from(new Uint8Array(bits))
    .map((b) => b.toString(16).padStart(2, "0")).join("");
  return { salt: saltHex, hash: hashHex };
}

async function verifyPassword(password, saltHex, expectedHex) {
  const saltBytes = new Uint8Array(saltHex.match(/.{1,2}/g).map((h) => parseInt(h, 16)));
  const key = await crypto.subtle.importKey(
    "raw", new TextEncoder().encode(password), "PBKDF2", false, ["deriveBits"]);
  const bits = await crypto.subtle.deriveBits(
    { name: "PBKDF2", salt: saltBytes, iterations: PBKDF2_ITERATIONS, hash: "SHA-256" },
    key, 512);
  const actualHex = Array.from(new Uint8Array(bits))
    .map((b) => b.toString(16).padStart(2, "0")).join("");
  if (actualHex.length !== expectedHex.length) return false;
  let mismatch = 0;
  for (let i = 0; i < actualHex.length; i++) mismatch |= actualHex.charCodeAt(i) ^ expectedHex.charCodeAt(i);
  return mismatch === 0;
}

async function authUser(request, env) {
  const header = request.headers.get("Authorization") || "";
  const match = /^Bearer\s+(.+)$/i.exec(header);
  if (!match) return null;
  const data = await verifyToken(env, match[1]);
  if (!data) return null;
  const user = await env.DB.prepare("SELECT id, username FROM users WHERE id=?").bind(data.uid).first();
  return user || null;
}

async function pushToUser(env, userId, obj) {
  try {
    const id = env.HUB.idFromName("user:" + userId);
    const stub = env.HUB.get(id);
    await stub.fetch("https://hub/push", { method: "POST", body: JSON.stringify(obj) });
  } catch (e) { /* المستخدم غير متصل */ }
}

const USERNAME_RE = /^[a-zA-Z0-9_]{3,20}$/;

export class ChatHub extends DurableObject {
  async fetch(request) {
    const url = new URL(request.url);
    if (url.pathname === "/push" && request.method === "POST") {
      const payload = await request.text();
      for (const ws of this.ctx.getWebSockets()) {
        try { ws.send(payload); } catch (e) {}
      }
      return new Response("ok");
    }
    if (url.pathname === "/ws") {
      const pair = new WebSocketPair();
      const client = pair[0];
      const server = pair[1];
      this.ctx.acceptWebSocket(server);
      return new Response(null, { status: 101, webSocket: client });
    }
    return new Response("not found", { status: 404 });
  }

  async webSocketMessage(ws, message) {
    try {
      const obj = JSON.parse(message);
      if (obj && obj.type === "ping") ws.send(JSON.stringify({ type: "pong" }));
    } catch (e) {}
  }
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const route = url.pathname;

    if (request.method === "OPTIONS") {
      return new Response(null, {
        status: 204,
        headers: {
          "Access-Control-Allow-Origin": "*",
          "Access-Control-Allow-Methods": "GET,POST,OPTIONS",
          "Access-Control-Allow-Headers": "Content-Type,Authorization",
        },
      });
    }

    if (route === "/health" && request.method === "GET") {
      return jsonResponse({ ok: true });
    }

    // WebSocket: تحقق من الرمز ثم حوّل للمخزن الدائم الخاص بالمستخدم
    if (route === "/ws") {
      const data = await verifyToken(env, url.searchParams.get("token") || "");
      if (!data) return new Response("unauthorized", { status: 401 });
      const user = await env.DB.prepare("SELECT id FROM users WHERE id=?").bind(data.uid).first();
      if (!user) return new Response("unauthorized", { status: 401 });
      const id = env.HUB.idFromName("user:" + user.id);
      const stub = env.HUB.get(id);
      return stub.fetch(request);
    }

    if (route === "/api/register" && request.method === "POST") {
      let body = null;
      try { body = await request.json(); } catch (e) {}
      if (!body) return jsonResponse({ error: "invalid_json" }, 400);
      const username = String(body.username || "").trim();
      const password = String(body.password || "");
      if (!USERNAME_RE.test(username)) return jsonResponse({ error: "invalid_username" }, 400);
      if (password.length < 6) return jsonResponse({ error: "password_too_short" }, 400);
      const existing = await env.DB.prepare(
        "SELECT id FROM users WHERE username=? COLLATE NOCASE").bind(username).first();
      if (existing) return jsonResponse({ error: "username_taken" }, 409);
      const { salt, hash } = await hashPassword(password);
      const info = await env.DB.prepare(
        "INSERT INTO users(username, pass_hash, salt, created_at) VALUES(?,?,?,?)"
      ).bind(username, hash, salt, Date.now()).run();
      const userId = info.meta.last_row_id;
      return jsonResponse({ token: await signToken(env, userId, username), username }, 201);
    }

    if (route === "/api/login" && request.method === "POST") {
      let body = null;
      try { body = await request.json(); } catch (e) {}
      if (!body) return jsonResponse({ error: "invalid_json" }, 400);
      const username = String(body.username || "").trim();
      const password = String(body.password || "");
      const user = await env.DB.prepare(
        "SELECT id, username, pass_hash, salt FROM users WHERE username=? COLLATE NOCASE"
      ).bind(username).first();
      if (!user || !(await verifyPassword(password, user.salt, user.pass_hash))) {
        return jsonResponse({ error: "invalid_credentials" }, 401);
      }
      return jsonResponse({ token: await signToken(env, user.id, user.username), username: user.username });
    }

    const me = await authUser(request, env);
    if (!me) return jsonResponse({ error: "unauthorized" }, 401);

    if (route === "/api/users" && request.method === "GET") {
      const q = (url.searchParams.get("q") || "").trim();
      const like = "%" + q.replace(/[%_]/g, "\\$&") + "%";
      const rows = await env.DB.prepare(
        "SELECT username, created_at FROM users WHERE username LIKE ? ESCAPE '\\' AND id != ? ORDER BY username LIMIT 20"
      ).bind(like, me.id).all();
      return jsonResponse({
        users: (rows.results || []).map((r) => ({ username: r.username, created_at: r.created_at })),
      });
    }

    if (route === "/api/conversations" && request.method === "GET") {
      const rows = await env.DB.prepare(`
        SELECT u.id AS peer_id, u.username AS peer_name,
               (SELECT body FROM messages m WHERE (m.sender_id=u.id AND m.recipient_id=?) OR (m.sender_id=? AND m.recipient_id=u.id) ORDER BY m.id DESC LIMIT 1) AS last_body,
               (SELECT created_at FROM messages m WHERE (m.sender_id=u.id AND m.recipient_id=?) OR (m.sender_id=? AND m.recipient_id=u.id) ORDER BY m.id DESC LIMIT 1) AS last_at,
               (SELECT COUNT(*) FROM messages m WHERE m.sender_id=u.id AND m.recipient_id=? AND m.read_at IS NULL) AS unread
        FROM users u
        WHERE EXISTS (SELECT 1 FROM messages m WHERE (m.sender_id=u.id AND m.recipient_id=?) OR (m.sender_id=? AND m.recipient_id=u.id))
        ORDER BY last_at DESC
      `).bind(me.id, me.id, me.id, me.id, me.id, me.id, me.id).all();
      return jsonResponse({
        conversations: (rows.results || []).map((p) => ({
          username: p.peer_name,
          last_body: p.last_body,
          last_at: p.last_at,
          unread: p.unread,
        })),
      });
    }

    if (route === "/api/messages" && request.method === "GET") {
      const peerName = (url.searchParams.get("user") || "").trim();
      const after = parseInt(url.searchParams.get("after") || "0", 10) || 0;
      const limit = Math.min(200, Math.max(1, parseInt(url.searchParams.get("limit") || "100", 10) || 100));
      const peer = await env.DB.prepare(
        "SELECT id, username FROM users WHERE username=? COLLATE NOCASE").bind(peerName).first();
      if (!peer) return jsonResponse({ error: "user_not_found" }, 404);
      const rows = await env.DB.prepare(`
        SELECT id, sender_id, recipient_id, body, created_at, read_at FROM messages
        WHERE id > ? AND ((sender_id=? AND recipient_id=?) OR (sender_id=? AND recipient_id=?))
        ORDER BY id ASC LIMIT ?
      `).bind(after, me.id, peer.id, peer.id, me.id, limit).all();
      return jsonResponse({
        messages: (rows.results || []).map((m) => ({
          id: m.id,
          from: m.sender_id === me.id ? me.username : peer.username,
          to: m.sender_id === me.id ? peer.username : me.username,
          body: m.body,
          created_at: m.created_at,
          read: m.read_at != null,
        })),
      });
    }

    if (route === "/api/messages" && request.method === "POST") {
      let body = null;
      try { body = await request.json(); } catch (e) {}
      if (!body) return jsonResponse({ error: "invalid_json" }, 400);
      const to = String(body.to || "").trim();
      const text = String(body.body || "").trim();
      if (!to || !text) return jsonResponse({ error: "invalid_message" }, 400);
      if (text.length > MAX_MESSAGE_CHARS) return jsonResponse({ error: "message_too_long" }, 400);
      const peer = await env.DB.prepare(
        "SELECT id, username FROM users WHERE username=? COLLATE NOCASE").bind(to).first();
      if (!peer) return jsonResponse({ error: "user_not_found" }, 404);
      if (peer.id === me.id) return jsonResponse({ error: "cannot_message_self" }, 400);
      const now = Date.now();
      const info = await env.DB.prepare(
        "INSERT INTO messages(sender_id, recipient_id, body, created_at) VALUES(?,?,?,?)"
      ).bind(me.id, peer.id, text, now).run();
      const message = {
        id: info.meta.last_row_id,
        from: me.username,
        to: peer.username,
        body: text,
        created_at: now,
        read: false,
      };
      await pushToUser(env, peer.id, { type: "message", message });
      return jsonResponse(message, 201);
    }

    if (route === "/api/messages/read" && request.method === "POST") {
      let body = null;
      try { body = await request.json(); } catch (e) {}
      if (!body) return jsonResponse({ error: "invalid_json" }, 400);
      const from = String(body.from || "").trim();
      const peer = await env.DB.prepare(
        "SELECT id FROM users WHERE username=? COLLATE NOCASE").bind(from).first();
      if (!peer) return jsonResponse({ error: "user_not_found" }, 404);
      await env.DB.prepare(
        "UPDATE messages SET read_at=? WHERE sender_id=? AND recipient_id=? AND read_at IS NULL"
      ).bind(Date.now(), peer.id, me.id).run();
      await pushToUser(env, peer.id, { type: "read", from: me.username });
      return jsonResponse({ ok: true });
    }

    return jsonResponse({ error: "not_found" }, 404);
  },
};
