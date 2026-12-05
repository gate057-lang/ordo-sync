# Ordo – Cloud-Auswahl und Veröffentlichung (Plan)

Stand: 28.11.2026 · Entscheidungen von Markus:

- Anbieter: **iCloud** (Standard), **Google Drive**, **Microsoft OneDrive**, **Dropbox** (Box gestrichen am 28.11.2026)
- **Eine Cloud pro Arbeitsbereich** – alle Geräte nutzen dieselbe; Wechsel mit Umzug der Daten
- Veröffentlichung geplant: **Apple App Store** (iPhone, iPad, Mac) und **Google Play Store**

**Entscheidung 28.11.2026:** Ordo geht in den Verkauf und bleibt **neutral**. Jede Nutzerin, jeder Nutzer verbindet
in der App das **eigene** Cloud-Konto; Ordo und ModuCura sehen keine Nutzerdaten. Die einmaligen
Entwickler-Registrierungen (OAuth-Apps) laufen deshalb auf **Firmenkonten von ModuCura** mit neutraler
Support-Adresse – nicht auf private Konten. Die bisherige Google-Einrichtung (privates Konto) ist nur zum Testen
und wird vor dem Verkauf auf ein ModuCura-Konto umgezogen.

### Anforderungen von Markus (28.11.2026)

- In den Einstellungen ein **Auswahlmenü „Speicherort“**; nach der Auswahl erscheint das passende Anmeldeformular.
- **Öffentliche Clouds:** iCloud, Google Drive, Microsoft OneDrive / SharePoint, Dropbox, **Box (wieder aufgenommen)**,
  weitere nach Bedarf (z. B. pCloud, MEGA, IONOS HiDrive, Magenta Cloud über WebDAV).
- **Eigene Server von Firmen:** NAS und Firmenserver ohne Umweg über eine fremde Cloud:
  - **WebDAV** (Nextcloud, ownCloud, Synology, QNAP, IONOS, Telekom MagentaCLOUD, Windows-Server/IIS) – Adresse, Benutzer, Passwort bzw. App-Passwort
  - **S3-kompatibler Speicher** (MinIO, Synology C2, Wasabi, AWS, IONOS S3) – Endpunkt, Bucket, Zugangsschlüssel
  - **SharePoint/OneDrive for Business** im eigenen Microsoft-365-Mandanten der Firma (Exchange-Umgebungen)
- Zugangsdaten bleiben verschlüsselt auf dem Gerät (Schlüsselbund / Android Keystore).
- **Keine Kosten für ModuCura:** Daten liegen immer im Speicher der Kundin bzw. des Kunden. Auch iCloud belastet den
  iCloud-Speicher der Nutzer, nicht den Entwickler.

### Einladungslinks (Anforderung 28.11.2026)

- Ein **Projekt oder Ordner** (Seite mit Unterseiten bzw. Datenbank) per **Einladungslink** teilen.
- Eingeladene sehen in ihrer eigenen App **nur dieses Projekt** und können Einträge anlegen, bearbeiten, abhaken/abzeichnen.
- Link öffnet die App direkt; ist sie nicht installiert, zeigt eine **Einladungsseite** die passenden Downloads
  (App Store / Play bzw. APK). Nach Installation und Anmeldung wird das Projekt **automatisch** übernommen.

Geplante Umsetzung:

| Baustein | Lösung |
|---|---|
| Gemeinsamer Speicher | Freigabe im Speicher der einladenden Person: iCloud über `CKShare` (geteilte Zone), Google Drive/OneDrive/Dropbox/Box/Nextcloud über die Ordnerfreigabe des Anbieters. Daten liegen weiter nur beim Kunden. |
| Einladungsseite | Statische Seite unter eigener Domain (z. B. `https://ordo.moducura.de/i/<Code>`), ohne Datenbank, keine Nutzerdaten |
| App direkt öffnen | Universal Links (Apple) bzw. App Links (Android) auf diese Domain |
| Nach Installation übernehmen | Einladungsseite legt den Code in die Zwischenablage; Ordo fragt beim ersten Start, ob die Einladung übernommen werden soll (alternativ Code eintippen / QR-Code scannen) |
| Rechte | Lesen oder Bearbeiten, jederzeit widerrufbar; „abgezeichnet von“ mit Name und Zeitstempel je Eintrag |

### Entscheidung 02.12.2026: Teams ohne Apple, kein eigener Server

- **Kein eigener Ordo-Server** (laufende Kosten). Teams ohne Apple-Gerät laufen über die Ordnerfreigabe des
  jeweiligen Anbieters: Ein Team ist ein freigegebener Ordner im Speicher des Besitzers; Mitglieder brauchen nur ein
  kostenloses Konto dieses Anbieters. Rollen über die Anbieterrechte (Bearbeiten / Nur lesen). Ein Team lebt bei genau
  einem Anbieter.
- **Reihenfolge:** zuerst Google Drive (persönlich, dann Teams), danach OneDrive, später Dropbox/WebDAV.
- **Google nur mit Scope `drive.file`** – voller Drive-Zugriff würde eine kostenpflichtige jährliche
  Sicherheitsprüfung (CASA) verlangen. Geteilte Team-Ordner öffnet ein Mitglied einmal über die Google-Dateiauswahl.
