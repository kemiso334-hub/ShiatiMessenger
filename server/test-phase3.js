'use strict';
/** Phase 3 gate test: realtime WebSocket push between two clients.
 *  Run with server up on :8787 with a FRESH database. Exits non-zero on failure. */
const WebSocket = require('ws');

const BASE = 'http://127.0.0.1:8787';

function check(cond, msg) {
  console.log((cond ? 'PASS: ' : 'FAIL: ') + msg);
  if (!cond) process.exit(1);
}

async function api(method, path, body, token) {
  const res = await fetch(BASE + path, {
    method,
    headers: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: 'Bearer ' + token } : {}),
    },
    body: body ? JSON.stringify(body) : undefined,
  });
  const text = await res.text();
  let json = {};
  try { json = JSON.parse(text); } catch (e) {}
  return { status: res.status, json };
}

function connectWs(token) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket('ws://127.0.0.1:8787/ws?token=' + encodeURIComponent(token));
    const events = [];
    ws.on('message', (data) => {
      try { events.push(JSON.parse(data.toString())); } catch (e) {}
    });
    ws.on('open', () => resolve({ ws, events }));
    ws.on('error', (err) => reject(err));
  });
}

function waitFor(events, pred, timeoutMs) {
  return new Promise((resolve) => {
    const start = Date.now();
    const timer = setInterval(() => {
      const hit = events.find(pred);
      if (hit) { clearInterval(timer); resolve(hit); }
      else if (Date.now() - start > timeoutMs) { clearInterval(timer); resolve(null); }
    }, 50);
  });
}

async function main() {
  const health = await fetch(BASE + '/health').then((r) => r.json());
  check(health.ok === true, 'server healthy');

  const ra = await api('POST', '/api/register', { username: 'alice', password: 'secret1' });
  check(ra.status === 201, 'register alice');
  const rb = await api('POST', '/api/register', { username: 'bob', password: 'hunter22' });
  check(rb.status === 201, 'register bob');
  const ta = ra.json.token, tb = rb.json.token;

  // bad-token WS must be rejected
  let badRejected = false;
  await new Promise((resolve) => {
    const bad = new WebSocket('ws://127.0.0.1:8787/ws?token=invalid');
    bad.on('close', (code) => { badRejected = code === 4401; resolve(); });
    bad.on('error', () => {});
    setTimeout(resolve, 3000);
  });
  check(badRejected, 'WS with bad token rejected (4401)');

  const bob = await connectWs(tb);
  const alice = await connectWs(ta);
  check(true, 'both WS connected');

  // ping/pong sanity
  bob.ws.send(JSON.stringify({ type: 'ping' }));
  const pong = await waitFor(bob.events, (e) => e.type === 'pong', 3000);
  check(!!pong, 'ping -> pong');

  // alice -> bob realtime
  const sent1 = await api('POST', '/api/messages', { to: 'bob', body: 'مرحبا فوري' }, ta);
  check(sent1.status === 201, 'alice sends via REST');
  const got1 = await waitFor(bob.events, (e) => e.type === 'message' && e.message.body === 'مرحبا فوري', 5000);
  check(!!got1 && got1.message.id === sent1.json.id && got1.message.from === 'alice',
    'bob receives alice message instantly via WS (id matches REST response)');

  // bob -> alice realtime
  const sent2 = await api('POST', '/api/messages', { to: 'alice', body: 'وصلني ردك' }, tb);
  check(sent2.status === 201, 'bob sends via REST');
  const got2 = await waitFor(alice.events, (e) => e.type === 'message' && e.message.body === 'وصلني ردك', 5000);
  check(!!got2 && got2.message.from === 'bob', 'alice receives bob reply instantly via WS');

  // read marking pushes event to sender
  const readRes = await api('POST', '/api/messages/read', { from: 'bob' }, ta);
  check(readRes.status === 200, 'alice marks bob messages read');
  const readEvt = await waitFor(bob.events, (e) => e.type === 'read' && e.from === 'alice', 5000);
  check(!!readEvt, 'bob notified of read via WS');

  // offline behavior: bob disconnects, alice sends, bob reconnects -> no WS replay,
  // but REST history has it (phase 5 sync will fetch it on open)
  bob.ws.close();
  await new Promise((r) => setTimeout(r, 400));
  const sent3 = await api('POST', '/api/messages', { to: 'bob', body: 'رسالة وأنت غير متصل' }, ta);
  check(sent3.status === 201, 'alice sends while bob offline');
  const bob2 = await connectWs(tb);
  const replay = await waitFor(bob2.events, (e) => e.type === 'message' && e.message.body === 'رسالة وأنت غير متصل', 1500);
  check(replay === null, 'no WS replay of offline message (expected; REST sync covers it)');
  const hist = await api('GET', '/api/messages?user=alice&after=0', null, tb);
  check(hist.status === 200 && hist.json.messages.some((m) => m.body === 'رسالة وأنت غير متصل'),
    'offline message present in REST history after reconnect');

  bob2.ws.close();
  alice.ws.close();
  console.log('ALL PHASE3 TESTS PASSED');
  process.exit(0);
}

main().catch((e) => { console.error('FAIL:', e && e.message ? e.message : e); process.exit(1); });
