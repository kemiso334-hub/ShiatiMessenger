import { DurableObject } from "cloudflare:workers";

/**
 * Shiati Messenger — خادم Cloudflare Workers + D1 + Durable Object للدفع الفوري.
 * نفس واجهات خادم Node تماماً: /health, /api/register, /api/login, /api/users,
 * /api/conversations, /api/groups (+members/messages/read), /api/messages, /ws
 * الحسابات: اسم مستخدم و/أو بريد و/أو هاتف (أيٌّ منها للدخول).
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
  const user = await env.DB.prepare("SELECT * FROM users WHERE id=?").bind(data.uid).first();
  return user || null;
}

// ---------- المالك والحظر والتحقق ----------
function ownerIdentifier(env) {
  return String((env && env.OWNER_IDENTIFIER) || "").trim().toLowerCase();
}
function matchesOwnerIdentifier(env, u) {
  const ownerId = ownerIdentifier(env);
  if (!ownerId || !u) return false;
  if (u.email && u.email.toLowerCase() === ownerId) return true;
  if (u.phone && normalizePhone(u.phone) === normalizePhone(ownerId)) return true;
  if (u.username && u.username.toLowerCase() === ownerId) return true;
  return false;
}
async function ensureOwnerRole(env, u) {
  if (u && u.role !== "owner" && matchesOwnerIdentifier(env, u)) {
    await env.DB.prepare("UPDATE users SET role='owner' WHERE id=?").bind(u.id).run();
    u.role = "owner";
  }
  return u;
}
async function isOwnerUser(env, u) {
  if (!u) return false;
  await ensureOwnerRole(env, u);
  return u.role === "owner" || matchesOwnerIdentifier(env, u);
}
// مفتاح إيقاف التطبيق عن الجميع (من لوحة المالك) — المالك مستثنى دائماً
async function appEnabled(env) {
  const row = await env.DB.prepare("SELECT value FROM settings WHERE key='app_enabled'").first();
  return !row || row.value === "1";
}
async function setAppEnabled(env, enabled) {
  await env.DB.prepare(
    "INSERT INTO settings(key,value) VALUES('app_enabled',?) ON CONFLICT(key) DO UPDATE SET value=excluded.value"
  ).bind(enabled ? "1" : "0").run();
}

let schemaPromise = null;
function ensureSchema(env) {
  if (!schemaPromise) {
    schemaPromise = (async () => {
      // محاولة إضافة كل عمود على حدة (تجاهل "العمود موجود" أدناه) — لا اعتماد على PRAGMA
      const alters = [
        "ALTER TABLE users ADD COLUMN role TEXT NOT NULL DEFAULT 'user'",
        "ALTER TABLE users ADD COLUMN status TEXT NOT NULL DEFAULT 'active'",
        "ALTER TABLE users ADD COLUMN contact_verified INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE group_members ADD COLUMN role TEXT NOT NULL DEFAULT 'member'",
      ];
      for (const sql of alters) {
        try { await env.DB.prepare(sql).run(); } catch (e) {}
      }
      try {
        await env.DB.prepare("UPDATE users SET contact_verified=1 WHERE (email IS NOT NULL OR phone IS NOT NULL) AND contact_verified=0").run();
      } catch (e) {}
      try {
        await env.DB.prepare("UPDATE group_members SET role='owner' WHERE role='member' AND EXISTS (SELECT 1 FROM groups g WHERE g.id=group_members.group_id AND g.created_by=group_members.user_id)").run();
      } catch (e) {}
    })();
  }
  return schemaPromise;
}

// ---------- الهويات: اسم مستخدم / بريد / هاتف ----------
const USERNAME_RE = /^[a-zA-Z0-9_]{3,20}$/;
const EMAIL_RE = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;
function normalizePhone(raw) {
  return String(raw || "").replace(/[\s-]/g, "").trim();
}
function classifyIdentifier(raw) {
  const v = String(raw || "").trim();
  if (v.includes("@")) return { type: "email", value: v.toLowerCase() };
  const phoneish = normalizePhone(v);
  if (/^\+?[0-9]{7,15}$/.test(phoneish) && !/[a-zA-Z_]/.test(v)) return { type: "phone", value: phoneish };
  return { type: "username", value: v };
}
async function findUserByIdentifier(env, raw) {
  const c = classifyIdentifier(raw);
  let user = null;
  if (c.type === "email") {
    user = await env.DB.prepare("SELECT * FROM users WHERE email=?").bind(c.value).first();
  } else if (c.type === "phone") {
    user = await env.DB.prepare("SELECT * FROM users WHERE phone=?").bind(c.value).first();
  }
  if (!user) user = await env.DB.prepare("SELECT * FROM users WHERE username=? COLLATE NOCASE").bind(String(raw).trim()).first();
  if (!user && c.type === "username") {
    user = await env.DB.prepare("SELECT * FROM users WHERE email=?").bind(c.value.toLowerCase()).first();
  }
  return user || null;
}
function sanitizeHandle(base) {
  let h = String(base || "user").toLowerCase().replace(/[^a-z0-9_]/g, "_").replace(/^_+|_+$/g, "");
  if (h.length < 3) h = (h + "___").slice(0, 3);
  return h.slice(0, 20);
}
async function uniqueUsername(env, base) {
  let candidate = sanitizeHandle(base);
  for (let attempt = 0; attempt < 20; attempt++) {
    const taken = await env.DB.prepare("SELECT id FROM users WHERE username=? COLLATE NOCASE").bind(candidate).first();
    if (!taken) return candidate;
    const suffix = String(Math.floor(1000 + Math.random() * 9000));
    candidate = (sanitizeHandle(base).slice(0, 16) + suffix).slice(0, 20);
  }
  return candidate;
}

async function pushToUser(env, userId, obj) {
  try {
    const id = env.HUB.idFromName("user:" + userId);
    const stub = env.HUB.get(id);
    await stub.fetch("https://hub/push", { method: "POST", body: JSON.stringify(obj) });
  } catch (e) {}
}
async function pushToUsers(env, userIds, obj) {
  for (const id of userIds) await pushToUser(env, id, obj);
}

// ---------- مجموعات: مساعدات ----------
function publicUser(user) {
  return {
    id: user.id, username: user.username, email: user.email || null, phone: user.phone || null,
    role: user.role || "user", status: user.status || "active",
    contact_verified: !!(user.contact_verified || user.email || user.phone),
    created_at: user.created_at || null,
  };
}
async function getGroupOrNull(env, groupId, meId) {
  const group = await env.DB.prepare("SELECT * FROM groups WHERE id=?").bind(groupId).first();
  if (!group) return null;
  const member = await env.DB.prepare(
    "SELECT user_id FROM group_members WHERE group_id=? AND user_id=?").bind(groupId, meId).first();
  return member ? group : null;
}
async function groupMembers(env, groupId) {
  const rows = await env.DB.prepare(`
    SELECT u.id, u.username, u.email, u.phone, gm.role AS role FROM group_members gm
    JOIN users u ON u.id = gm.user_id WHERE gm.group_id=? ORDER BY gm.joined_at ASC
  `).bind(groupId).all();
  return rows.results || [];
}
async function memberRole(env, groupId, userId) {
  const row = await env.DB.prepare(
    "SELECT role FROM group_members WHERE group_id=? AND user_id=?").bind(groupId, userId).first();
  return row ? (row.role || "member") : null;
}
async function pushToGroup(env, groupId, obj, excludeId) {
  const members = await groupMembers(env, groupId);
  await pushToUsers(env, members.filter((u) => u.id !== excludeId).map((u) => u.id), obj);
}
async function groupReadMap(env, groupId) {
  const rows = await env.DB.prepare(
    "SELECT user_id, last_read_id FROM group_reads WHERE group_id=?").bind(groupId).all();
  const map = new Map((rows.results || []).map((r) => [r.user_id, r.last_read_id]));
  return map;
}
function isGroupMessageRead(m, readMap, memberIds) {
  for (const uid of memberIds) {
    if (uid === m.sender_id) continue;
    if ((readMap.get(uid) || 0) < m.id) return false;
  }
  return true;
}
async function groupMessageJson(env, m, group, me, readMap, memberIds) {
  const sender = await env.DB.prepare("SELECT username FROM users WHERE id=?").bind(m.sender_id).first();
  let read;
  if (m.sender_id === me.id) read = isGroupMessageRead(m, readMap, memberIds);
  else read = (readMap.get(me.id) || 0) >= m.id;
  return {
    id: m.id,
    from: sender ? sender.username : "",
    to: null,
    groupId: group.id,
    groupName: group.name,
    body: m.body,
    created_at: m.created_at,
    read,
  };
}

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

async function handle(request, env) {
    await ensureSchema(env);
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

    // حالة التطبيق العامة (بلا دخول): هل التطبيق موقوف من المالك؟
    if (route === "/api/app-status" && request.method === "GET") {
      return jsonResponse({ enabled: await appEnabled(env) });
    }

    if (route === "/ws") {
      const data = await verifyToken(env, url.searchParams.get("token") || "");
      if (!data) return new Response("unauthorized", { status: 401 });
      const user = await env.DB.prepare("SELECT * FROM users WHERE id=?").bind(data.uid).first();
      if (!user) return new Response("unauthorized", { status: 401 });
      if (user.status === "banned") return new Response("banned", { status: 403 });
      await ensureOwnerRole(env, user);
      if (!(await appEnabled(env)) && !(await isOwnerUser(env, user))) return new Response("app_disabled", { status: 403 });
      const id = env.HUB.idFromName("user:" + user.id);
      const stub = env.HUB.get(id);
      return stub.fetch(request);
    }

    if (route === "/api/register" && request.method === "POST") {
      let body = null;
      try { body = await request.json(); } catch (e) {}
      if (!body) return jsonResponse({ error: "invalid_json" }, 400);
      const password = String(body.password || "");
      let username = body.username ? String(body.username).trim() : "";
      let email = body.email ? String(body.email).trim().toLowerCase() : null;
      let phone = body.phone ? normalizePhone(body.phone) : null;
      const identifier = body.identifier ? String(body.identifier).trim() : "";
      if (identifier && !username && !email && !phone) {
        const c = classifyIdentifier(identifier);
        if (c.type === "email") email = c.value;
        else if (c.type === "phone") phone = c.value;
        else username = c.value;
      }
      if (username && !email && !phone) {
        const c = classifyIdentifier(username);
        if (c.type === "email") { email = c.value; username = ""; }
        else if (c.type === "phone") { phone = c.value; username = ""; }
      }
      if (!username && !email && !phone) return jsonResponse({ error: "missing_identifier" }, 400);
      // التسجيل باسم مستخدم فقط ممنوع: البريد الإلكتروني أو رقم الهاتف إلزامي واحد منهما على الأقل
      if (!email && !phone) return jsonResponse({ error: "email_or_phone_required" }, 400);
      if (!(await appEnabled(env)) && !matchesOwnerIdentifier(env, { username, email, phone })) return jsonResponse({ error: "app_disabled" }, 403);
      if (username && !USERNAME_RE.test(username)) return jsonResponse({ error: "invalid_username" }, 400);
      if (email && !EMAIL_RE.test(email)) return jsonResponse({ error: "invalid_email" }, 400);
      if (phone && !/^\+?[0-9]{7,15}$/.test(phone)) return jsonResponse({ error: "invalid_phone" }, 400);
      if (password.length < 6) return jsonResponse({ error: "password_too_short" }, 400);
      if (!username) {
        username = await uniqueUsername(env, email ? email.split("@")[0] : "user" + phone.slice(-6));
      }
      if (await env.DB.prepare("SELECT id FROM users WHERE username=? COLLATE NOCASE").bind(username).first()) {
        return jsonResponse({ error: "username_taken" }, 409);
      }
      if (email && await env.DB.prepare("SELECT id FROM users WHERE email=?").bind(email).first()) {
        return jsonResponse({ error: "email_taken" }, 409);
      }
      if (phone && await env.DB.prepare("SELECT id FROM users WHERE phone=?").bind(phone).first()) {
        return jsonResponse({ error: "phone_taken" }, 409);
      }
      const { salt, hash } = await hashPassword(password);
      let role = "user";
      if (matchesOwnerIdentifier(env, { username, email, phone })) role = "owner";
      else if (!ownerIdentifier(env)) {
        const existingOwner = await env.DB.prepare("SELECT id FROM users WHERE role='owner' LIMIT 1").first();
        if (!existingOwner) role = "owner";
      }
      const info = await env.DB.prepare(
        "INSERT INTO users(username, email, phone, pass_hash, salt, created_at, role, status, contact_verified) VALUES(?,?,?,?,?,?,?,?,?)"
      ).bind(username, email, phone, hash, salt, Date.now(), role, "active", (email || phone) ? 1 : 0).run();
      const userId = info.meta.last_row_id;
      return jsonResponse({
        token: await signToken(env, userId, username), username, email, phone,
        role, status: "active", contact_verified: !!(email || phone),
      }, 201);
    }

    if (route === "/api/login" && request.method === "POST") {
      let body = null;
      try { body = await request.json(); } catch (e) {}
      if (!body) return jsonResponse({ error: "invalid_json" }, 400);
      const identifier = String(body.identifier || body.username || "").trim();
      const password = String(body.password || "");
      const user = await findUserByIdentifier(env, identifier);
      if (!user || !(await verifyPassword(password, user.salt, user.pass_hash))) {
        return jsonResponse({ error: "invalid_credentials" }, 401);
      }
      if (user.status === "banned") return jsonResponse({ error: "banned" }, 403);
      await ensureOwnerRole(env, user);
      if (!(await appEnabled(env)) && !(await isOwnerUser(env, user))) return jsonResponse({ error: "app_disabled" }, 403);
      return jsonResponse({
        token: await signToken(env, user.id, user.username),
        username: user.username,
        email: user.email || null,
        phone: user.phone || null,
        role: user.role || "user", status: user.status || "active",
        contact_verified: !!(user.contact_verified || user.email || user.phone),
      });
    }

    const me = await authUser(request, env);
    if (!me) return jsonResponse({ error: "unauthorized" }, 401);
    if (me.status === "banned") return jsonResponse({ error: "banned" }, 403);
    await ensureOwnerRole(env, me);
    if (!(await appEnabled(env)) && !(await isOwnerUser(env, me))) return jsonResponse({ error: "app_disabled" }, 403);

    // تغيير كلمة المرور (يتطلب كلمة المرور الحالية)
    if (route === "/api/change-password" && request.method === "POST") {
      let body = null;
      try { body = await request.json(); } catch (e) {}
      if (!body) return jsonResponse({ error: "invalid_json" }, 400);
      const current = String(body.current_password || "");
      const next = String(body.new_password || "");
      if (!(await verifyPassword(current, me.salt, me.pass_hash))) {
        return jsonResponse({ error: "wrong_current_password" }, 401);
      }
      if (next.length < 6) return jsonResponse({ error: "password_too_short" }, 400);
      const { salt, hash } = await hashPassword(next);
      await env.DB.prepare("UPDATE users SET pass_hash=?, salt=? WHERE id=?").bind(hash, salt, me.id).run();
      return jsonResponse({ ok: true });
    }

    // ---------- لوحة المالك (Owner) ----------
    // إيقاف/تشغيل التطبيق عن كل المستخدمين (المالك يبقى داخلاً)
    if (route === "/api/admin/app" && request.method === "POST") {
      let body = null;
      try { body = await request.json(); } catch (e) {}
      if (!body) return jsonResponse({ error: "invalid_json" }, 400);
      if (!(await isOwnerUser(env, me))) return jsonResponse({ error: "forbidden_admin" }, 403);
      const enabled = !(body.enabled === false || body.enabled === 0 || body.enabled === "0");
      await setAppEnabled(env, enabled);
      return jsonResponse({ ok: true, enabled });
    }

    if (route === "/api/admin/users" && request.method === "GET") {
      if (!(await isOwnerUser(env, me))) return jsonResponse({ error: "forbidden_admin" }, 403);
      const rows = await env.DB.prepare(`
        SELECT u.*, (SELECT COUNT(*) FROM group_members gm WHERE gm.user_id=u.id) AS groups_count,
               (SELECT COUNT(*) FROM messages m WHERE m.sender_id=u.id) AS messages_count
        FROM users u ORDER BY (u.role='owner') DESC, u.created_at ASC
      `).all();
      return jsonResponse({
        users: (rows.results || []).map((u) => ({ ...publicUser(u), groups_count: u.groups_count, messages_count: u.messages_count })),
      });
    }

    const adminUserMatch = /^\/api\/admin\/users\/(\d+)\/(ban|unban)$/.exec(route);
    if (adminUserMatch && request.method === "POST") {
      if (!(await isOwnerUser(env, me))) return jsonResponse({ error: "forbidden_admin" }, 403);
      const targetId = parseInt(adminUserMatch[1], 10);
      const action = adminUserMatch[2];
      const target = await env.DB.prepare("SELECT * FROM users WHERE id=?").bind(targetId).first();
      if (!target) return jsonResponse({ error: "user_not_found" }, 404);
      if (target.id === me.id) return jsonResponse({ error: "cannot_ban_self" }, 400);
      if (target.role === "owner" || matchesOwnerIdentifier(env, target)) return jsonResponse({ error: "cannot_ban_owner" }, 400);
      const newStatus = action === "ban" ? "banned" : "active";
      await env.DB.prepare("UPDATE users SET status=? WHERE id=?").bind(newStatus, target.id).run();
      target.status = newStatus;
      return jsonResponse({ ok: true, user: publicUser(target) });
    }

    if (route === "/api/admin/groups" && request.method === "GET") {
      if (!(await isOwnerUser(env, me))) return jsonResponse({ error: "forbidden_admin" }, 403);
      const rows = await env.DB.prepare(`
        SELECT g.id, g.name, g.created_by, g.created_at, u.username AS creator_name,
               (SELECT COUNT(*) FROM group_members gm WHERE gm.group_id=g.id) AS member_count,
               (SELECT COUNT(*) FROM messages m WHERE m.group_id=g.id) AS message_count,
               (SELECT body FROM messages m WHERE m.group_id=g.id ORDER BY m.id DESC LIMIT 1) AS last_body,
               (SELECT created_at FROM messages m WHERE m.group_id=g.id ORDER BY m.id DESC LIMIT 1) AS last_at
        FROM groups g LEFT JOIN users u ON u.id=g.created_by
        ORDER BY last_at DESC, g.id DESC
      `).all();
      return jsonResponse({ groups: rows.results || [] });
    }

    const adminGroupMessagesMatch = /^\/api\/admin\/groups\/(\d+)\/messages$/.exec(route);
    if (adminGroupMessagesMatch && request.method === "GET") {
      if (!(await isOwnerUser(env, me))) return jsonResponse({ error: "forbidden_admin" }, 403);
      const groupId = parseInt(adminGroupMessagesMatch[1], 10);
      const group = await env.DB.prepare("SELECT * FROM groups WHERE id=?").bind(groupId).first();
      if (!group) return jsonResponse({ error: "group_not_found" }, 404);
      const after = parseInt(url.searchParams.get("after") || "0", 10) || 0;
      const limit = Math.min(200, Math.max(1, parseInt(url.searchParams.get("limit") || "100", 10) || 100));
      const rows = await env.DB.prepare(
        "SELECT * FROM messages WHERE group_id=? AND id>? ORDER BY id ASC LIMIT ?"
      ).bind(groupId, after, limit).all();
      const readMap = await groupReadMap(env, groupId);
      const members = await groupMembers(env, groupId);
      const memberIds = members.map((u) => u.id);
      const messages = [];
      for (const m of (rows.results || [])) messages.push(await groupMessageJson(env, m, group, me, readMap, memberIds));
      return jsonResponse({ messages });
    }

    // البحث: مطابقة كاملة لاسم المستخدم فقط (لا بحث جزئي ولا بالبريد/الهاتف)
    if (route === "/api/users" && request.method === "GET") {
      const q = (url.searchParams.get("q") || "").trim();
      if (!q) return jsonResponse({ users: [] });
      const rows = await env.DB.prepare(`
        SELECT username, email, phone, created_at FROM users
        WHERE username = ? COLLATE NOCASE AND id != ? AND COALESCE(status,'active') != 'banned'
        LIMIT 1
      `).bind(q, me.id).all();
      return jsonResponse({
        users: (rows.results || []).map((r) => ({
          username: r.username, email: r.email || null, phone: r.phone || null, created_at: r.created_at,
        })),
      });
    }

    if (route === "/api/conversations" && request.method === "GET") {
      const rows = await env.DB.prepare(`
        SELECT u.id AS peer_id, u.username AS peer_name,
               (SELECT body FROM messages m WHERE m.group_id IS NULL AND ((m.sender_id=u.id AND m.recipient_id=?) OR (m.sender_id=? AND m.recipient_id=u.id)) ORDER BY m.id DESC LIMIT 1) AS last_body,
               (SELECT created_at FROM messages m WHERE m.group_id IS NULL AND ((m.sender_id=u.id AND m.recipient_id=?) OR (m.sender_id=? AND m.recipient_id=u.id)) ORDER BY m.id DESC LIMIT 1) AS last_at,
               (SELECT COUNT(*) FROM messages m WHERE m.group_id IS NULL AND m.sender_id=u.id AND m.recipient_id=? AND m.read_at IS NULL) AS unread
        FROM users u
        WHERE EXISTS (SELECT 1 FROM messages m WHERE m.group_id IS NULL AND ((m.sender_id=u.id AND m.recipient_id=?) OR (m.sender_id=? AND m.recipient_id=u.id)))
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

    const groupMatch = /^\/api\/groups(?:\/(\d+))?(?:\/([a-z-]+))?$/.exec(route);
    const groupMsgDeleteMatch = /^\/api\/groups\/(\d+)\/messages\/(\d+)\/(delete)$/.exec(route);

    if (route === "/api/groups" && request.method === "POST") {
      let body = null;
      try { body = await request.json(); } catch (e) {}
      if (!body) return jsonResponse({ error: "invalid_json" }, 400);
      const name = String(body.name || "").trim();
      if (!name || name.length > 50) return jsonResponse({ error: "invalid_group_name" }, 400);
      const rawMembers = Array.isArray(body.members) ? body.members : [];
      const memberIds = [];
      const seen = new Set([me.id]);
      for (const raw of rawMembers) {
        const u = await findUserByIdentifier(env, String(raw || "").trim());
        if (!u) return jsonResponse({ error: "user_not_found" }, 404);
        if (!seen.has(u.id)) { seen.add(u.id); memberIds.push(u.id); }
      }
      const now = Date.now();
      const info = await env.DB.prepare(
        "INSERT INTO groups(name, created_by, created_at) VALUES(?,?,?)"
      ).bind(name, me.id, now).run();
      const gid = info.meta.last_row_id;
      const ins = env.DB.prepare("INSERT OR IGNORE INTO group_members(group_id, user_id, joined_at, role) VALUES(?,?,?,?)");
      await ins.bind(gid, me.id, now, "owner").run();
      for (const uid of memberIds) await ins.bind(gid, uid, now, "member").run();
      const members = await groupMembers(env, gid);
      return jsonResponse({ id: gid, name, members: members.map((u) => u.username) }, 201);
    }

    if (route === "/api/groups" && request.method === "GET") {
      const rows = await env.DB.prepare(`
        SELECT g.id, g.name, gm.role AS my_role,
               (SELECT body FROM messages m WHERE m.group_id=g.id ORDER BY m.id DESC LIMIT 1) AS last_body,
               (SELECT created_at FROM messages m WHERE m.group_id=g.id ORDER BY m.id DESC LIMIT 1) AS last_at,
               (SELECT COUNT(*) FROM group_members gm WHERE gm.group_id=g.id) AS member_count,
               (SELECT COUNT(*) FROM messages m WHERE m.group_id=g.id AND m.sender_id != ?
                 AND m.id > COALESCE((SELECT last_read_id FROM group_reads gr WHERE gr.group_id=g.id AND gr.user_id=?), 0)) AS unread
        FROM groups g JOIN group_members gm ON gm.group_id=g.id AND gm.user_id=?
        ORDER BY last_at DESC, g.id DESC
      `).bind(me.id, me.id, me.id).all();
      return jsonResponse({
        groups: (rows.results || []).map((g) => ({
          id: g.id, name: g.name, last_body: g.last_body, last_at: g.last_at,
          unread: g.unread, member_count: g.member_count, my_role: g.my_role || "member",
        })),
      });
    }

    // حذف رسالة مجموعة: المالك/الوكيل/المشرف يحذف الكل، العضو رسائله فقط
    if (groupMsgDeleteMatch && request.method === "POST") {
      const groupId = parseInt(groupMsgDeleteMatch[1], 10);
      const messageId = parseInt(groupMsgDeleteMatch[2], 10);
      const group = await getGroupOrNull(env, groupId, me.id);
      if (!group) return jsonResponse({ error: "not_group_member" }, 403);
      const msg = await env.DB.prepare("SELECT * FROM messages WHERE id=? AND group_id=?").bind(messageId, groupId).first();
      if (!msg) return jsonResponse({ error: "message_not_found" }, 404);
      const aRole = await memberRole(env, groupId, me.id);
      const privileged = aRole === "owner" || aRole === "deputy" || aRole === "moderator";
      if (!privileged && msg.sender_id !== me.id) return jsonResponse({ error: "forbidden_role" }, 403);
      await env.DB.prepare("DELETE FROM messages WHERE id=?").bind(messageId).run();
      await pushToGroup(env, groupId, { type: "group_message_deleted", groupId, messageId });
      return jsonResponse({ ok: true });
    }

    if (groupMatch && groupMatch[1]) {
      const groupId = parseInt(groupMatch[1], 10);
      const sub = groupMatch[2] || "";

      if (sub === "" && request.method === "GET") {
        const group = await getGroupOrNull(env, groupId, me.id);
        if (!group) return jsonResponse({ error: "group_not_found" }, 404);
        const members = await groupMembers(env, groupId);
        return jsonResponse({ id: group.id, name: group.name, members: members.map((u) => u.username) });
      }

      if (sub === "members" && request.method === "GET") {
        const group = await getGroupOrNull(env, groupId, me.id);
        if (!group) return jsonResponse({ error: "not_group_member" }, 403);
        const members = await groupMembers(env, groupId);
        return jsonResponse({ members: members.map(publicUser) });
      }

      if (sub === "members" && request.method === "POST") {
        let body = null;
        try { body = await request.json(); } catch (e) {}
        if (!body) return jsonResponse({ error: "invalid_json" }, 400);
        const group = await getGroupOrNull(env, groupId, me.id);
        if (!group) return jsonResponse({ error: "not_group_member" }, 403);
        const target = await findUserByIdentifier(env, String(body.username || body.identifier || "").trim());
        if (!target) return jsonResponse({ error: "user_not_found" }, 404);
        await env.DB.prepare("INSERT OR IGNORE INTO group_members(group_id, user_id, joined_at, role) VALUES(?,?,?,?)")
          .bind(groupId, target.id, Date.now(), "member").run();
        const members = await groupMembers(env, groupId);
        return jsonResponse({ members: members.map((u) => u.username) });
      }

      if (sub === "messages" && request.method === "GET") {
        const group = await getGroupOrNull(env, groupId, me.id);
        if (!group) return jsonResponse({ error: "not_group_member" }, 403);
        const after = parseInt(url.searchParams.get("after") || "0", 10) || 0;
        const limit = Math.min(200, Math.max(1, parseInt(url.searchParams.get("limit") || "100", 10) || 100));
        const rows = await env.DB.prepare(
          "SELECT * FROM messages WHERE group_id=? AND id>? ORDER BY id ASC LIMIT ?"
        ).bind(groupId, after, limit).all();
        const readMap = await groupReadMap(env, groupId);
        const members = await groupMembers(env, groupId);
        const memberIds = members.map((u) => u.id);
        const messages = [];
        for (const m of (rows.results || [])) messages.push(await groupMessageJson(env, m, group, me, readMap, memberIds));
        return jsonResponse({ messages });
      }

      if (sub === "messages" && request.method === "POST") {
        let body = null;
        try { body = await request.json(); } catch (e) {}
        if (!body) return jsonResponse({ error: "invalid_json" }, 400);
        const group = await getGroupOrNull(env, groupId, me.id);
        if (!group) return jsonResponse({ error: "not_group_member" }, 403);
        const text = String(body.body || "").trim();
        if (!text) return jsonResponse({ error: "invalid_message" }, 400);
        if (text.length > MAX_MESSAGE_CHARS) return jsonResponse({ error: "message_too_long" }, 400);
        const now = Date.now();
        const info = await env.DB.prepare(
          "INSERT INTO messages(sender_id, recipient_id, group_id, body, created_at) VALUES(?,NULL,?,?,?)"
        ).bind(me.id, groupId, text, now).run();
        const row = await env.DB.prepare("SELECT * FROM messages WHERE id=?").bind(info.meta.last_row_id).first();
        const members = await groupMembers(env, groupId);
        const message = await groupMessageJson(env, row, group, me, await groupReadMap(env, groupId), members.map((u) => u.id));
        await pushToUsers(env, members.filter((u) => u.id !== me.id).map((u) => u.id), { type: "message", message });
        return jsonResponse(message, 201);
      }

      if (sub === "role" && request.method === "POST") {
        let body = null;
        try { body = await request.json(); } catch (e) {}
        if (!body) return jsonResponse({ error: "invalid_json" }, 400);
        const group = await getGroupOrNull(env, groupId, me.id);
        if (!group) return jsonResponse({ error: "not_group_member" }, 403);
        const newRole = String(body.role || "").trim();
        if (!["deputy", "moderator", "member"].includes(newRole)) return jsonResponse({ error: "invalid_role" }, 400);
        const target = await findUserByIdentifier(env, String(body.username || "").trim());
        if (!target) return jsonResponse({ error: "user_not_found" }, 404);
        const tRole = await memberRole(env, groupId, target.id);
        if (!tRole) return jsonResponse({ error: "target_not_member" }, 404);
        const aRole = await memberRole(env, groupId, me.id);
        if (tRole === "owner") return jsonResponse({ error: "cannot_change_owner_role" }, 403);
        if (newRole === "deputy") {
          if (aRole !== "owner") return jsonResponse({ error: "forbidden_role" }, 403);
          await env.DB.prepare("UPDATE group_members SET role='moderator' WHERE group_id=? AND role='deputy'").bind(groupId).run();
        } else {
          if (aRole !== "owner" && aRole !== "deputy") return jsonResponse({ error: "forbidden_role" }, 403);
          if (tRole === "deputy" && aRole !== "owner") return jsonResponse({ error: "forbidden_role" }, 403);
        }
        await env.DB.prepare("UPDATE group_members SET role=? WHERE group_id=? AND user_id=?").bind(newRole, groupId, target.id).run();
        await pushToGroup(env, groupId, { type: "group_role_changed", groupId, username: target.username, role: newRole });
        return jsonResponse({ ok: true, username: target.username, role: newRole });
      }

      if (sub === "transfer-owner" && request.method === "POST") {
        let body = null;
        try { body = await request.json(); } catch (e) {}
        if (!body) return jsonResponse({ error: "invalid_json" }, 400);
        const group = await getGroupOrNull(env, groupId, me.id);
        if (!group) return jsonResponse({ error: "not_group_member" }, 403);
        if ((await memberRole(env, groupId, me.id)) !== "owner") return jsonResponse({ error: "not_group_owner" }, 403);
        const target = await findUserByIdentifier(env, String(body.username || "").trim());
        if (!target) return jsonResponse({ error: "user_not_found" }, 404);
        if (target.id === me.id) return jsonResponse({ error: "invalid_role" }, 400);
        if (!(await memberRole(env, groupId, target.id))) return jsonResponse({ error: "target_not_member" }, 404);
        await env.DB.prepare("UPDATE group_members SET role='moderator' WHERE group_id=? AND role='deputy'").bind(groupId).run();
        await env.DB.prepare("UPDATE group_members SET role='deputy' WHERE group_id=? AND user_id=?").bind(groupId, me.id).run();
        await env.DB.prepare("UPDATE group_members SET role='owner' WHERE group_id=? AND user_id=?").bind(groupId, target.id).run();
        await env.DB.prepare("UPDATE groups SET created_by=? WHERE id=?").bind(target.id, groupId).run();
        await pushToGroup(env, groupId, { type: "group_owner_transferred", groupId, from: me.username, to: target.username });
        return jsonResponse({ ok: true, owner: target.username });
      }

      if (sub === "remove-member" && request.method === "POST") {
        let body = null;
        try { body = await request.json(); } catch (e) {}
        if (!body) return jsonResponse({ error: "invalid_json" }, 400);
        const group = await getGroupOrNull(env, groupId, me.id);
        if (!group) return jsonResponse({ error: "not_group_member" }, 403);
        const target = await findUserByIdentifier(env, String(body.username || "").trim());
        if (!target) return jsonResponse({ error: "user_not_found" }, 404);
        const tRole = await memberRole(env, groupId, target.id);
        if (!tRole) return jsonResponse({ error: "target_not_member" }, 404);
        const aRole = await memberRole(env, groupId, me.id);
        if (tRole === "owner") return jsonResponse({ error: "cannot_remove_owner" }, 403);
        const allowed = aRole === "owner" || aRole === "deputy" || (aRole === "moderator" && tRole === "member");
        if (!allowed) return jsonResponse({ error: "forbidden_role" }, 403);
        await env.DB.prepare("DELETE FROM group_members WHERE group_id=? AND user_id=?").bind(groupId, target.id).run();
        await env.DB.prepare("DELETE FROM group_reads WHERE group_id=? AND user_id=?").bind(groupId, target.id).run();
        await pushToGroup(env, groupId, { type: "group_member_removed", groupId, username: target.username });
        return jsonResponse({ ok: true });
      }

      if (sub === "leave" && request.method === "POST") {
        const group = await getGroupOrNull(env, groupId, me.id);
        if (!group) return jsonResponse({ error: "not_group_member" }, 403);
        if ((await memberRole(env, groupId, me.id)) === "owner") return jsonResponse({ error: "owner_cannot_leave" }, 400);
        await env.DB.prepare("DELETE FROM group_members WHERE group_id=? AND user_id=?").bind(groupId, me.id).run();
        await env.DB.prepare("DELETE FROM group_reads WHERE group_id=? AND user_id=?").bind(groupId, me.id).run();
        await pushToGroup(env, groupId, { type: "group_member_removed", groupId, username: me.username, left: true }, me.id);
        return jsonResponse({ ok: true });
      }

      if (sub === "delete" && request.method === "POST") {
        const group = await getGroupOrNull(env, groupId, me.id);
        if (!group) return jsonResponse({ error: "not_group_member" }, 403);
        const aRole = await memberRole(env, groupId, me.id);
        if (aRole !== "owner" && aRole !== "deputy") return jsonResponse({ error: "forbidden_role" }, 403);
        await pushToGroup(env, groupId, { type: "group_deleted", groupId });
        await env.DB.prepare("DELETE FROM messages WHERE group_id=?").bind(groupId).run();
        await env.DB.prepare("DELETE FROM group_members WHERE group_id=?").bind(groupId).run();
        await env.DB.prepare("DELETE FROM group_reads WHERE group_id=?").bind(groupId).run();
        await env.DB.prepare("DELETE FROM groups WHERE id=?").bind(groupId).run();
        return jsonResponse({ ok: true });
      }

      if (sub === "read" && request.method === "POST") {
        const group = await getGroupOrNull(env, groupId, me.id);
        if (!group) return jsonResponse({ error: "not_group_member" }, 403);
        const maxRow = await env.DB.prepare(
          "SELECT COALESCE(MAX(id),0) AS mx FROM messages WHERE group_id=?").bind(groupId).first();
        await env.DB.prepare(`
          INSERT INTO group_reads(group_id, user_id, last_read_id) VALUES(?,?,?)
          ON CONFLICT(group_id, user_id) DO UPDATE SET last_read_id=MAX(last_read_id, excluded.last_read_id)
        `).bind(groupId, me.id, maxRow.mx).run();
        const members = await groupMembers(env, groupId);
        await pushToUsers(env, members.filter((u) => u.id !== me.id).map((u) => u.id),
          { type: "group_read", groupId, from: me.username });
        return jsonResponse({ ok: true });
      }
    }

    if (route === "/api/messages" && request.method === "GET") {
      const peerName = (url.searchParams.get("user") || "").trim();
      const after = parseInt(url.searchParams.get("after") || "0", 10) || 0;
      const limit = Math.min(200, Math.max(1, parseInt(url.searchParams.get("limit") || "100", 10) || 100));
      const peer = await findUserByIdentifier(env, peerName);
      if (!peer) return jsonResponse({ error: "user_not_found" }, 404);
      const rows = await env.DB.prepare(`
        SELECT id, sender_id, recipient_id, body, created_at, read_at FROM messages
        WHERE group_id IS NULL AND id > ? AND ((sender_id=? AND recipient_id=?) OR (sender_id=? AND recipient_id=?))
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
      const peer = await findUserByIdentifier(env, to);
      if (!peer) return jsonResponse({ error: "user_not_found" }, 404);
      if (peer.id === me.id) return jsonResponse({ error: "cannot_message_self" }, 400);
      const now = Date.now();
      const info = await env.DB.prepare(
        "INSERT INTO messages(sender_id, recipient_id, group_id, body, created_at) VALUES(?,?,NULL,?,?)"
      ).bind(me.id, peer.id, text, now).run();
      const message = {
        id: info.meta.last_row_id,
        from: me.username,
        to: peer.username,
        groupId: null,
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
      const peer = await findUserByIdentifier(env, from);
      if (!peer) return jsonResponse({ error: "user_not_found" }, 404);
      await env.DB.prepare(
        "UPDATE messages SET read_at=? WHERE group_id IS NULL AND sender_id=? AND recipient_id=? AND read_at IS NULL"
      ).bind(Date.now(), peer.id, me.id).run();
      await pushToUser(env, peer.id, { type: "read", from: me.username });
      return jsonResponse({ ok: true });
    }

    return jsonResponse({ error: "not_found" }, 404);
}

export default {
  async fetch(request, env) {
    try {
      return await handle(request, env);
    } catch (e) {
      return jsonResponse(
        { error: "server_error", message: String((e && e.message) || e) }, 500);
    }
  },
};
