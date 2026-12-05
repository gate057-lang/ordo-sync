// Speicherschicht des Ordo-Relays (SQLite).
// Bevorzugt das eingebaute node:sqlite (Node >= 22.5), sonst better-sqlite3.
import fs from 'node:fs';
import path from 'node:path';

async function openDriver(dbPath) {
  try {
    const { DatabaseSync } = await import('node:sqlite');
    return { db: new DatabaseSync(dbPath), driver: 'node:sqlite' };
  } catch (err) {
    if (err && err.code !== 'ERR_UNKNOWN_BUILTIN_MODULE' && !/sqlite/i.test(String(err.message))) throw err;
    const mod = await import('better-sqlite3');
    const Database = mod.default || mod;
    return { db: new Database(dbPath), driver: 'better-sqlite3' };
  }
}

const SCHEMA = `
CREATE TABLE IF NOT EXISTS teams (
  team_id     TEXT PRIMARY KEY,
  auth_hash   TEXT NOT NULL,          -- SHA-256(auth), hex
  seq         INTEGER NOT NULL DEFAULT 0,
  created_at  INTEGER NOT NULL,
  last_active INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS records (
  team_id    TEXT NOT NULL REFERENCES teams(team_id) ON DELETE CASCADE,
  record_id  TEXT NOT NULL,
  seq        INTEGER NOT NULL,
  data       TEXT,                    -- base64, NULL bei Löschvermerk
  deleted    INTEGER NOT NULL DEFAULT 0,
  updated_at INTEGER NOT NULL,
  PRIMARY KEY (team_id, record_id)
);
CREATE INDEX IF NOT EXISTS records_team_seq ON records(team_id, seq);
CREATE INDEX IF NOT EXISTS teams_last_active ON teams(last_active);
`;

export async function openDb(dbPath = './data/relay.sqlite') {
  if (dbPath !== ':memory:') fs.mkdirSync(path.dirname(path.resolve(dbPath)), { recursive: true });
  const { db, driver } = await openDriver(dbPath);
  if (dbPath !== ':memory:') db.exec('PRAGMA journal_mode = WAL;');
  db.exec('PRAGMA foreign_keys = ON; PRAGMA synchronous = NORMAL;');
  db.exec(SCHEMA);

  const st = {
    getTeam: db.prepare('SELECT team_id, auth_hash, seq, last_active FROM teams WHERE team_id = ?'),
    insertTeam: db.prepare('INSERT INTO teams (team_id, auth_hash, seq, created_at, last_active) VALUES (?, ?, 0, ?, ?)'),
    touch: db.prepare('UPDATE teams SET last_active = ? WHERE team_id = ?'),
    bumpSeq: db.prepare('UPDATE teams SET seq = seq + 1, last_active = ? WHERE team_id = ?'),
    readSeq: db.prepare('SELECT seq FROM teams WHERE team_id = ?'),
    upsert: db.prepare(`INSERT INTO records (team_id, record_id, seq, data, deleted, updated_at)
      VALUES (?, ?, ?, ?, ?, ?)
      ON CONFLICT(team_id, record_id) DO UPDATE SET
        seq = excluded.seq, data = excluded.data, deleted = excluded.deleted, updated_at = excluded.updated_at`),
    changes: db.prepare(`SELECT record_id, seq, data, deleted FROM records
      WHERE team_id = ? AND seq > ? ORDER BY seq ASC LIMIT ?`),
    setAuth: db.prepare('UPDATE teams SET auth_hash = ?, last_active = ? WHERE team_id = ?'),
    delRecords: db.prepare('DELETE FROM records WHERE team_id = ?'),
    delTeam: db.prepare('DELETE FROM teams WHERE team_id = ?'),
    staleTeams: db.prepare('SELECT team_id FROM teams WHERE last_active < ?'),
  };

  function tx(fn) {
    db.exec('BEGIN IMMEDIATE');
    try {
      const r = fn();
      db.exec('COMMIT');
      return r;
    } catch (e) {
      try { db.exec('ROLLBACK'); } catch { /* ignorieren */ }
      throw e;
    }
  }

  const now = () => Date.now();

  return {
    driver,
    getTeam(teamId) {
      return st.getTeam.get(teamId) || null;
    },
    /** @returns {boolean} false, wenn das Team schon existiert */
    createTeam(teamId, authHashHex) {
      return tx(() => {
        if (st.getTeam.get(teamId)) return false;
        const t = now();
        st.insertTeam.run(teamId, authHashHex, t, t);
        return true;
      });
    },
    touch(teamId) {
      st.touch.run(now(), teamId);
    },
    /** Neueste Fassung ablegen (data = base64) oder Löschvermerk (data = null). Gibt neue seq zurück. */
    putRecord(teamId, recordId, data) {
      return tx(() => {
        const t = now();
        st.bumpSeq.run(t, teamId);
        const seq = Number(st.readSeq.get(teamId).seq);
        st.upsert.run(teamId, recordId, seq, data, data === null ? 1 : 0, t);
        return seq;
      });
    },
    changes(teamId, since, limit) {
      const rows = st.changes.all(teamId, since, limit);
      const latest = Number(st.readSeq.get(teamId).seq);
      return {
        changes: rows.map((r) => ({
          recordId: r.record_id,
          seq: Number(r.seq),
          data: r.data ?? null,
          deleted: Number(r.deleted) === 1,
        })),
        latest,
      };
    },
    rotate(teamId, authHashHex) {
      st.setAuth.run(authHashHex, now(), teamId);
    },
    deleteTeam(teamId) {
      tx(() => {
        st.delRecords.run(teamId);
        st.delTeam.run(teamId);
      });
    },
    /** Löscht Teams, die länger als maxAgeMs inaktiv sind. Gibt Anzahl zurück. */
    cleanup(maxAgeMs, at = now()) {
      const stale = st.staleTeams.all(at - maxAgeMs);
      for (const { team_id } of stale) this.deleteTeam(team_id);
      return stale.length;
    },
    close() {
      db.close();
    },
  };
}
