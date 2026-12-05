import { test, before, after } from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import http from 'node:http';
import { duplexPair } from 'node:stream';
import { createRelay, createRateLimiter } from '../src/server.js';

// Echtes HTTP über TCP (127.0.0.1, Port 0). Verbietet die Umgebung das Lauschen
// (z. B. Sandbox: listen EPERM), läuft dasselbe HTTP über ein In-Prozess-Socketpaar.
async function start(server) {
  try {
    await new Promise((resolve, reject) => {
      server.once('error', reject);
      server.listen(0, '127.0.0.1', () => { server.off('error', reject); resolve(); });
    });
    const { port } = server.address();
    return { mode: 'tcp', connect: () => ({ host: '127.0.0.1', port }) };
  } catch (e) {
    if (e.code !== 'EPERM' && e.code !== 'EACCES') throw e;
    const agent = new http.Agent({ keepAlive: false });
    agent.createConnection = () => {
      const [client, srv] = duplexPair();
      server.emit('connection', srv);
      return client;
    };
    return { mode: 'in-process', connect: () => ({ host: 'relay.test', agent }) };
  }
}

async function stop(server, transport) {
  server.closeAllConnections();
  if (transport.mode === 'tcp') await new Promise((r) => server.close(r));
  else server.emit('close');
}

function request(transport, method, path, headers = {}, payload) {
  return new Promise((resolve, reject) => {
    const h = { ...headers };
    if (payload !== undefined) h['Content-Length'] = Buffer.byteLength(payload);
    const req = http.request({ method, path, headers: h, agent: false, ...transport.connect() }, (res) => {
      const chunks = [];
      res.on('data', (c) => chunks.push(c));
      res.on('end', () => resolve({ status: res.statusCode, headers: res.headers, text: Buffer.concat(chunks).toString('utf8') }));
      res.on('error', reject);
    });
    // Server darf bei 413 vorzeitig antworten und schließen – Schreibfehler danach ignorieren.
    // Über TCP kann die Verbindung vor dem Lesen der 413-Antwort zurückgesetzt werden: dann gilt 413.
    req.on('error', (e) => (e.code === 'EPIPE' || e.code === 'ECONNRESET' ? resolve({ status: 413, headers: {}, text: '' }) : reject(e)));
    if (payload !== undefined) req.end(payload);
    else req.end();
  });
}

const logs = [];
let relay;
let transport;

function newTeam() {
  const teamId = crypto.randomBytes(16).toString('base64url');
  const key = crypto.randomBytes(32);
  return { teamId, ...creds(key, teamId) };
}
// wie in docs/TEAM-RELAY.md: auth = base64url(HMAC-SHA256(schlüssel, "ordo-relay-auth:" + teamId))
function creds(key, teamId) {
  const auth = crypto.createHmac('sha256', key).update('ordo-relay-auth:' + teamId).digest('base64url');
  const authHash = crypto.createHash('sha256').update(auth).digest('hex');
  return { key, auth, authHash };
}

async function call(method, path, { body, auth, raw, headers = {} } = {}) {
  const h = { ...headers };
  if (auth) h.Authorization = `Bearer ${auth}`;
  let payload;
  if (raw !== undefined) payload = raw;
  else if (body !== undefined) {
    payload = JSON.stringify(body);
    h['Content-Type'] ??= 'application/json';
  }
  const res = await request(transport, method, path, h, payload);
  return { status: res.status, json: res.text ? JSON.parse(res.text) : null, headers: res.headers };
}

async function createTeam(t) {
  const r = await call('POST', '/v1/teams', { body: { teamId: t.teamId, authHash: t.authHash } });
  assert.equal(r.status, 201);
}

const b64 = (s) => Buffer.from(s).toString('base64');

before(async () => {
  relay = await createRelay({ dbPath: ':memory:', rateLimit: 100000, log: (l) => logs.push(l), cleanupTimer: false });
  transport = await start(relay.server);
  console.log(`# Transport: ${transport.mode}`);
});

