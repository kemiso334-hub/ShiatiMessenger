'use strict';
/**
 * Shiati Messenger — خادم مراسلة (Node + SQLite مدمج + WebSocket)
 * حسابات باسم مستخدم/بريد/هاتف، محادثات فردية ومجموعات، دفع فوري WS.
 * التشغيل: npm install && npm start   (المنفذ من PORT أو 8787)
 */
const http = require('http');
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');
const { DatabaseSync } = require('node:sqlite');
const WebSocket = require('ws');

const PORT = parseInt(process.env.PORT || '8787', 10);
// معرّف المالك (بريد/هاتف/اسم مستخدم): الحساب المطابق يصبح مالكاً تلقائياً. إن لم يُضبط، أول حساب يُسجَّل يصبح المالك.
const OWNER_IDENTIFIER = String(process.env.MESSENGER_OWNER || '').trim().toLowerCase();
const DB_PATH = process.env.MESSENGER_DB || path.join(__dirname, 'data.db');
const TOKEN_TTL_MS = 30 * 24 * 60 * 60 * 1000;
const MAX_BODY = 64 * 1024;
const MAX_MESSAGE_CHARS = 2000;

// ---------- قاعدة البيانات + ترحيلات ----------
const db = new DatabaseSync(DB_PATH);
db.exec(`
CREATE TABLE IF NOT EXISTS users (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  username TEXT NOT NULL UNIQUE COLLATE NOCASE,
  email TEXT UNIQUE,
  phone TEXT UNIQUE,
  pass_hash TEXT NOT NULL,
  salt TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  role TEXT NOT NULL DEFAULT 'user',
  status TEXT NOT NULL DEFAULT 'active',
  contact_verified INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS messages (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  sender_id INTEGER NOT NULL REFERENCES users(id),
  recipient_id INTEGER REFERENCES users(id),
  group_id INTEGER,
  body TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  read_at INTEGER
);
CREATE INDEX IF NOT EXISTS idx_messages_pair ON messages(sender_id, recipient_id, id);
CREATE INDEX IF NOT EXISTS idx_messages_group ON messages(group_id, id);
CREATE TABLE IF NOT EXISTS settings (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS groups (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  name TEXT NOT NULL,
  created_by INTEGER NOT NULL REFERENCES users(id),
  created_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS group_members (
  group_id INTEGER NOT NULL REFERENCES groups(id),
  user_id INTEGER NOT NULL REFERENCES users(id),
  joined_at INTEGER NOT NULL,
  role TEXT NOT NULL DEFAULT 'member',
  PRIMARY KEY(group_id, user_id)
);
CREATE TABLE IF NOT EXISTS group_reads (
  group_id INTEGER NOT NULL,
  user_id INTEGER NOT NULL,
  last_read_id INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY(group_id, user_id)
);`);

// ترحيل قواعد قديمة: إضافة أعمدة ناقصة إن وُجدت جداول سابقة الإصدار
function ensureColumn(table, column, ddl) {
  const cols = db.prepare(`PRAGMA table_info(${table})`).all().map((r) => r.name);
  if (!cols.includes(column)) db.exec(`ALTER TABLE ${table} ADD COLUMN ${ddl}`);
}
ensureColumn('users', 'email', 'email TEXT UNIQUE');
ensureColumn('users', 'phone', 'phone TEXT UNIQUE');
ensureColumn('users', 'role', "role TEXT NOT NULL DEFAULT 'user'");
ensureColumn('users', 'status', "status TEXT NOT NULL DEFAULT 'active'");
ensureColumn('users', 'contact_verified', 'contact_verified INTEGER NOT NULL DEFAULT 0');
// التحقق = بريد/هاتف بصيغة صحيحة ومتفرد عند التسجيل: الحسابات ذات البريد/الهاتف موثقة
try { db.exec('UPDATE users SET contact_verified=1 WHERE (email IS NOT NULL OR phone IS NOT NULL) AND contact_verified=0'); } catch (e) {}
ensureColumn('messages', 'group_id', 'group_id INTEGER');
ensureColumn('group_members', 'role', "role TEXT NOT NULL DEFAULT 'member'");
// ترحيل الأدوار: منشئ كل مجموعة حالية يصبح مالكها
try { db.exec("UPDATE group_members SET role='owner' WHERE role='member' AND EXISTS (SELECT 1 FROM groups g WHERE g.id=group_members.group_id AND g.created_by=group_members.user_id)"); } catch (e) {}
try { db.exec('CREATE UNIQUE INDEX IF NOT EXISTS idx_users_email ON users(email)'); } catch (e) {}
try { db.exec('CREATE UNIQUE INDEX IF NOT EXISTS idx_users_phone ON users(phone)'); } catch (e) {}

function settingGet(key) {
  const row = db.prepare('SELECT value FROM settings WHERE key=?').get(key);
  return row ? row.value : null;
}
function settingSet(key, value) {
  db.prepare('INSERT INTO settings(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value').run(key, value);
}
let TOKEN_SECRET = process.env.MESSENGER_SECRET || settingGet('token_secret');
if (!TOKEN_SECRET) {
  TOKEN_SECRET = crypto.randomBytes(32).toString('hex');
  settingSet('token_secret', TOKEN_SECRET);
}

// ---------- كلمات المرور والرموز ----------
function hashPassword(password) {
  const salt = crypto.randomBytes(16).toString('hex');
  const hash = crypto.scryptSync(password, salt, 64).toString('hex');
  return { salt, hash };
}
function verifyPassword(password, salt, expectedHex) {
  const actual = crypto.scryptSync(password, salt, 64);
  const expected = Buffer.from(expectedHex, 'hex');
  return actual.length === expected.length && crypto.timingSafeEqual(actual, expected);
}
function b64url(buf) {
  return Buffer.from(buf).toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}
