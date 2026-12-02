package com.e472d4wgb2.ordo.sync

import com.e472d4wgb2.ordo.data.Page

/**
 * Gemeinsame Schnittstelle aller Speicherorte (iCloud über CloudKit Web Services, Google Drive, später OneDrive …).
 * Ablauf wie bei CloudKit: Bereiche auflisten → Änderungen seit einer Marke holen → eigene Änderungen hochladen.
 */
interface SyncBackend {
    suspend fun listZones(): List<CloudKitClient.Zone>
    suspend fun fetchChanges(zoneRef: CloudKitClient.Zone, syncToken: String?): CloudKitClient.Changes
    suspend fun upload(zoneRef: CloudKitClient.Zone, pages: List<Page>, deletions: List<String>)
}

/** Gewählter Speicherort; der Wert wird gespeichert und nie übersetzt. */
object Storage {
    const val ICLOUD = "icloud"
    const val GDRIVE = "gdrive"
}