after(async () => {
  await stop(relay.server, transport);
});

test('GET /health', async () => {
  const r = await call('GET', '/health');
  assert.equal(r.status, 200);
  assert.deepEqual(r.json, { ok: true });
});

test('Team anlegen, doppelt → 409, ungültig → 400', async () => {
  const t = newTeam();
  await createTeam(t);
  const dup = await call('POST', '/v1/teams', { body: { teamId: t.teamId, authHash: t.authHash } });
  assert.equal(dup.status, 409);
  assert.equal((await call('POST', '/v1/teams', { body: { teamId: 'a/b', authHash: t.authHash } })).status, 400);
  assert.equal((await call('POST', '/v1/teams', { body: { teamId: 'x'.repeat(101), authHash: t.authHash } })).status, 400);
  assert.equal((await call('POST', '/v1/teams', { body: { teamId: 'ok-id', authHash: 'kurz' } })).status, 400);
  assert.equal((await call('POST', '/v1/teams', { raw: '{kaputt', headers: { 'Content-Type': 'application/json' } })).status, 400);
  assert.equal((await call('POST', '/v1/teams', { raw: 'teamId=x', headers: { 'Content-Type': 'text/plain' } })).status, 415);
  // authHash auch als base64url akzeptiert
  const t2 = newTeam();
  const b64h = Buffer.from(t2.authHash, 'hex').toString('base64url');
  assert.equal((await call('POST', '/v1/teams', { body: { teamId: t2.teamId, authHash: b64h } })).status, 201);
  assert.equal((await call('GET', `/v1/teams/${t2.teamId}/changes`, { auth: t2.auth })).status, 200);
});

test('PUT/GET/DELETE Datensätze mit seq, Upsert und Löschvermerk', async () => {
  const t = newTeam();
  await createTeam(t);
  const p = `/v1/teams/${t.teamId}`;

  let r = await call('PUT', `${p}/records/p:seite-1`, { auth: t.auth, body: { data: b64('v1') } });
  assert.equal(r.status, 200);
  assert.equal(r.json.seq, 1);
  r = await call('PUT', `${p}/records/m:mitglied-1`, { auth: t.auth, body: { data: b64('m1') } });
  assert.equal(r.json.seq, 2);
  r = await call('PUT', `${p}/records/p:seite-1`, { auth: t.auth, body: { data: b64('v2') } });
  assert.equal(r.json.seq, 3);

  r = await call('GET', `${p}/changes?since=0`, { auth: t.auth });
  assert.equal(r.status, 200);
  assert.equal(r.json.latest, 3);
  assert.deepEqual(r.json.changes, [
    { recordId: 'm:mitglied-1', seq: 2, data: b64('m1'), deleted: false },
    { recordId: 'p:seite-1', seq: 3, data: b64('v2'), deleted: false },
  ]);

  r = await call('GET', `${p}/changes?since=2`, { auth: t.auth });
  assert.equal(r.json.changes.length, 1);
  assert.equal(r.json.changes[0].recordId, 'p:seite-1');

  r = await call('DELETE', `${p}/records/p:seite-1`, { auth: t.auth });
  assert.equal(r.status, 200);
  assert.equal(r.json.seq, 4);
  r = await call('GET', `${p}/changes?since=3`, { auth: t.auth });
  assert.deepEqual(r.json, { changes: [{ recordId: 'p:seite-1', seq: 4, data: null, deleted: true }], latest: 4 });

  // limit + Paging
  r = await call('GET', `${p}/changes?since=0&limit=1`, { auth: t.auth });
  assert.equal(r.json.changes.length, 1);
  assert.equal(r.json.changes[0].seq, 2);
  assert.equal(r.json.latest, 4);

  // Löschvermerk für nie vorhandenen Datensatz
  r = await call('DELETE', `${p}/records/p:unbekannt`, { auth: t.auth });
  assert.equal(r.json.seq, 5);

  // ungültige Eingaben
  assert.equal((await call('PUT', `${p}/records/p:x`, { auth: t.auth, body: { data: 'nicht base64!' } })).status, 400);
  assert.equal((await call('PUT', `${p}/records/p:x`, { auth: t.auth, body: { data: '' } })).status, 400);
  assert.equal((await call('PUT', `${p}/records/p:x`, { auth: t.auth, body: { data: 123 } })).status, 400);
  assert.equal((await call('PUT', `${p}/records/p%2Fx`, { auth: t.auth, body: { data: b64('a') } })).status, 400);
  assert.equal((await call('PUT', `${p}/records/${'r'.repeat(101)}`, { auth: t.auth, body: { data: b64('a') } })).status, 400);
  assert.equal((await call('GET', `${p}/changes?since=-1`, { auth: t.auth })).status, 400);
  assert.equal((await call('GET', `${p}/changes?since=abc`, { auth: t.auth })).status, 400);
});

