// Ordo-Team-Relay – Vorgabe: docs/TEAM-RELAY.md
// Speichert nur verschlüsselte Datensätze; kennt weder Schlüssel noch Inhalte.
import http from 'node:http';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { openDb } from './db.js';

const ID_RE = /^[A-Za-z0-9_\-:]{1,100}$/;
const B64_RE = /^[A-Za-z0-9+/]*={0,2}$/;
const MAX_RECORD_BYTES = 2 * 1024 * 1024; // 2 MB je Datensatz (entschlüsselt gemessen: base64-dekodiert)
// base64 bläht um 4/3 auf; dazu etwas Luft für JSON-Hülle.
const MAX_BODY_BYTES = Math.ceil((MAX_RECORD_BYTES * 4) / 3) + 4096;
const DAY_MS = 24 * 60 * 60 * 1000;
const INACTIVE_MS = 365 * DAY_MS;

class HttpError extends Error {
  constructor(status, code, extraHeaders) {
    super(code);
    this.status = status;
    this.code = code;
    this.extraHeaders = extraHeaders;
  }
}

/** authHash annehmen als hex (64 Zeichen) oder base64/base64url (32 Byte) → hex. */
function normalizeAuthHash(v) {
  if (typeof v !== 'string') return null;
  if (/^[0-9a-fA-F]{64}$/.test(v)) return v.toLowerCase();
  if (/^[A-Za-z0-9+/_-]{43}=?$/.test(v)) {
    const buf = Buffer.from(v.replace(/-/g, '+').replace(/_/g, '/'), 'base64');
    if (buf.length === 32) return buf.toString('hex');
  }
  return null;
}

function sha256(s) {
  return crypto.createHash('sha256').update(s, 'utf8').digest();
}

function checkAuth(req, team) {
  const h = req.headers.authorization || '';
  const m = /^Bearer\s+(\S+)$/.exec(h);
  if (!m) throw new HttpError(401, 'unauthorized');
  const given = sha256(m[1]);
  const stored = Buffer.from(team.auth_hash, 'hex');
  if (stored.length !== given.length || !crypto.timingSafeEqual(given, stored)) {
    throw new HttpError(401, 'unauthorized');
  }
}

function readJson(req) {
  return new Promise((resolve, reject) => {
    const ct = String(req.headers['content-type'] || '').toLowerCase();
    if (!ct.startsWith('application/json')) {
      req.resume();
      return reject(new HttpError(415, 'json_required'));
    }
    const declared = Number(req.headers['content-length']);
    if (Number.isFinite(declared) && declared > MAX_BODY_BYTES) {
      req.resume();
      return reject(new HttpError(413, 'too_large'));
    }
    const chunks = [];
    let size = 0;
    let failed = false;
    req.on('data', (c) => {
      if (failed) return;
      size += c.length;
      if (size > MAX_BODY_BYTES) {
        failed = true;
        chunks.length = 0;
        reject(new HttpError(413, 'too_large'));
        return;
      }
      chunks.push(c);
    });
    req.on('end', () => {
      if (failed) return;
      try {
        const v = JSON.parse(Buffer.concat(chunks).toString('utf8'));
        if (!v || typeof v !== 'object' || Array.isArray(v)) throw new Error('not an object');
        resolve(v);
      } catch {
        reject(new HttpError(400, 'invalid_json'));
      }
    });
    req.on('error', () => {
      if (!failed) reject(new HttpError(400, 'read_error'));
      failed = true;
    });
  });
}

function validId(v, what) {
  if (typeof v !== 'string' || !ID_RE.test(v)) throw new HttpError(400, `invalid_${what}`);
  return v;
}

function validData(v) {
  if (typeof v !== 'string' || v.length === 0 || v.length % 4 !== 0 || !B64_RE.test(v)) {
    throw new HttpError(400, 'invalid_data');
  }
  const pad = v.endsWith('==') ? 2 : v.endsWith('=') ? 1 : 0;
  const bytes = (v.length / 4) * 3 - pad;
  if (bytes > MAX_RECORD_BYTES) throw new HttpError(413, 'too_large');
  return v;
}

function decodeSegment(s) {
  try {
    return decodeURIComponent(s);
  } catch {
    throw new HttpError(400, 'invalid_path');
  }
}