- **Format Google Drive (umgesetzt, Android ab 1.11):** Ordner „Ordo“ im Drive-Hauptverzeichnis, je Seite eine Datei
  `<uid>.json` mit genau den Feldern der Android-Klasse `Page` (uid, title, icon, kind, parentID, space, sortIndex,
  isFavorite, isLocked, isFullWidth, coverIndex, createdAt, updatedAt, trashedAt [Millisekunden], content, zoneName,
  zoneOwner). Änderungen über `changes` mit Startmarke, Löschen = Datei in den Drive-Papierkorb. Keine Löschvermerk-Dateien.
  Die Apple-Apps schreiben und lesen dasselbe Format.

## Architektur

Eine gemeinsame Sync-Schnittstelle in beiden Code-Basen:

| Apple (Swift) | Android (Kotlin) | Aufgabe |
|---|---|---|
| `protocol SyncBackend` | `interface SyncBackend` | `syncNow()`, `deleted(uid)`, Status |
| `CloudSync` (CKSyncEngine) | `CloudKitClient` | iCloud – besteht bereits |
| `FileCloudSync` | `FileCloudSync` | Dateibasierter Abgleich für alle anderen Anbieter |
| `CloudProvider` je Anbieter | `CloudProvider` je Anbieter | Auflisten, Laden, Hochladen, Löschen über die REST-API |

Anmeldung bei allen Dateiclouds per **OAuth 2.0 mit PKCE** (Apple: `ASWebAuthenticationSession`,
Android: Custom Tabs). Tokens liegen im Schlüsselbund bzw. verschlüsselt auf dem Gerät – nie auf einem Server.

## Dateiformat in den Dateiclouds

Ordner **`Ordo`** im App-Bereich des Anbieters:

```
Ordo/
  pages/<uid>.json        eine Datei pro Seite – Felder wie der CloudKit-Datensatz in docs/SYNC.md
  deleted/<uid>.json      Löschvermerk { "uid": "…", "deletedAt": "ISO-8601" }
  ordo.json               { "format": 1, "created": "…" }
```

Abgleich: Ordner auflisten → Dateien mit geändertem Stand (ETag/rev) laden → Konflikte nach `updatedAt`
(neuerer Stand gewinnt) → eigene geänderte Seiten hochladen → Löschvermerke anwenden.
Wo vorhanden, Änderungslisten der Anbieter nutzen (Drive `changes`, OneDrive `delta`, Dropbox `list_folder/continue`).

| Anbieter | Bereich | API |
|---|---|---|
| Google Drive | Ordner „Ordo“, Scope `drive.file` | Drive API v3 |
| OneDrive | App-Ordner (`special/approot`), Scope `Files.ReadWrite.AppFolder` | Microsoft Graph |
| Dropbox | App-Ordner `Apps/Ordo` | Dropbox API v2 |

## Registrierte OAuth-Apps

| Anbieter | Stand | Daten |
|---|---|---|
| Google | ✓ eingerichtet 28.11.2026 im Projekt „Sonnenuntergang“ (`gen-lang-client-0140342125`), App-Name „Ordo“, Status **„In Produktion“ seit 02.12.2026** (Bereiche drive.file, openid, userinfo.email – alle nicht vertraulich, daher ohne Google-Prüfung; Startseite ordo.moducura.de, Datenschutz /en/privacy.html, Domain moducura.de; kein Logo, sonst Prüfpflicht), Drive-API aktiv | iOS/macOS-Client: `676840351597-4o7d5ldhtli2e956gfuo2p0p23mllp1j.apps.googleusercontent.com` (Redirect `com.googleusercontent.apps.676840351597-4o7d5ldhtli2e956gfuo2p0p23mllp1j:/oauth2redirect`) · Android-Client: `676840351597-b5g078u3kae93bovtlu21a72065020k9.apps.googleusercontent.com` (Paket `com.e472d4wgb2.ordo`, SHA-1 der Debug-Signatur dieses Macs, eigenes URI-Schema aktiviert) |
| Microsoft | offen – Anmeldung bei Entra nötig | |
| Dropbox | offen – Anmeldung nötig | |

Hinweis Google: Für die Veröffentlichung unter „Datenzugriff“ den Scope `drive.file` eintragen und die App prüfen lassen.
Wechselt die Android-Signatur (Play-Upload-Schlüssel), braucht es einen zweiten Android-Client mit dem neuen SHA-1.

## Einmalig nötig (Konten von Markus)

1. Google Cloud Console: Projekt „Ordo“, OAuth-Client für iOS/macOS und Android, Zustimmungsbildschirm
2. Microsoft Entra: App-Registrierung (persönliche und Geschäftskonten), Weiterleitungs-URIs
3. Dropbox App Console: App mit Zugriff „App folder“

Für die Veröffentlichung zusätzlich: Prüfung des OAuth-Zustimmungsbildschirms bei Google.

## Veröffentlichung

- Neutraler Store-Name (z. B. „Ordo – Notizen & Projekte“), Datenschutzerklärung und Impressum (ModuCura)
- Datenschutzangaben in App Store Connect und Google Play: keine Datenerhebung durch den Entwickler,
  Daten liegen ausschließlich in der vom Nutzer gewählten Cloud
- Android für Play: eigener Upload-Schlüssel statt Debug-Signatur, App Bundle (AAB), Update über Play statt GitHub
- iCloud für Android läuft über die CloudKit-Web-Schnittstelle (Produktionsumgebung, eigener Token)

## Reihenfolge

1. Sync-Schnittstelle + dateibasierter Abgleich (Apple + Android), Einrichtungsassistent „Cloud wählen“, Umzug
2. Anbieter nacheinander anbinden: Dropbox → OneDrive → Google Drive
3. TestFlight + Produktionsumgebung CloudKit
4. Store-Vorbereitung (Name, Texte, Screenshots, Datenschutz)