test('Folgenummern sind je Team getrennt', async () => {
  const a = newTeam();
  const b = newTeam();
  await createTeam(a);
  await createTeam(b);
  await call('PUT', `/v1/teams/${a.teamId}/records/p:1`, { auth: a.auth, body: { data: b64('a') } });
  await call('PUT', `/v1/teams/${a.teamId}/records/p:2`, { auth: a.auth, body: { data: b64('a') } });
  const r = await call('PUT', `/v1/teams/${b.teamId}/records/p:1`, { auth: b.auth, body: { data: b64('b') } });
  assert.equal(r.json.seq, 1);
  const ch = await call('GET', `/v1/teams/${b.teamId}/changes`, { auth: b.auth });
  assert.equal(ch.json.changes.length, 1);
  assert.equal(ch.json.changes[0].data, b64('b'));
});

test('Zugriffsschutz: falscher/fehlender Schlüssel → 401, unbekanntes Team → 404', async () => {
  const t = newTeam();
  const other = newTeam();
  await createTeam(t);
  const p = `/v1/teams/${t.teamId}`;
  assert.equal((await call('GET', `${p}/changes`)).status, 401);
  assert.equal((await call('GET', `${p}/changes`, { auth: other.auth })).status, 401);
  assert.equal((await call('PUT', `${p}/records/p:1`, { auth: other.auth, body: { data: b64('x') } })).status, 401);
  assert.equal((await call('DELETE', `${p}/records/p:1`, { auth: other.auth })).status, 401);
  assert.equal((await call('POST', `${p}/rotate`, { auth: other.auth, body: { authHash: other.authHash } })).status, 401);
  assert.equal((await call('DELETE', p, { auth: other.auth })).status, 401);
  assert.equal((await call('GET', `/v1/teams/${other.teamId}/changes`, { auth: other.auth })).status, 404);
  assert.equal((await call('GET', '/v1/gibtsnicht')).status, 404);
  assert.equal((await call('PATCH', `${p}/records/p:1`, { auth: t.auth })).status, 405);
});

test('Schlüssel rotieren: alter auth ungültig, neuer gültig, Daten bleiben', async () => {
  const t = newTeam();
  await createTeam(t);
  const p = `/v1/teams/${t.teamId}`;
  await call('PUT', `${p}/records/p:1`, { auth: t.auth, body: { data: b64('x') } });
  const neu = creds(crypto.randomBytes(32), t.teamId);
  assert.equal((await call('POST', `${p}/rotate`, { auth: t.auth, body: { authHash: 'falsch' } })).status, 400);
  const r = await call('POST', `${p}/rotate`, { auth: t.auth, body: { authHash: neu.authHash } });
  assert.equal(r.status, 200);
  assert.equal((await call('GET', `${p}/changes`, { auth: t.auth })).status, 401);
  const ch = await call('GET', `${p}/changes`, { auth: neu.auth });
  assert.equal(ch.status, 200);
  assert.equal(ch.json.latest, 1);
});

