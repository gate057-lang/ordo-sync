# Ordo – iCloud-Datenformat (verbindlich für Apple und Android)

Alle Geräte synchronisieren über die **private CloudKit-Datenbank** des Containers
`iCloud.com.e472d4wgb2.ordo`, Zone **`Ordo`**.

- Apple-Apps: `CKSyncEngine` (`Ordo/App/CloudSync.swift`)
- Android: CloudKit Web Services (REST), Anmeldung mit Apple-ID (`ckWebAuthToken`)
- Umgebung: Xcode-/Entwickler-Builds nutzen **development**, TestFlight und Android-Release nutzen **production**.

## Datensatztyp `Page`

`recordName` = `uid` der Seite (UUID-String).

| Feld          | CloudKit-Typ | Inhalt |
|---------------|--------------|--------|
| `title`       | String       | Titel |
| `icon`        | String       | Emoji |
| `kind`        | String       | `document` oder `database` |
| `parentID`    | String       | `uid` der Elternseite, leer = oberste Ebene |
| `space`       | String       | `Persönlich` oder `Projekte` |
| `sortIndex`   | Double       | Reihenfolge |
| `isFavorite`  | Int64        | 0/1 |
| `isLocked`    | Int64        | 0/1 (Seite zusätzlich biometrisch geschützt) |
| `isFullWidth` | Int64        | 0/1 |
| `coverIndex`  | Int64        | -1 = kein Cover, sonst 0–6 |
| `createdAt`   | Date/Time    | |
| `updatedAt`   | Date/Time    | Letzte Änderung – bei Konflikten gewinnt der neuere Stand |
| `trashedAt`   | Date/Time    | gesetzt = im Papierkorb |
| `content`     | String       | JSON, siehe unten |
| `contentVersion` | Int64     | aktuell `1` |

Endgültig gelöschte Seiten werden als CloudKit-Datensatz gelöscht.

## `content` (JSON, Datumswerte ISO 8601)

**Dokument** (`kind = document`):

```json
{ "blocks": [ { "id": "…", "type": "todo", "text": "…", "checked": false, "isOpen": false, "detail": "" } ] }
```

`type`: `text`, `heading1`, `heading2`, `heading3`, `todo`, `bullet`, `numbered`, `quote`, `callout`
(`detail` = Emoji), `code`, `divider`, `toggle` (`detail` = aufgeklappter Inhalt).

**Datenbank** (`kind = database`):

```json
{
  "fields": [ { "id": "…", "name": "Status", "type": "select",
                "options": [ { "id": "…", "name": "Offen", "color": "gray" } ] } ],
  "rows":   [ { "id": "…", "values": { "<fieldID>": "<Wert>" }, "notes": "", "created": "2026-11-28T20:00:00Z" } ],
  "view": "board", "groupFieldID": null, "dateFieldID": null, "summary": ""
}
```

Feldtypen: `text`, `number`, `select` (Wert = Options-ID), `date` (`yyyy-MM-dd`), `checkbox` (`"1"`/`"0"`),
`url`, `rating` (`"1"`–`"5"`). Das erste Feld ist immer der Titel. Ein Eintrag gilt als erledigt, wenn das
Gruppierungsfeld (erstes Auswahlfeld) auf der letzten Option steht, sonst wenn die erste Checkbox `"1"` ist.