/** Einfache Ratenbegrenzung je IP (festes Zeitfenster). */
export function createRateLimiter({ limit = 120, windowMs = 60_000 } = {}) {
  const hits = new Map();
  return {
    allow(ip, at = Date.now()) {
      let e = hits.get(ip);
      if (!e || at - e.start >= windowMs) {
        e = { start: at, count: 0 };
        hits.set(ip, e);
      }
      e.count += 1;
      return e.count <= limit ? 0 : Math.ceil((e.start + windowMs - at) / 1000);
    },
    prune(at = Date.now()) {
      for (const [ip, e] of hits) if (at - e.start >= windowMs) hits.delete(ip);
    },
    get size() {
      return hits.size;
    },
  };
}

function clientIp(req, trustProxy) {
  if (trustProxy) {
    const cf = req.headers['cf-connecting-ip'];
    if (typeof cf === 'string' && cf) return cf.trim();
    const real = req.headers['x-real-ip'];
    if (typeof real === 'string' && real) return real.trim();
    const xff = req.headers['x-forwarded-for'];
    if (typeof xff === 'string' && xff) return xff.split(',')[0].trim();
  }
  return req.socket.remoteAddress || 'unknown';
}

/**
 * Baut den Relay-Server (ohne zu lauschen).
 * @param {object} opts
 * @param {string} [opts.dbPath]
 * @param {number} [opts.rateLimit] Anfragen je Minute und IP
 * @param {boolean} [opts.trustProxy] IP aus CF-Connecting-IP / X-Real-IP / X-Forwarded-For lesen
 * @param {(line:string)=>void} [opts.log]
 * @param {boolean} [opts.cleanupTimer] 24-h-Aufräumen starten
 */