test('Team auflösen löscht alles', async () => {
  const t = newTeam();
  await createTeam(t);
  const p = `/v1/teams/${t.teamId}`;
  await call('PUT', `${p}/records/p:1`, { auth: t.auth, body: { data: b64('x') } });
  assert.equal((await call('DELETE', p, { auth: t.auth })).status, 200);
  assert.equal((await call('GET', `${p}/changes`, { auth: t.auth })).status, 404);
  // teamId danach wieder frei, beginnt bei seq 1
  await createTeam(t);
  const r = await call('PUT', `${p}/records/p:1`, { auth: t.auth, body: { data: b64('y') } });
  assert.equal(r.json.seq, 1);
  const ch = await call('GET', `${p}/changes`, { auth: t.auth });
  assert.equal(ch.json.changes.length, 1);
});

test('Größengrenze: 2 MB je Datensatz', async () => {
  const t = newTeam();
  await createTeam(t);
  const p = `/v1/teams/${t.teamId}/records/p:gross`;
  const ok = crypto.randomBytes(2 * 1024 * 1024).toString('base64');
  let r = await call('PUT', p, { auth: t.auth, body: { data: ok } });
  assert.equal(r.status, 200);
  const zuGross = crypto.randomBytes(2 * 1024 * 1024 + 3).toString('base64');
  r = await call('PUT', p, { auth: t.auth, body: { data: zuGross } });
  assert.equal(r.status, 413);
  const vielZuGross = 'A'.repeat(4 * 1024 * 1024);
  r = await call('PUT', p, { auth: t.auth, body: { data: vielZuGross } });
  assert.equal(r.status, 413);
});

test('Protokoll enthält weder IDs noch Schlüssel noch Inhalte', async () => {
  const t = newTeam();
  await createTeam(t);
  await call('PUT', `/v1/teams/${t.teamId}/records/p:geheim`, { auth: t.auth, body: { data: b64('inhalt') } });
  const all = logs.join('\n');
  assert.ok(!all.includes(t.teamId));
  assert.ok(!all.includes(t.auth));
  assert.ok(!all.includes('p:geheim'));
  assert.ok(!all.includes(b64('inhalt')));
  assert.match(all, /PUT \/v1\/teams\/:teamId\/records\/:recordId 200 [\d.]+ms/);
});

test('Ratenbegrenzung → 429', async () => {
  const small = await createRelay({ dbPath: ':memory:', rateLimit: 3, log: () => {}, cleanupTimer: false });
  const tr = await start(small.server);
  const codes = [];
  for (let i = 0; i < 5; i++) codes.push((await request(tr, 'GET', '/health')).status);
  // andere IP (über Proxy-Header) hat eigenes Kontingent
  const other = await request(tr, 'GET', '/health', { 'CF-Connecting-IP': '203.0.113.9' });
  await stop(small.server, tr);
  assert.deepEqual(codes, [200, 200, 200, 429, 429]);
  assert.equal(other.status, 200);

  const rl = createRateLimiter({ limit: 1, windowMs: 1000 });
  assert.equal(rl.allow('a', 0), 0);
  assert.ok(rl.allow('a', 10) > 0);
  assert.equal(rl.allow('a', 1000), 0);
  rl.prune(5000);
  assert.equal(rl.size, 0);
});

test('Inaktive Teams werden nach 365 Tagen gelöscht', async () => {
  const { db } = relay;
  const t = newTeam();
  await createTeam(t);
  const day = 24 * 60 * 60 * 1000;
  const year = 365 * day;
  assert.equal(db.cleanup(year, Date.now() + 364 * day), 0);
  assert.ok(db.getTeam(t.teamId));
  assert.ok(db.cleanup(year, Date.now() + 366 * day) >= 1);
  assert.equal(db.getTeam(t.teamId), null);
});