function signToken(userId, username) {
  const payload = b64url(JSON.stringify({ uid: userId, usr: username, exp: Date.now() + TOKEN_TTL_MS }));
  const sig = b64url(crypto.createHmac('sha256', TOKEN_SECRET).update(payload).digest());
  return payload + '.' + sig;
}
function verifyToken(token) {
  if (!token || typeof token !== 'string') return null;
  const dot = token.indexOf('.');
  if (dot <= 0) return null;
  const payload = token.slice(0, dot);
  const sig = token.slice(dot + 1);
  const expected = b64url(crypto.createHmac('sha256', TOKEN_SECRET).update(payload).digest());
  const a = Buffer.from(sig), b = Buffer.from(expected);
  if (a.length !== b.length || !crypto.timingSafeEqual(a, b)) return null;
  try {
    const data = JSON.parse(Buffer.from(payload.replace(/-/g, '+').replace(/_/g, '/'), 'base64').toString('utf8'));
    if (!data.exp || Date.now() > data.exp) return null;
    return data;
  } catch (e) {
    return null;
  }
}

// ---------- الهويات: اسم مستخدم / بريد / هاتف ----------
const USERNAME_RE = /^[a-zA-Z0-9_]{3,20}$/;
const EMAIL_RE = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;
function normalizePhone(raw) {
  return String(raw || '').replace(/[\s-]/g, '').trim();
}
function classifyIdentifier(raw) {
  const v = String(raw || '').trim();
  if (v.includes('@')) return { type: 'email', value: v.toLowerCase() };
  const phoneish = normalizePhone(v);
  if (/^\+?[0-9]{7,15}$/.test(phoneish) && !/[a-zA-Z_]/.test(v)) return { type: 'phone', value: phoneish };
  return { type: 'username', value: v };
}
function findUserByIdentifier(raw) {
  const c = classifyIdentifier(raw);
  let user = null;
  if (c.type === 'email') {
    user = db.prepare('SELECT * FROM users WHERE email=?').get(c.value);
  } else if (c.type === 'phone') {
    user = db.prepare('SELECT * FROM users WHERE phone=?').get(c.value);
  }
  if (!user) user = db.prepare('SELECT * FROM users WHERE username=? COLLATE NOCASE').get(String(raw).trim());
  if (!user && c.type === 'username') user = db.prepare('SELECT * FROM users WHERE email=?').get(c.value.toLowerCase());
  return user || null;
}
function sanitizeHandle(base) {
  let h = String(base || 'user').toLowerCase().replace(/[^a-z0-9_]/g, '_').replace(/^_+|_+$/g, '');
  if (h.length < 3) h = (h + '___').slice(0, 3);
  return h.slice(0, 20);
}
function uniqueUsername(base) {
  let candidate = sanitizeHandle(base);
  for (let attempt = 0; attempt < 20; attempt++) {
    const taken = db.prepare('SELECT id FROM users WHERE username=? COLLATE NOCASE').get(candidate);
    if (!taken) return candidate;
    const suffix = String(Math.floor(1000 + Math.random() * 9000));
    candidate = (sanitizeHandle(base).slice(0, 16) + suffix).slice(0, 20);
  }
  return candidate;
}

// ---------- اتصالات WebSocket حسب المستخدم ----------
const wsByUser = new Map();
function pushToUser(userId, obj) {
  const set = wsByUser.get(userId);
  if (!set) return;
  const text = JSON.stringify(obj);
  for (const ws of set) {
    if (ws.readyState === WebSocket.OPEN) {
      try { ws.send(text); } catch (e) {}
    }
  }
}
function pushToUsers(userIds, obj) {
  for (const id of userIds) pushToUser(id, obj);
}

// ---------- مساعدات HTTP ----------
function sendJson(res, status, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8', 'Access-Control-Allow-Origin': '*' });
  res.end(body);
}
function readJson(req, callback) {
  let size = 0;
  const chunks = [];
  req.on('data', (chunk) => {
    size += chunk.length;
    if (size > MAX_BODY) { req.destroy(); return; }
    chunks.push(chunk);
  });
  req.on('end', () => {
    const text = Buffer.concat(chunks).toString('utf8');
    let parsed = null;
    try {
      parsed = text ? JSON.parse(text) : {};
    } catch (e) {
      parsed = null;
    }
    callback(parsed);
  });
}
function authUser(req) {
  const header = req.headers['authorization'] || '';
  const match = /^Bearer\s+(.+)$/i.exec(header);
  if (!match) return null;
  const data = verifyToken(match[1]);
  if (!data) return null;
  const user = db.prepare('SELECT * FROM users WHERE id=?').get(data.uid);
  return user || null;
}
function publicUser(user) {
  return {
    id: user.id, username: user.username, email: user.email || null, phone: user.phone || null,
    role: user.role || 'user', status: user.status || 'active',
    contact_verified: !!(user.contact_verified || user.email || user.phone),
    created_at: user.created_at || null,
  };
}
function matchesOwnerIdentifier(u) {
  if (!OWNER_IDENTIFIER || !u) return false;
  if (u.email && u.email.toLowerCase() === OWNER_IDENTIFIER) return true;
  if (u.phone && normalizePhone(u.phone) === normalizePhone(OWNER_IDENTIFIER)) return true;
  if (u.username && u.username.toLowerCase() === OWNER_IDENTIFIER) return true;
  return false;
}
function isOwnerUser(u) {
  return !!u && (u.role === 'owner' || matchesOwnerIdentifier(u));
}
function ensureOwnerRole(u) {
  if (u && u.role !== 'owner' && matchesOwnerIdentifier(u)) {
    db.prepare("UPDATE users SET role='owner' WHERE id=?").run(u.id);
    u.role = 'owner';
  }
  return u;
}
function requireOwner(res, me) {
  ensureOwnerRole(me);
  if (!isOwnerUser(me)) { sendJson(res, 403, { error: 'forbidden_admin' }); return false; }
  return true;
}
// مفتاح إيقاف التطبيق عن الجميع (من لوحة المالك) — المالك مستثنى دائماً
function appEnabled() {
  const v = settingGet('app_enabled');
  return v === null ? true : v === '1';
}

