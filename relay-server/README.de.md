# Ordo-Team-Relay

Kleiner Austauschdienst für Ordo-Teams über Cloud-Grenzen hinweg (iCloud, Google Drive, später OneDrive).
Vorgabe: [`docs/TEAM-RELAY.md`](../../docs/TEAM-RELAY.md).

Der Vermittler speichert ausschließlich **Ende-zu-Ende-verschlüsselte** Datensätze. Er kennt weder den
Team-Schlüssel noch Inhalte, Titel oder Namen – nur `SHA-256(auth)` als Zugangsnachweis.

## Technik

- Node.js ≥ 20 (ESM), nur `node:http`, keine Frameworks.
- SQLite über das eingebaute `node:sqlite` (Node ≥ 22.5). Auf älterem Node wird automatisch
  `better-sqlite3` (optionale Abhängigkeit) verwendet.
- Lauscht nur auf `127.0.0.1` – davor sitzt der Cloudflare-Tunnel bzw. nginx.

## Starten

```bash
npm ci --omit=dev        # nur nötig, falls better-sqlite3 gebraucht wird
npm start                # = node src/server.js
```

| Variable     | Standard               | Bedeutung                                              |
|--------------|------------------------|--------------------------------------------------------|
| `PORT`       | `4300`                 | Port auf 127.0.0.1 (Dev: 4301)                         |
| `DB_PATH`    | `./data/relay.sqlite`  | SQLite-Datei (Ordner wird angelegt)                    |
| `RATE_LIMIT` | `120`                  | Anfragen je Minute und IP, danach `429`                |
| `TRUST_PROXY`| `1`                    | IP aus `CF-Connecting-IP` / `X-Real-IP` / `X-Forwarded-For` lesen (`0` = Socket-Adresse) |

## Schnittstelle

Alle Antworten sind JSON. Anfragen mit Inhalt brauchen `Content-Type: application/json`.
Geschützte Endpunkte verlangen `Authorization: Bearer <auth>` mit
`auth = base64url(HMAC-SHA256(schlüssel, "ordo-relay-auth:" + teamId))`; geprüft wird
`SHA-256(auth) == authHash` (zeitkonstanter Vergleich).

| Methode | Pfad | Inhalt | Antwort |
|---|---|---|---|
| GET    | `/health` | – | `{ok:true}` |
| POST   | `/v1/teams` | `{teamId, authHash}` | `201 {ok:true}`, `409` wenn vorhanden |
| PUT    | `/v1/teams/{teamId}/records/{recordId}` | `{data}` (base64) | `{seq}` |
| GET    | `/v1/teams/{teamId}/changes?since=<seq>&limit=500` | – | `{changes:[{recordId, seq, data, deleted}], latest}` |
| DELETE | `/v1/teams/{teamId}/records/{recordId}` | – | `{seq}` (Löschvermerk) |
| POST   | `/v1/teams/{teamId}/rotate` | `{authHash}` (neu) | `{ok:true}` |
| DELETE | `/v1/teams/{teamId}` | – | `{ok:true}` (alles gelöscht) |

Regeln:

- `teamId`, `recordId`: `[A-Za-z0-9_\-:]{1,100}`, sonst `400`.
- `authHash`: SHA-256 als Hex (64 Zeichen) **oder** base64/base64url (32 Byte); intern als Hex gespeichert.
- `seq` steigt je Team streng monoton. Je `recordId` wird nur der neueste Stand gehalten (Upsert);
  ein Löschvermerk behält `recordId`, `seq` und `deleted = true` mit `data = null`.
- `changes` liefert aufsteigend nach `seq`, höchstens `limit` (1–500, Standard 500) Einträge.
  `latest` ist die aktuelle Folgenummer des Teams – ist die letzte gelieferte `seq` kleiner, weiter mit `since=<letzte seq>`.
- Grenze: 2 MB je Datensatz (base64-dekodiert), sonst `413`.
- Fehler: `{error:"<code>"}` mit `400`, `401`, `404` (Team unbekannt), `405`, `409`, `413`, `415`, `429` (mit `Retry-After`).

## Datenschutz und Betrieb

- Protokoll: eine Zeile je Anfrage – Methode, Pfadmuster (ohne IDs), Status, Dauer. Keine Inhalte, keine Schlüssel.
- Teams ohne Aktivität seit 365 Tagen werden beim Start und danach alle 24 Stunden gelöscht.
- Ratenbegrenzung im Speicher je IP (Standard 120 Anfragen/Minute).

## Tests

```bash
node --test test/
```

Die Tests laufen gegen eine In-Memory-Datenbank und prüfen alle Endpunkte von Ende zu Ende über echtes HTTP.
Verbietet die Umgebung das Öffnen eines Ports (z. B. Sandbox), läuft dasselbe HTTP über ein
In-Prozess-Socketpaar.

## Ausrollen

```bash
./deploy.sh        # Prod: ordo-relay, Port 4300
./deploy.sh dev    # Dev:  ordo-relay-dev, Port 4301
```

`deploy.sh` prüft zuerst `apt-get update -qq && apt list --upgradable` auf dem VPS und **bricht ab**, wenn
Updates ausstehen. Danach: Tests, `rsync` nach `/opt/ordo-relay`, `npm ci --omit=dev`, `pm2 startOrReload`,
Gesundheitsprüfung. nginx-Beispiel: `nginx-relay.conf` (bei Cloudflare-Tunnel direkt auf `http://127.0.0.1:4300`).
