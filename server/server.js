'use strict';
/**
 * Shiati Messenger — خادم مراسلة بسيط (مرحلة 1-3)
 * Node.js + SQLite مدمج (node:sqlite) + WebSocket (`ws`) لدفع الرسائل فورياً.
 * التشغيل: npm install && npm start   (المنفذ من PORT أو 8787)
 */
const http = require('http');
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');
const { DatabaseSync } = require('node:sqlite');
const WebSocket = require('ws');

const PORT = parseInt(process.env.PORT || '8787', 10);
const DB_PATH = process.env.MESSENGER_DB || path.join(__dirname, 'data.db');
const TOKEN_TTL_MS = 30 * 24 * 60 * 60 * 1000;
const MAX_BODY = 64 * 1024;
const MAX_MESSAGE_CHARS = 2000;

// ---------- قاعدة البيانات ----------
const db = new DatabaseSync(DB_PATH);
db.exec(`
CREATE TABLE IF NOT EXISTS users (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  username TEXT NOT NULL UNIQUE COLLATE NOCASE,
  pass_hash TEXT NOT NULL,
  salt TEXT NOT NULL,
  created_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS messages (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  sender_id INTEGER NOT NULL REFERENCES users(id),
  recipient_id INTEGER NOT NULL REFERENCES users(id),
  body TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  read_at INTEGER
);
CREATE INDEX IF NOT EXISTS idx_messages_pair ON messages(sender_id, recipient_id, id);
CREATE TABLE IF NOT EXISTS settings (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL
);`);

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

// ---------- اتصالات WebSocket حسب المستخدم ----------
const wsByUser = new Map(); // userId -> Set<ws>
function pushToUser(userId, obj) {
  const set = wsByUser.get(userId);
  if (!set) return;
  const text = JSON.stringify(obj);
  for (const ws of set) {
    if (ws.readyState === WebSocket.OPEN) {
      try { ws.send(text); } catch (e) { /* تجاهل */ }
    }
  }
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
    try {
      const text = Buffer.concat(chunks).toString('utf8');
      callback(text ? JSON.parse(text) : {});
    } catch (e) {
      callback(null);
    }
  });
}
function authUser(req) {
  const header = req.headers['authorization'] || '';
  const match = /^Bearer\s+(.+)$/i.exec(header);
  if (!match) return null;
  const data = verifyToken(match[1]);
  if (!data) return null;
  const user = db.prepare('SELECT id, username FROM users WHERE id=?').get(data.uid);
  return user || null;
}