// ---------- مجموعات: مساعدات ----------
function getGroupOr404(res, groupId, me) {
  const group = db.prepare('SELECT * FROM groups WHERE id=?').get(groupId);
  if (!group) { sendJson(res, 404, { error: 'group_not_found' }); return null; }
  const member = db.prepare('SELECT user_id FROM group_members WHERE group_id=? AND user_id=?').get(groupId, me.id);
  if (!member) { sendJson(res, 403, { error: 'not_group_member' }); return null; }
  return group;
}
function groupMembers(groupId) {
  return db.prepare(`
    SELECT u.id, u.username, u.email, u.phone, gm.role AS role FROM group_members gm
    JOIN users u ON u.id = gm.user_id WHERE gm.group_id=? ORDER BY gm.joined_at ASC
  `).all(groupId);
}
function memberRole(groupId, userId) {
  const row = db.prepare('SELECT role FROM group_members WHERE group_id=? AND user_id=?').get(groupId, userId);
  return row ? (row.role || 'member') : null;
}
function pushToGroup(groupId, obj, excludeId) {
  const ids = groupMembers(groupId).filter((u) => u.id !== excludeId).map((u) => u.id);
  pushToUsers(ids, obj);
}
function groupReadMap(groupId) {
  const rows = db.prepare('SELECT user_id, last_read_id FROM group_reads WHERE group_id=?').all(groupId);
  const map = new Map(rows.map((r) => [r.user_id, r.last_read_id]));
  return map;
}
function isGroupMessageRead(m, readMap, memberIds) {
  // مقروءة عند المرسل إذا قرأها كل الأعضاء الآخرون
  for (const uid of memberIds) {
    if (uid === m.sender_id) continue;
    if ((readMap.get(uid) || 0) < m.id) return false;
  }
  return true;
}
function groupMessageJson(m, group, me, readMap, memberIds) {
  const sender = db.prepare('SELECT username FROM users WHERE id=?').get(m.sender_id);
  let read;
  if (m.sender_id === me.id) read = isGroupMessageRead(m, readMap, memberIds);
  else read = (readMap.get(me.id) || 0) >= m.id;
  return {
    id: m.id,
    from: sender ? sender.username : '',
    to: null,
    groupId: group.id,
    groupName: group.name,
    body: m.body,
    created_at: m.created_at,
    read,
  };
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url, 'http://localhost');
  const route = url.pathname;

  if (req.method === 'OPTIONS') {
    res.writeHead(204, {
      'Access-Control-Allow-Origin': '*',
      'Access-Control-Allow-Methods': 'GET,POST,OPTIONS',
      'Access-Control-Allow-Headers': 'Content-Type,Authorization',
    });
    res.end();
    return;
  }

  if (route === '/health' && req.method === 'GET') {
    sendJson(res, 200, { ok: true });
    return;
  }

  // حالة التطبيق العامة (بلا دخول): هل التطبيق موقوف من المالك؟
  if (route === '/api/app-status' && req.method === 'GET') {
    sendJson(res, 200, { enabled: appEnabled() });
    return;
  }

  // تسجيل حساب جديد: اسم مستخدم و/أو بريد و/أو هاتف + كلمة مرور
  if (route === '/api/register' && req.method === 'POST') {
    readJson(req, (body) => {
      if (!body) return sendJson(res, 400, { error: 'invalid_json' });
      const password = String(body.password || '');
      let username = body.username ? String(body.username).trim() : '';
      let email = body.email ? String(body.email).trim().toLowerCase() : null;
      let phone = body.phone ? normalizePhone(body.phone) : null;
      const identifier = body.identifier ? String(body.identifier).trim() : '';
      if (identifier && !username && !email && !phone) {
        const c = classifyIdentifier(identifier);
        if (c.type === 'email') email = c.value;
        else if (c.type === 'phone') phone = c.value;
        else username = c.value;
      }
      // توافق خلفي: حقل username قد يحمل بريداً أو هاتفاً
      if (username && !email && !phone) {
        const c = classifyIdentifier(username);
        if (c.type === 'email') { email = c.value; username = ''; }
        else if (c.type === 'phone') { phone = c.value; username = ''; }
      }
      if (!username && !email && !phone) return sendJson(res, 400, { error: 'missing_identifier' });
      // التسجيل باسم مستخدم فقط ممنوع: البريد الإلكتروني أو رقم الهاتف إلزامي واحد منهما على الأقل
      if (!email && !phone) return sendJson(res, 400, { error: 'email_or_phone_required' });
      if (!appEnabled() && !matchesOwnerIdentifier({ username, email, phone })) return sendJson(res, 403, { error: 'app_disabled' });
      if (username && !USERNAME_RE.test(username)) return sendJson(res, 400, { error: 'invalid_username' });
      if (email && !EMAIL_RE.test(email)) return sendJson(res, 400, { error: 'invalid_email' });
      if (phone && !/^\+?[0-9]{7,15}$/.test(phone)) return sendJson(res, 400, { error: 'invalid_phone' });
      if (password.length < 6) return sendJson(res, 400, { error: 'password_too_short' });
      if (!username) {
        username = uniqueUsername(email ? email.split('@')[0] : 'user' + phone.slice(-6));
      }
      if (db.prepare('SELECT id FROM users WHERE username=? COLLATE NOCASE').get(username)) {
        return sendJson(res, 409, { error: 'username_taken' });
      }
      if (email && db.prepare('SELECT id FROM users WHERE email=?').get(email)) {
        return sendJson(res, 409, { error: 'email_taken' });
      }
      if (phone && db.prepare('SELECT id FROM users WHERE phone=?').get(phone)) {
        return sendJson(res, 409, { error: 'phone_taken' });
      }
      const { salt, hash } = hashPassword(password);
      let role = 'user';
      if (matchesOwnerIdentifier({ username, email, phone })) role = 'owner';
      else if (!OWNER_IDENTIFIER && !db.prepare("SELECT id FROM users WHERE role='owner' LIMIT 1").get()) role = 'owner';
      const info = db.prepare('INSERT INTO users(username, email, phone, pass_hash, salt, created_at, role, status, contact_verified) VALUES(?,?,?,?,?,?,?,?,?)')
        .run(username, email, phone, hash, salt, Date.now(), role, 'active', (email || phone) ? 1 : 0);
      const userId = Number(info.lastInsertRowid);
      sendJson(res, 201, {
        token: signToken(userId, username), username, email, phone,
        role, status: 'active', contact_verified: !!(email || phone),
      });
    });
    return;
  }

  // تسجيل الدخول: identifier قد يكون اسم مستخدم أو بريداً أو هاتفاً (أو حقل username قديماً)
  if (route === '/api/login' && req.method === 'POST') {
    readJson(req, (body) => {
      if (!body) return sendJson(res, 400, { error: 'invalid_json' });
      const identifier = String(body.identifier || body.username || '').trim();
      const password = String(body.password || '');
      const user = findUserByIdentifier(identifier);
      if (!user || !verifyPassword(password, user.salt, user.pass_hash)) {
        return sendJson(res, 401, { error: 'invalid_credentials' });
      }
      if (user.status === 'banned') return sendJson(res, 403, { error: 'banned' });
      ensureOwnerRole(user);
      if (!appEnabled() && !isOwnerUser(user)) return sendJson(res, 403, { error: 'app_disabled' });
      sendJson(res, 200, {
        token: signToken(user.id, user.username),
        username: user.username,
        email: user.email || null,
        phone: user.phone || null,
        role: user.role || 'user', status: user.status || 'active',
        contact_verified: !!(user.contact_verified || user.email || user.phone),
      });
    });
    return;
  }

  const me = authUser(req);
  if (!me) return sendJson(res, 401, { error: 'unauthorized' });
  if (me.status === 'banned') return sendJson(res, 403, { error: 'banned' });
  ensureOwnerRole(me);
  if (!appEnabled() && !isOwnerUser(me)) return sendJson(res, 403, { error: 'app_disabled' });

  // تغيير كلمة المرور (يتطلب كلمة المرور الحالية)
  if (route === '/api/change-password' && req.method === 'POST') {
    readJson(req, (body) => {
      if (!body) return sendJson(res, 400, { error: 'invalid_json' });
      const current = String(body.current_password || '');
      const next = String(body.new_password || '');
      if (!verifyPassword(current, me.salt, me.pass_hash)) {
        return sendJson(res, 401, { error: 'wrong_current_password' });
      }
      if (next.length < 6) return sendJson(res, 400, { error: 'password_too_short' });
      const { salt, hash } = hashPassword(next);
      db.prepare('UPDATE users SET pass_hash=?, salt=? WHERE id=?').run(hash, salt, me.id);
      sendJson(res, 200, { ok: true });
    });
    return;
  }

  // ---------- لوحة المالك (Owner) ----------
  if (route === '/api/admin/users' && req.method === 'GET') {
    if (!requireOwner(res, me)) return;
    const rows = db.prepare(`
      SELECT u.*, (SELECT COUNT(*) FROM group_members gm WHERE gm.user_id=u.id) AS groups_count,
             (SELECT COUNT(*) FROM messages m WHERE m.sender_id=u.id) AS messages_count
      FROM users u ORDER BY (u.role='owner') DESC, u.created_at ASC
    `).all();
    return sendJson(res, 200, {
      users: rows.map((u) => ({ ...publicUser(u), groups_count: u.groups_count, messages_count: u.messages_count })),
    });
  }

  // إيقاف/تشغيل التطبيق عن كل المستخدمين (المالك يبقى داخلاً)
  if (route === '/api/admin/app' && req.method === 'POST') {
    readJson(req, (body) => {
      if (!body) return sendJson(res, 400, { error: 'invalid_json' });
      if (!requireOwner(res, me)) return;
      const enabled = !(body.enabled === false || body.enabled === 0 || body.enabled === '0');
      settingSet('app_enabled', enabled ? '1' : '0');
      if (!enabled) {
        for (const [uid, set] of Array.from(wsByUser.entries())) {
          const u = db.prepare('SELECT * FROM users WHERE id=?').get(uid);
          if (u && !isOwnerUser(u)) {
            for (const ws of set) { try { ws.close(4403, 'app_disabled'); } catch (e) {} }
            wsByUser.delete(uid);
          }
        }
      }
      sendJson(res, 200, { ok: true, enabled });
    });
    return;
  }

  const adminUserMatch = /^\/api\/admin\/users\/(\d+)\/(ban|unban)$/.exec(route);
  if (adminUserMatch && req.method === 'POST') {
    if (!requireOwner(res, me)) return;
    const targetId = parseInt(adminUserMatch[1], 10);
    const action = adminUserMatch[2];
    const target = db.prepare('SELECT * FROM users WHERE id=?').get(targetId);
    if (!target) return sendJson(res, 404, { error: 'user_not_found' });
    if (target.id === me.id) return sendJson(res, 400, { error: 'cannot_ban_self' });
    if (target.role === 'owner' || matchesOwnerIdentifier(target)) return sendJson(res, 400, { error: 'cannot_ban_owner' });
    const newStatus = action === 'ban' ? 'banned' : 'active';
    db.prepare('UPDATE users SET status=? WHERE id=?').run(newStatus, target.id);
    target.status = newStatus;
    if (newStatus === 'banned') {
      const set = wsByUser.get(target.id);
      if (set) { for (const ws of set) { try { ws.close(4403, 'banned'); } catch (e) {} } wsByUser.delete(target.id); }
    }
    return sendJson(res, 200, { ok: true, user: publicUser(target) });
  }

  if (route === '/api/admin/groups' && req.method === 'GET') {
    if (!requireOwner(res, me)) return;
    const rows = db.prepare(`
      SELECT g.id, g.name, g.created_by, g.created_at, u.username AS creator_name,
             (SELECT COUNT(*) FROM group_members gm WHERE gm.group_id=g.id) AS member_count,
             (SELECT COUNT(*) FROM messages m WHERE m.group_id=g.id) AS message_count,
             (SELECT body FROM messages m WHERE m.group_id=g.id ORDER BY m.id DESC LIMIT 1) AS last_body,
             (SELECT created_at FROM messages m WHERE m.group_id=g.id ORDER BY m.id DESC LIMIT 1) AS last_at
      FROM groups g LEFT JOIN users u ON u.id=g.created_by
      ORDER BY last_at DESC, g.id DESC
    `).all();
    return sendJson(res, 200, { groups: rows });
  }

  const adminGroupMessagesMatch = /^\/api\/admin\/groups\/(\d+)\/messages$/.exec(route);
  if (adminGroupMessagesMatch && req.method === 'GET') {
    if (!requireOwner(res, me)) return;
    const groupId = parseInt(adminGroupMessagesMatch[1], 10);
    const group = db.prepare('SELECT * FROM groups WHERE id=?').get(groupId);
    if (!group) return sendJson(res, 404, { error: 'group_not_found' });
    const after = parseInt(url.searchParams.get('after') || '0', 10) || 0;
    const limit = Math.min(200, Math.max(1, parseInt(url.searchParams.get('limit') || '100', 10) || 100));
    const msgs = db.prepare('SELECT * FROM messages WHERE group_id=? AND id>? ORDER BY id ASC LIMIT ?').all(groupId, after, limit);
    const readMap = groupReadMap(groupId);
    const memberIds = groupMembers(groupId).map((u) => u.id);
    return sendJson(res, 200, { messages: msgs.map((m) => groupMessageJson(m, group, me, readMap, memberIds)) });
  }

  // البحث عن مستخدم بالاسم أو البريد أو الهاتف
  // البحث: مطابقة كاملة لاسم المستخدم فقط (لا بحث جزئي ولا بالبريد/الهاتف)
  if (route === '/api/users' && req.method === 'GET') {
    const q = (url.searchParams.get('q') || '').trim();
    if (!q) return sendJson(res, 200, { users: [] });
    const rows = db.prepare(`
      SELECT username, email, phone, created_at FROM users
      WHERE username = ? COLLATE NOCASE AND id != ? AND COALESCE(status,'active') != 'banned'
      LIMIT 1
    `).all(q, me.id);
    return sendJson(res, 200, {
      users: rows.map((r) => ({ username: r.username, email: r.email || null, phone: r.phone || null, created_at: r.created_at })),
    });
  }

  // قائمة محادثات فردية
  if (route === '/api/conversations' && req.method === 'GET') {
    const peers = db.prepare(`
      SELECT u.id AS peer_id, u.username AS peer_name,
             (SELECT body FROM messages m WHERE m.group_id IS NULL AND ((m.sender_id=u.id AND m.recipient_id=?) OR (m.sender_id=? AND m.recipient_id=u.id)) ORDER BY m.id DESC LIMIT 1) AS last_body,
             (SELECT created_at FROM messages m WHERE m.group_id IS NULL AND ((m.sender_id=u.id AND m.recipient_id=?) OR (m.sender_id=? AND m.recipient_id=u.id)) ORDER BY m.id DESC LIMIT 1) AS last_at,
             (SELECT COUNT(*) FROM messages m WHERE m.group_id IS NULL AND m.sender_id=u.id AND m.recipient_id=? AND m.read_at IS NULL) AS unread
      FROM users u
      WHERE EXISTS (SELECT 1 FROM messages m WHERE m.group_id IS NULL AND ((m.sender_id=u.id AND m.recipient_id=?) OR (m.sender_id=? AND m.recipient_id=u.id)))
      ORDER BY last_at DESC
    `).all(me.id, me.id, me.id, me.id, me.id, me.id, me.id);
    return sendJson(res, 200, {
      conversations: peers.map((p) => ({
        username: p.peer_name,
        last_body: p.last_body,
        last_at: p.last_at,
        unread: p.unread,
      })),
    });
  }

  // ---------- المجموعات ----------
  const groupMatch = /^\/api\/groups(?:\/(\d+))?(?:\/([a-z-]+))?$/.exec(route);
  const groupMsgDeleteMatch = /^\/api\/groups\/(\d+)\/messages\/(\d+)\/(delete)$/.exec(route);

  if (route === '/api/groups' && req.method === 'POST') {
    readJson(req, (body) => {
      if (!body) return sendJson(res, 400, { error: 'invalid_json' });
      const name = String(body.name || '').trim();
      if (!name || name.length > 50) return sendJson(res, 400, { error: 'invalid_group_name' });
      const rawMembers = Array.isArray(body.members) ? body.members : [];
      const memberIds = [];
      const seen = new Set([me.id]);
      for (const raw of rawMembers) {
        const u = findUserByIdentifier(String(raw || '').trim());
        if (!u) return sendJson(res, 404, { error: 'user_not_found' });
        if (!seen.has(u.id)) { seen.add(u.id); memberIds.push(u.id); }
      }
      const now = Date.now();
      let gid;
      db.exec('BEGIN IMMEDIATE');
      try {
        const info = db.prepare('INSERT INTO groups(name, created_by, created_at) VALUES(?,?,?)').run(name, me.id, now);
        gid = Number(info.lastInsertRowid);
        const ins = db.prepare('INSERT OR IGNORE INTO group_members(group_id, user_id, joined_at, role) VALUES(?,?,?,?)');
        ins.run(gid, me.id, now, 'owner');
        for (const uid of memberIds) ins.run(gid, uid, now, 'member');
        db.exec('COMMIT');
      } catch (e) {
        try { db.exec('ROLLBACK'); } catch (ignored) {}
        throw e;
      }
      sendJson(res, 201, { id: gid, name, members: groupMembers(gid).map((u) => u.username) });
    });
    return;
  }

  if (route === '/api/groups' && req.method === 'GET') {
    const rows = db.prepare(`
      SELECT g.id, g.name, gm.role AS my_role,
             (SELECT body FROM messages m WHERE m.group_id=g.id ORDER BY m.id DESC LIMIT 1) AS last_body,
             (SELECT created_at FROM messages m WHERE m.group_id=g.id ORDER BY m.id DESC LIMIT 1) AS last_at,
             (SELECT COUNT(*) FROM group_members gm WHERE gm.group_id=g.id) AS member_count,
             (SELECT COUNT(*) FROM messages m WHERE m.group_id=g.id AND m.sender_id != ?
               AND m.id > COALESCE((SELECT last_read_id FROM group_reads gr WHERE gr.group_id=g.id AND gr.user_id=?), 0)) AS unread
      FROM groups g JOIN group_members gm ON gm.group_id=g.id AND gm.user_id=?
      ORDER BY last_at DESC, g.id DESC
    `).all(me.id, me.id, me.id);
    return sendJson(res, 200, {
      groups: rows.map((g) => ({
        id: g.id, name: g.name, last_body: g.last_body, last_at: g.last_at,
        unread: g.unread, member_count: g.member_count, my_role: g.my_role || 'member',
      })),
    });
  }

  // حذف رسالة مجموعة: المالك/الوكيل/المشرف يحذف الكل، العضو رسائله فقط
  if (groupMsgDeleteMatch && req.method === 'POST') {
    const groupId = parseInt(groupMsgDeleteMatch[1], 10);
    const messageId = parseInt(groupMsgDeleteMatch[2], 10);
    readJson(req, () => {
      const group = getGroupOr404(res, groupId, me);
      if (!group) return;
      const msg = db.prepare('SELECT * FROM messages WHERE id=? AND group_id=?').get(messageId, groupId);
      if (!msg) return sendJson(res, 404, { error: 'message_not_found' });
      const aRole = memberRole(groupId, me.id);
      const privileged = aRole === 'owner' || aRole === 'deputy' || aRole === 'moderator';
      if (!privileged && msg.sender_id !== me.id) return sendJson(res, 403, { error: 'forbidden_role' });
      db.prepare('DELETE FROM messages WHERE id=?').run(messageId);
      pushToGroup(groupId, { type: 'group_message_deleted', groupId, messageId });
      sendJson(res, 200, { ok: true });
    });
    return;
  }

  if (groupMatch && groupMatch[1]) {
    const groupId = parseInt(groupMatch[1], 10);
    const sub = groupMatch[2] || '';

    if (sub === '' && req.method === 'GET') {
      const group = getGroupOr404(res, groupId, me);
      if (!group) return;
      return sendJson(res, 200, {
        id: group.id, name: group.name,
        members: groupMembers(groupId).map((u) => u.username),
      });
    }

    if (sub === 'members' && req.method === 'GET') {
      const group = getGroupOr404(res, groupId, me);
      if (!group) return;
      return sendJson(res, 200, { members: groupMembers(groupId).map(publicUser) });
    }

    if (sub === 'members' && req.method === 'POST') {
      readJson(req, (body) => {
        if (!body) return sendJson(res, 400, { error: 'invalid_json' });
        const group = getGroupOr404(res, groupId, me);
        if (!group) return;
        const target = findUserByIdentifier(String(body.username || body.identifier || '').trim());
        if (!target) return sendJson(res, 404, { error: 'user_not_found' });
        db.prepare('INSERT OR IGNORE INTO group_members(group_id, user_id, joined_at) VALUES(?,?,?)')
          .run(groupId, target.id, Date.now());
        sendJson(res, 200, { members: groupMembers(groupId).map((u) => u.username) });
      });
      return;
    }

    if (sub === 'messages' && req.method === 'GET') {
      const group = getGroupOr404(res, groupId, me);
      if (!group) return;
      const after = parseInt(url.searchParams.get('after') || '0', 10) || 0;
      const limit = Math.min(200, Math.max(1, parseInt(url.searchParams.get('limit') || '100', 10) || 100));
      const rows = db.prepare('SELECT * FROM messages WHERE group_id=? AND id>? ORDER BY id ASC LIMIT ?')
        .all(groupId, after, limit);
      const readMap = groupReadMap(groupId);
      const memberIds = groupMembers(groupId).map((u) => u.id);
      return sendJson(res, 200, {
        messages: rows.map((m) => groupMessageJson(m, group, me, readMap, memberIds)),
      });
    }

    if (sub === 'messages' && req.method === 'POST') {
      readJson(req, (body) => {
        if (!body) return sendJson(res, 400, { error: 'invalid_json' });
        const group = getGroupOr404(res, groupId, me);
        if (!group) return;
        const text = String(body.body || '').trim();
        if (!text) return sendJson(res, 400, { error: 'invalid_message' });
        if (text.length > MAX_MESSAGE_CHARS) return sendJson(res, 400, { error: 'message_too_long' });
        const now = Date.now();
        const info = db.prepare('INSERT INTO messages(sender_id, recipient_id, group_id, body, created_at) VALUES(?,NULL,?,?,?)')
          .run(me.id, groupId, text, now);
        const row = db.prepare('SELECT * FROM messages WHERE id=?').get(Number(info.lastInsertRowid));
        const members = groupMembers(groupId);
        const message = groupMessageJson(row, group, me, groupReadMap(groupId), members.map((u) => u.id));
        pushToUsers(members.filter((u) => u.id !== me.id).map((u) => u.id), { type: 'message', message });
        sendJson(res, 201, message);
      });
      return;
    }

    if (sub === 'role' && req.method === 'POST') {
      readJson(req, (body) => {
        if (!body) return sendJson(res, 400, { error: 'invalid_json' });
        const group = getGroupOr404(res, groupId, me);
        if (!group) return;
        const newRole = String(body.role || '').trim();
        if (!['deputy', 'moderator', 'member'].includes(newRole)) return sendJson(res, 400, { error: 'invalid_role' });
        const target = findUserByIdentifier(String(body.username || '').trim());
        if (!target) return sendJson(res, 404, { error: 'user_not_found' });
        const tRole = memberRole(groupId, target.id);
        if (!tRole) return sendJson(res, 404, { error: 'target_not_member' });
        const aRole = memberRole(groupId, me.id);
        if (tRole === 'owner') return sendJson(res, 403, { error: 'cannot_change_owner_role' });
        if (newRole === 'deputy') {
          if (aRole !== 'owner') return sendJson(res, 403, { error: 'forbidden_role' });
          // وكيل واحد فقط: السابق يصبح مشرفاً
          db.prepare("UPDATE group_members SET role='moderator' WHERE group_id=? AND role='deputy'").run(groupId);
        } else {
          if (aRole !== 'owner' && aRole !== 'deputy') return sendJson(res, 403, { error: 'forbidden_role' });
          if (tRole === 'deputy' && aRole !== 'owner') return sendJson(res, 403, { error: 'forbidden_role' });
        }
        db.prepare('UPDATE group_members SET role=? WHERE group_id=? AND user_id=?').run(newRole, groupId, target.id);
        pushToGroup(groupId, { type: 'group_role_changed', groupId, username: target.username, role: newRole });
        sendJson(res, 200, { ok: true, username: target.username, role: newRole });
      });
      return;
    }

    if (sub === 'transfer-owner' && req.method === 'POST') {
      readJson(req, (body) => {
        if (!body) return sendJson(res, 400, { error: 'invalid_json' });
        const group = getGroupOr404(res, groupId, me);
        if (!group) return;
        if (memberRole(groupId, me.id) !== 'owner') return sendJson(res, 403, { error: 'not_group_owner' });
        const target = findUserByIdentifier(String(body.username || '').trim());
        if (!target) return sendJson(res, 404, { error: 'user_not_found' });
        if (target.id === me.id) return sendJson(res, 400, { error: 'invalid_role' });
        if (!memberRole(groupId, target.id)) return sendJson(res, 404, { error: 'target_not_member' });
        db.prepare("UPDATE group_members SET role='moderator' WHERE group_id=? AND role='deputy'").run(groupId);
        db.prepare("UPDATE group_members SET role='deputy' WHERE group_id=? AND user_id=?").run(groupId, me.id);
        db.prepare("UPDATE group_members SET role='owner' WHERE group_id=? AND user_id=?").run(groupId, target.id);
        db.prepare('UPDATE groups SET created_by=? WHERE id=?').run(target.id, groupId);
        pushToGroup(groupId, { type: 'group_owner_transferred', groupId, from: me.username, to: target.username });
        sendJson(res, 200, { ok: true, owner: target.username });
      });
      return;
    }

    if (sub === 'remove-member' && req.method === 'POST') {
      readJson(req, (body) => {
        if (!body) return sendJson(res, 400, { error: 'invalid_json' });
        const group = getGroupOr404(res, groupId, me);
        if (!group) return;
        const target = findUserByIdentifier(String(body.username || '').trim());
        if (!target) return sendJson(res, 404, { error: 'user_not_found' });
        const tRole = memberRole(groupId, target.id);
        if (!tRole) return sendJson(res, 404, { error: 'target_not_member' });
        const aRole = memberRole(groupId, me.id);
        if (tRole === 'owner') return sendJson(res, 403, { error: 'cannot_remove_owner' });
        const allowed = aRole === 'owner' || aRole === 'deputy' || (aRole === 'moderator' && tRole === 'member');
        if (!allowed) return sendJson(res, 403, { error: 'forbidden_role' });
        db.prepare('DELETE FROM group_members WHERE group_id=? AND user_id=?').run(groupId, target.id);
        db.prepare('DELETE FROM group_reads WHERE group_id=? AND user_id=?').run(groupId, target.id);
        pushToGroup(groupId, { type: 'group_member_removed', groupId, username: target.username });
        sendJson(res, 200, { ok: true });
      });
      return;
    }

    if (sub === 'leave' && req.method === 'POST') {
      readJson(req, () => {
        const group = getGroupOr404(res, groupId, me);
        if (!group) return;
        if (memberRole(groupId, me.id) === 'owner') return sendJson(res, 400, { error: 'owner_cannot_leave' });
        db.prepare('DELETE FROM group_members WHERE group_id=? AND user_id=?').run(groupId, me.id);
        db.prepare('DELETE FROM group_reads WHERE group_id=? AND user_id=?').run(groupId, me.id);
        pushToGroup(groupId, { type: 'group_member_removed', groupId, username: me.username, left: true }, me.id);
        sendJson(res, 200, { ok: true });
      });
      return;
    }

    if (sub === 'delete' && req.method === 'POST') {
      readJson(req, () => {
        const group = getGroupOr404(res, groupId, me);
        if (!group) return;
        const aRole = memberRole(groupId, me.id);
        if (aRole !== 'owner' && aRole !== 'deputy') return sendJson(res, 403, { error: 'forbidden_role' });
        pushToGroup(groupId, { type: 'group_deleted', groupId });
        db.prepare('DELETE FROM messages WHERE group_id=?').run(groupId);
        db.prepare('DELETE FROM group_members WHERE group_id=?').run(groupId);
        db.prepare('DELETE FROM group_reads WHERE group_id=?').run(groupId);
        db.prepare('DELETE FROM groups WHERE id=?').run(groupId);
        sendJson(res, 200, { ok: true });
      });
      return;
    }

    if (sub === 'read' && req.method === 'POST') {
      readJson(req, () => {
        const group = getGroupOr404(res, groupId, me);
        if (!group) return;
        const maxRow = db.prepare('SELECT COALESCE(MAX(id),0) AS mx FROM messages WHERE group_id=?').get(groupId);
        db.prepare(`
          INSERT INTO group_reads(group_id, user_id, last_read_id) VALUES(?,?,?)
          ON CONFLICT(group_id, user_id) DO UPDATE SET last_read_id=MAX(last_read_id, excluded.last_read_id)
        `).run(groupId, me.id, maxRow.mx);
        const others = groupMembers(groupId).filter((u) => u.id !== me.id).map((u) => u.id);
        pushToUsers(others, { type: 'group_read', groupId, from: me.username });
        sendJson(res, 200, { ok: true });
      });
      return;
    }
  }

  // رسائل محادثة فردية
  if (route === '/api/messages' && req.method === 'GET') {
    const peerName = (url.searchParams.get('user') || '').trim();
    const after = parseInt(url.searchParams.get('after') || '0', 10) || 0;
    const limit = Math.min(200, Math.max(1, parseInt(url.searchParams.get('limit') || '100', 10) || 100));
    const peer = findUserByIdentifier(peerName);
    if (!peer) return sendJson(res, 404, { error: 'user_not_found' });
    const rows = db.prepare(`
      SELECT id, sender_id, recipient_id, body, created_at, read_at FROM messages
      WHERE group_id IS NULL AND id > ? AND ((sender_id=? AND recipient_id=?) OR (sender_id=? AND recipient_id=?))
      ORDER BY id ASC LIMIT ?
    `).all(after, me.id, peer.id, peer.id, me.id, limit);
    return sendJson(res, 200, {
      messages: rows.map((m) => ({
        id: m.id,
        from: m.sender_id === me.id ? me.username : peer.username,
        to: m.sender_id === me.id ? peer.username : me.username,
        body: m.body,
        created_at: m.created_at,
        read: m.read_at != null,
      })),
    });
  }

  if (route === '/api/messages' && req.method === 'POST') {
    readJson(req, (body) => {
      if (!body) return sendJson(res, 400, { error: 'invalid_json' });
      const to = String(body.to || '').trim();
      const text = String(body.body || '').trim();
      if (!to || !text) return sendJson(res, 400, { error: 'invalid_message' });
      if (text.length > MAX_MESSAGE_CHARS) return sendJson(res, 400, { error: 'message_too_long' });
      const peer = findUserByIdentifier(to);
      if (!peer) return sendJson(res, 404, { error: 'user_not_found' });
      if (peer.id === me.id) return sendJson(res, 400, { error: 'cannot_message_self' });
      const now = Date.now();
      const info = db.prepare('INSERT INTO messages(sender_id, recipient_id, group_id, body, created_at) VALUES(?,?,NULL,?,?)')
        .run(me.id, peer.id, text, now);
      const message = {
        id: Number(info.lastInsertRowid),
        from: me.username,
        to: peer.username,
        groupId: null,
        body: text,
        created_at: now,
        read: false,
      };
      pushToUser(peer.id, { type: 'message', message });
      sendJson(res, 201, message);
    });
    return;
  }

  if (route === '/api/messages/read' && req.method === 'POST') {
    readJson(req, (body) => {
      if (!body) return sendJson(res, 400, { error: 'invalid_json' });
      const from = String(body.from || '').trim();
      const peer = findUserByIdentifier(from);
      if (!peer) return sendJson(res, 404, { error: 'user_not_found' });
      db.prepare('UPDATE messages SET read_at=? WHERE group_id IS NULL AND sender_id=? AND recipient_id=? AND read_at IS NULL')
        .run(Date.now(), peer.id, me.id);
      pushToUser(peer.id, { type: 'read', from: me.username });
      sendJson(res, 200, { ok: true });
    });
    return;
  }

  sendJson(res, 404, { error: 'not_found' });
});

