# Ordo-Teams über Cloud-Grenzen – Vermittler („Relay“)

Entscheidung Markus 03.12.2026: Teams sollen unabhängig vom Speicherort funktionieren (iCloud, Google Drive, später OneDrive;
Apple, Android, Windows). Dafür ein kleiner Austauschdienst auf dem vorhandenen VPS – keine Zusatzkosten.

## Grundsätze
- **Ende-zu-Ende verschlüsselt:** Jedes Team hat einen zufälligen Schlüssel (32 Byte). Er steht nur im Einladungslink
  (nach dem `#`, wird nie an einen Server geschickt) und auf den Geräten der Mitglieder. Der Vermittler speichert nur
  verschlüsselte Datensätze (AES-256-GCM) und kann keine Inhalte, Titel oder Namen lesen.
- **Jede Person behält alles in ihrer eigenen Cloud:** Team-Seiten sind normale Seiten in Ordo und werden wie alle anderen
  im eigenen Speicher (iCloud bzw. Google Drive) abgelegt. Der Vermittler ist nur die Brücke zwischen den Mitgliedern.
- **Gleiches Verhalten auf allen Systemen**, ein gemeinsames Format (dieses Dokument ist die Vorgabe).

## Einladungslink
`https://ordo.moducura.de/t/<teamId>#<schlüssel-base64url>.<teamname-url-kodiert>`
- `teamId`: 16 Byte zufällig, base64url. Öffnet die App (Universal Link / App Link / ordo://) oder zeigt die Download-Seite.
- Zugangsnachweis gegenüber dem Server: `auth = base64url(HMAC-SHA256(schlüssel, "ordo-relay-auth:" + teamId))`.
  Der Server speichert nur `SHA-256(auth)`.

## Server (relay.ordo.moducura.de, Node.js + SQLite, Docker/PM2 auf dem Haupt-VPS)
| Methode | Pfad | Zweck |
|---|---|---|
| POST | `/v1/teams` | Team anlegen: `{teamId, authHash}` |
| PUT | `/v1/teams/{teamId}/records/{recordId}` | verschlüsselten Datensatz ablegen (Header `Authorization: Bearer <auth>`), Antwort `{seq}` |
| GET | `/v1/teams/{teamId}/changes?since=<seq>` | alle Datensätze mit höherer Folgenummer: `[{recordId, seq, data, deleted}]` |
| DELETE | `/v1/teams/{teamId}/records/{recordId}` | Löschvermerk |
| POST | `/v1/teams/{teamId}/rotate` | neuer Schlüssel (nach „Mitglied entfernen“): `{authHash}` – nur mit aktuellem auth |
| DELETE | `/v1/teams/{teamId}` | Team auflösen (alle Daten weg) |

- `recordId` = `p:<seiten-uid>` (Seite) oder `m:<mitglieds-id>` (Mitglied). Je recordId nur der neueste Stand.
- `data` = base64(nonce 12 Byte ‖ AES-256-GCM(schlüssel, Klartext-JSON)).
- Grenzen: 2 MB je Datensatz, Ratenbegrenzung je IP, Protokoll ohne Inhalte, Löschung inaktiver Teams nach 12 Monaten.

## Klartext (nur auf den Geräten)
- Seite: genau das Seitenformat aus docs/MULTICLOUD.md (Felder der Android-Klasse `Page`, Zeiten in ms).
- Mitglied: `{ "id", "name", "platform": "ios|macos|android|windows", "storage": "icloud|gdrive", "joinedAt", "role": "owner|member" }`.

## Team in der App
- Team = oberste Seite mit `space = "Team"` (wie bisher). Zusätzlich ein unsichtbarer Block `relay` in der Team-Seite mit
  `teamId` und Schlüssel – so kennen alle eigenen Geräte das Team über den eigenen Speicher.
- Alle Unterseiten eines Team-Stamms gehören zum Team und werden zusätzlich über den Vermittler abgeglichen
  (Konflikte wie überall: neuerer `updatedAt` gewinnt).
- Mitglied entfernen = neuer Schlüssel + neuer Link für die übrigen Mitglieder (der alte Link gilt nicht mehr).
- Bestehende iCloud-Teams (CKShare) bleiben nutzbar; neue Teams entstehen über den Vermittler.