const USERNAME_RE = /^[a-zA-Z0-9_]{3,20}$/;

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

  // تسجيل حساب جديد
  if (route === '/api/register' && req.method === 'POST') {
    readJson(req, (body) => {
      if (!body) return sendJson(res, 400, { error: 'invalid_json' });
      const username = String(body.username || '').trim();
      const password = String(body.password || '');
      if (!USERNAME_RE.test(username)) return sendJson(res, 400, { error: 'invalid_username' });
      if (password.length < 6) return sendJson(res, 400, { error: 'password_too_short' });
      const existing = db.prepare('SELECT id FROM users WHERE username=? COLLATE NOCASE').get(username);
      if (existing) return sendJson(res, 409, { error: 'username_taken' });
      const { salt, hash } = hashPassword(password);
      const info = db.prepare('INSERT INTO users(username, pass_hash, salt, created_at) VALUES(?,?,?,?)')
        .run(username, hash, salt, Date.now());
      const userId = Number(info.lastInsertRowid);
      sendJson(res, 201, { token: signToken(userId, username), username });
    });
    return;
  }

  // تسجيل الدخول
  if (route === '/api/login' && req.method === 'POST') {
    readJson(req, (body) => {
      if (!body) return sendJson(res, 400, { error: 'invalid_json' });
      const username = String(body.username || '').trim();
      const password = String(body.password || '');
      const user = db.prepare('SELECT id, username, pass_hash, salt FROM users WHERE username=? COLLATE NOCASE').get(username);
      if (!user || !verifyPassword(password, user.salt, user.pass_hash)) {
        return sendJson(res, 401, { error: 'invalid_credentials' });
      }
      sendJson(res, 200, { token: signToken(user.id, user.username), username: user.username });
    });
    return;
  }

  // كل المسارات التالية تتطلب مصادقة
  const me = authUser(req);
  if (!me) return sendJson(res, 401, { error: 'unauthorized' });

  // البحث عن مستخدم
  if (route === '/api/users' && req.method === 'GET') {
    const q = (url.searchParams.get('q') || '').trim();
    const like = '%' + q.replace(/[%_]/g, '\\$&') + '%';
    const rows = db.prepare(
      "SELECT username, created_at FROM users WHERE username LIKE ? ESCAPE '\\' AND id != ? ORDER BY username LIMIT 20"
    ).all(like, me.id);
    return sendJson(res, 200, { users: rows.map((r) => ({ username: r.username, created_at: r.created_at })) });
  }

  // قائمة المحادثات (آخر رسالة + غير مقروء لكل نظير)
  if (route === '/api/conversations' && req.method === 'GET') {
    const peers = db.prepare(`
      SELECT u.id AS peer_id, u.username AS peer_name,
             (SELECT body FROM messages m WHERE (m.sender_id=u.id AND m.recipient_id=?) OR (m.sender_id=? AND m.recipient_id=u.id) ORDER BY m.id DESC LIMIT 1) AS last_body,
             (SELECT created_at FROM messages m WHERE (m.sender_id=u.id AND m.recipient_id=?) OR (m.sender_id=? AND m.recipient_id=u.id) ORDER BY m.id DESC LIMIT 1) AS last_at,
             (SELECT COUNT(*) FROM messages m WHERE m.sender_id=u.id AND m.recipient_id=? AND m.read_at IS NULL) AS unread
      FROM users u
      WHERE EXISTS (SELECT 1 FROM messages m WHERE (m.sender_id=u.id AND m.recipient_id=?) OR (m.sender_id=? AND m.recipient_id=u.id))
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

  // رسائل محادثة مع مستخدم محدد (بعد معرّف اختياري للمزامنة)
  if (route === '/api/messages' && req.method === 'GET') {
    const peerName = (url.searchParams.get('user') || '').trim();
    const after = parseInt(url.searchParams.get('after') || '0', 10) || 0;
    const limit = Math.min(200, Math.max(1, parseInt(url.searchParams.get('limit') || '100', 10) || 100));
    const peer = db.prepare('SELECT id, username FROM users WHERE username=? COLLATE NOCASE').get(peerName);
    if (!peer) return sendJson(res, 404, { error: 'user_not_found' });
    const rows = db.prepare(`
      SELECT id, sender_id, recipient_id, body, created_at, read_at FROM messages
      WHERE id > ? AND ((sender_id=? AND recipient_id=?) OR (sender_id=? AND recipient_id=?))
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

  // إرسال رسالة
  if (route === '/api/messages' && req.method === 'POST') {
    readJson(req, (body) => {
      if (!body) return sendJson(res, 400, { error: 'invalid_json' });
      const to = String(body.to || '').trim();
      const text = String(body.body || '').trim();
      if (!to || !text) return sendJson(res, 400, { error: 'invalid_message' });
      if (text.length > MAX_MESSAGE_CHARS) return sendJson(res, 400, { error: 'message_too_long' });
      const peer = db.prepare('SELECT id, username FROM users WHERE username=? COLLATE NOCASE').get(to);
      if (!peer) return sendJson(res, 404, { error: 'user_not_found' });
      if (peer.id === me.id) return sendJson(res, 400, { error: 'cannot_message_self' });
      const now = Date.now();
      const info = db.prepare('INSERT INTO messages(sender_id, recipient_id, body, created_at) VALUES(?,?,?,?)')
        .run(me.id, peer.id, text, now);
      const message = {
        id: Number(info.lastInsertRowid),
        from: me.username,
        to: peer.username,
        body: text,
        created_at: now,
        read: false,
      };
      pushToUser(peer.id, { type: 'message', message });
      sendJson(res, 201, message);
    });
    return;
  }

  // وضع رسائل الطرف الآخر مقروءة
  if (route === '/api/messages/read' && req.method === 'POST') {
    readJson(req, (body) => {
      if (!body) return sendJson(res, 400, { error: 'invalid_json' });
      const from = String(body.from || '').trim();
      const peer = db.prepare('SELECT id FROM users WHERE username=? COLLATE NOCASE').get(from);
      if (!peer) return sendJson(res, 404, { error: 'user_not_found' });
      db.prepare('UPDATE messages SET read_at=? WHERE sender_id=? AND recipient_id=? AND read_at IS NULL')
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
  const user = db.prepare('SELECT id, username FROM users WHERE id=?').get(auth.uid);
  if (!user) { ws.close(4401, 'unauthorized'); return; }

  if (!wsByUser.has(user.id)) wsByUser.set(user.id, new Set());
  wsByUser.get(user.id).add(ws);

  ws.on('message', (data) => {
    try {
      const obj = JSON.parse(data.toString());
      if (obj && obj.type === 'ping') ws.send(JSON.stringify({ type: 'pong' }));
    } catch (e) { /* تجاهل */ }
  });
  ws.on('close', () => {
    const set = wsByUser.get(user.id);
    if (set) { set.delete(ws); if (set.size === 0) wsByUser.delete(user.id); }
  });
});

server.listen(PORT, '0.0.0.0', () => {
  console.log('Shiati Messenger server listening on port ' + PORT + ' db=' + DB_PATH);
});