// ---------- WebSocket ----------
const wss = new WebSocket.Server({ server, path: '/ws' });
wss.on('connection', (ws, req) => {
  const url = new URL(req.url, 'http://localhost');
  const auth = verifyToken(url.searchParams.get('token') || '');
  if (!auth) { ws.close(4401, 'unauthorized'); return; }
  const user = db.prepare('SELECT * FROM users WHERE id=?').get(auth.uid);
  if (!user) { ws.close(4401, 'unauthorized'); return; }
  if (user.status === 'banned') { ws.close(4403, 'banned'); return; }
  ensureOwnerRole(user);
  if (!appEnabled() && !isOwnerUser(user)) { ws.close(4403, 'app_disabled'); return; }

  if (!wsByUser.has(user.id)) wsByUser.set(user.id, new Set());
  wsByUser.get(user.id).add(ws);

  ws.on('message', (data) => {
    try {
      const obj = JSON.parse(data.toString());
      if (obj && obj.type === 'ping') ws.send(JSON.stringify({ type: 'pong' }));
    } catch (e) {}
  });
  ws.on('close', () => {
    const set = wsByUser.get(user.id);
    if (set) { set.delete(ws); if (set.size === 0) wsByUser.delete(user.id); }
  });
});

server.listen(PORT, '0.0.0.0', () => {
  console.log('Shiati Messenger server listening on port ' + PORT + ' db=' + DB_PATH);
});