export async function createRelay(opts = {}) {
  const db = await openDb(opts.dbPath ?? './data/relay.sqlite');
  const limiter = createRateLimiter({ limit: opts.rateLimit ?? 120 });
  const trustProxy = opts.trustProxy ?? true;
  const log = opts.log ?? ((l) => console.log(l));

  const removed = db.cleanup(INACTIVE_MS);
  if (removed) log(`cleanup: ${removed} inaktive Teams gelöscht`);
  const timers = [];
  if (opts.cleanupTimer !== false) {
    timers.push(setInterval(() => {
      try {
        const n = db.cleanup(INACTIVE_MS);
        if (n) log(`cleanup: ${n} inaktive Teams gelöscht`);
      } catch (e) {
        log(`cleanup error: ${e.message}`);
      }
    }, DAY_MS));
  }
  timers.push(setInterval(() => limiter.prune(), 60_000));
  for (const t of timers) t.unref();

  function requireTeam(teamId) {
    const team = db.getTeam(teamId);
    if (!team) throw new HttpError(404, 'team_not_found');
    return team;
  }

  async function route(req, url, ctx) {
    const seg = url.pathname.split('/').filter(Boolean).map(decodeSegment);
    const m = req.method;

    if (seg.length === 1 && seg[0] === 'health') {
      ctx.pattern = '/health';
      if (m !== 'GET') throw new HttpError(405, 'method_not_allowed');
      return [200, { ok: true }];
    }
    if (seg[0] !== 'v1' || seg[1] !== 'teams') throw new HttpError(404, 'not_found');

    // /v1/teams
    if (seg.length === 2) {
      ctx.pattern = '/v1/teams';
      if (m !== 'POST') throw new HttpError(405, 'method_not_allowed');
      const body = await readJson(req);
      const teamId = validId(body.teamId, 'teamId');
      const authHash = normalizeAuthHash(body.authHash);
      if (!authHash) throw new HttpError(400, 'invalid_authHash');
      if (!db.createTeam(teamId, authHash)) throw new HttpError(409, 'team_exists');
      return [201, { ok: true }];
    }

    const teamId = validId(seg[2], 'teamId');

    // /v1/teams/{teamId}
    if (seg.length === 3) {
      ctx.pattern = '/v1/teams/:teamId';
      if (m !== 'DELETE') throw new HttpError(405, 'method_not_allowed');
      const team = requireTeam(teamId);
      checkAuth(req, team);
      db.deleteTeam(teamId);
      return [200, { ok: true }];
    }

    // /v1/teams/{teamId}/changes
    if (seg.length === 4 && seg[3] === 'changes') {
      ctx.pattern = '/v1/teams/:teamId/changes';
      if (m !== 'GET') throw new HttpError(405, 'method_not_allowed');
      const team = requireTeam(teamId);
      checkAuth(req, team);
      const sinceRaw = url.searchParams.get('since') ?? '0';
      const limitRaw = url.searchParams.get('limit') ?? '500';
      if (!/^\d{1,15}$/.test(sinceRaw) || !/^\d{1,4}$/.test(limitRaw)) throw new HttpError(400, 'invalid_query');
      const since = Number(sinceRaw);
      const limit = Math.min(Math.max(Number(limitRaw), 1), 500);
      db.touch(teamId);
      return [200, db.changes(teamId, since, limit)];
    }

    // /v1/teams/{teamId}/rotate
    if (seg.length === 4 && seg[3] === 'rotate') {
      ctx.pattern = '/v1/teams/:teamId/rotate';
      if (m !== 'POST') throw new HttpError(405, 'method_not_allowed');
      const team = requireTeam(teamId);
      checkAuth(req, team);
      const body = await readJson(req);
      const authHash = normalizeAuthHash(body.authHash);
      if (!authHash) throw new HttpError(400, 'invalid_authHash');
      db.rotate(teamId, authHash);
      return [200, { ok: true }];
    }

    // /v1/teams/{teamId}/records/{recordId}
    if (seg.length === 5 && seg[3] === 'records') {
      ctx.pattern = '/v1/teams/:teamId/records/:recordId';
      const recordId = validId(seg[4], 'recordId');
      if (m === 'PUT') {
        const team = requireTeam(teamId);
        checkAuth(req, team);
        const body = await readJson(req);
        const data = validData(body.data);
        return [200, { seq: db.putRecord(teamId, recordId, data) }];
      }
      if (m === 'DELETE') {
        const team = requireTeam(teamId);
        checkAuth(req, team);
        return [200, { seq: db.putRecord(teamId, recordId, null) }];
      }
      throw new HttpError(405, 'method_not_allowed');
    }

    throw new HttpError(404, 'not_found');
  }

  const server = http.createServer(async (req, res) => {
    const started = process.hrtime.bigint();
    const ctx = { pattern: '-' };
    let status = 500;
    let payload;
    let headers = {};
    try {
      const retryAfter = limiter.allow(clientIp(req, trustProxy));
      if (retryAfter) throw new HttpError(429, 'rate_limited', { 'Retry-After': String(retryAfter) });
      const url = new URL(req.url, 'http://relay.local');
      [status, payload] = await route(req, url, ctx);
    } catch (e) {
      if (e instanceof HttpError) {
        status = e.status;
        payload = { error: e.code };
        headers = e.extraHeaders || {};
        if (status === 413 || status === 415) headers.Connection = 'close';
      } else {
        status = 500;
        payload = { error: 'internal' };
        log(`error: ${e && e.message}`);
      }
    }
    const body = JSON.stringify(payload);
    res.writeHead(status, {
      'Content-Type': 'application/json; charset=utf-8',
      'Content-Length': Buffer.byteLength(body),
      'Cache-Control': 'no-store',
      'X-Content-Type-Options': 'nosniff',
      ...headers,
    });
    if (headers.Connection === 'close') res.on('finish', () => req.socket.destroy());
    res.end(body);
    const ms = Number(process.hrtime.bigint() - started) / 1e6;
    // Eine Zeile je Anfrage – ohne IDs, Inhalte oder Schlüssel.
    log(`${new Date().toISOString()} ${req.method} ${ctx.pattern} ${status} ${ms.toFixed(1)}ms`);
  });
  server.requestTimeout = 60_000;
  server.headersTimeout = 15_000;

  server.on('close', () => {
    for (const t of timers) clearInterval(t);
    db.close();
  });

  return { server, db };
}

// Direktstart: node src/server.js
// Unter PM2 ist argv[1] der PM2-Starter, deshalb zusätzlich ORDO_RELAY_START=1 (ecosystem.config.cjs).
if (process.env.ORDO_RELAY_START === '1' || (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1])) {
  const port = Number(process.env.PORT || 4300);
  const { server } = await createRelay({
    dbPath: process.env.DB_PATH || './data/relay.sqlite',
    rateLimit: Number(process.env.RATE_LIMIT || 120),
    trustProxy: process.env.TRUST_PROXY !== '0',
  });
  server.on('error', (e) => {
    console.error(`ordo-relay: Start fehlgeschlagen (${e.code || e.message})`);
    process.exit(1);
  });
  server.listen(port, '127.0.0.1', () => {
    console.log(`ordo-relay lauscht auf 127.0.0.1:${port}`);
  });
  const stop = () => server.close(() => process.exit(0));
  process.on('SIGINT', stop);
  process.on('SIGTERM', stop);
}
