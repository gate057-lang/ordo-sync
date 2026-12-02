package com.e472d4wgb2.ordo.data

import android.content.Context
import com.e472d4wgb2.ordo.R
import com.e472d4wgb2.ordo.sync.CloudKitClient
import com.e472d4wgb2.ordo.sync.DriveClient
import com.e472d4wgb2.ordo.sync.GoogleAuth
import com.e472d4wgb2.ordo.sync.Storage
import com.e472d4wgb2.ordo.sync.SyncBackend
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.io.File

/** Lokaler Speicher (JSON-Datei) + Abgleich mit iCloud. */
class Repository private constructor(private val context: Context) {

    @Serializable
    data class Store(
        val pages: List<Page> = emptyList(),
        val dirty: Set<String> = emptySet(),
        val deleted: Set<String> = emptySet(),
        val syncToken: String? = null,
        /** Sync-Marken je Bereich („owner/zone“). */
        val zoneTokens: Map<String, String> = emptyMap(),
        val lastSync: Long? = null,
    )

    enum class SyncState { Idle, Syncing, NeedsSignIn, Error }

    private val file = File(context.filesDir, "ordo-store.json")
    private val prefs = context.getSharedPreferences("ordo", Context.MODE_PRIVATE)
    private val mutex = Mutex()

    // Vorlagennamen für nicht lesbare Datenbankinhalte in der Gerätesprache (siehe Page.database).
    init { DatabaseTemplate.fallback = DatabaseTemplate.from(context) }

    private val _store = MutableStateFlow(load())
    val store: StateFlow<Store> = _store.asStateFlow()

    private val _state = MutableStateFlow(SyncState.Idle)
    val state: StateFlow<SyncState> = _state.asStateFlow()
    val lastError = MutableStateFlow<String?>(null)
    var signInUrl: String? = null
        private set

    /** iCloud-Umgebung: „production“ (wie App Store/TestFlight), für Tests „development“ (Xcode-Builds). */
    var environment: String
        get() = prefs.getString("environment", "production") ?: "production"
        set(v) { prefs.edit().putString("environment", v).apply(); prepareEnvironment() }

    /**
     * Wechsel der iCloud-Umgebung: Inhalte bleiben auf dem Gerät und werden in die neue Umgebung hochgeladen, die
     * Sync-Marken beginnen neu. Fremde Projekte werden lokal entfernt; ist man in der neuen Umgebung eingeladen, kommen
     * sie von dort wieder. Eigene geteilte Projekte bleiben in ihrem Bereich – gibt es ihn in der neuen Umgebung nicht,
     * holt [sync] sie in den eigenen Bereich zurück.
     *
     * Erster Start mit dieser Prüfung (ohne „lastSyncEnvironment“): Bis 1.6 galt die ausdrücklich gewählte Umgebung,
     * ohne Wahl „development“ (damaliger Standard). Wer schon synchronisiert und nichts gewählt hatte, war also in
     * „development“; wer „production“ gewählt hatte, bleibt ohne Umbau dort.
     */
    private fun prepareEnvironment() {
        val s = _store.value
        val bisher = prefs.getString("lastSyncEnvironment", null)
            ?: prefs.getString("environment", null)
            ?: if (s.syncToken != null || s.zoneTokens.isNotEmpty() || prefs.contains("ckWebAuthToken_development")) "development" else environment
        prefs.edit().putString("lastSyncEnvironment", environment).apply()
        if (bisher == environment) return
        val eigene = s.pages.filterNot { it.isSharedWithMe }
        _store.value = s.copy(pages = eigene, dirty = eigene.map { it.uid }.toSet(), deleted = emptySet(),
            syncToken = null, zoneTokens = emptyMap(), lastSync = null)
        persist()
    }

    init { prepareEnvironment() }

    var webAuthToken: String?
        get() = prefs.getString("ckWebAuthToken_$environment", null)
        set(v) { prefs.edit().putString("ckWebAuthToken_$environment", v).apply() }

    /** Gewählter Speicherort (siehe [Storage]); Standard iCloud. */
    val storage: String get() = prefs.getString("storage", Storage.ICLOUD) ?: Storage.ICLOUD
    val google = GoogleAuth(context)
    private val drive = DriveClient(context, google)

    val isSignedIn get() = if (storage == Storage.GDRIVE) google.isSignedIn else webAuthToken != null

    /**
     * Speicherort wechseln (Umzug): Eigene Inhalte bleiben auf dem Gerät und werden beim nächsten Abgleich vollständig
     * in den neuen Speicher hochgeladen; eigene geteilte Projekte kommen in den eigenen Bereich, fremde Projekte werden
     * lokal entfernt (sie gehören zum alten Speicher). Sync-Marken beginnen neu.
     */
    private fun switchStorage(to: String) {
        if (to == storage) return
        prefs.edit().putString("storage", to).apply()
        val s = _store.value
        val eigene = s.pages.filterNot { it.isSharedWithMe }.map { if (it.zoneName != "Ordo") it.copy(zoneName = "Ordo") else it }
        _store.value = s.copy(pages = eigene, dirty = eigene.map { it.uid }.toSet(), deleted = emptySet(),
            syncToken = null, zoneTokens = emptyMap(), lastSync = null)
        persist()
    }

    /** Google-Anmeldung im Browser starten. */
    fun googleSignInUrl(): String = google.authorizationUrl()

    /** Rücksprung von Google: anmelden und auf Google Drive umziehen. */
    suspend fun completeGoogleSignIn(uri: android.net.Uri): Boolean = try {
        google.complete(uri)
        drive.reset()
        switchStorage(Storage.GDRIVE)
        lastError.value = null
        _state.value = SyncState.Idle
        sync()
    } catch (e: Exception) {
        lastError.value = e.message ?: e.javaClass.simpleName
        false
    }

    /** Zurück zu iCloud (Anmeldung mit Apple-ID folgt im Anmeldebildschirm). */
    fun useICloud() {
        switchStorage(Storage.ICLOUD)
        _state.value = if (webAuthToken != null) SyncState.Idle else SyncState.NeedsSignIn
    }

    private fun load(): Store = runCatching { OrdoJson.decodeFromString(Store.serializer(), file.readText()) }.getOrDefault(Store())

    private fun persist() {
        val tmp = File(file.parentFile, "ordo-store.tmp")
        tmp.writeText(OrdoJson.encodeToString(Store.serializer(), _store.value))
        tmp.renameTo(file)
        WidgetBridge.refresh(context)
    }

    // ---- Lokale Änderungen ----

    val pages: List<Page> get() = _store.value.pages
    fun page(uid: String): Page? = pages.firstOrNull { it.uid == uid }

    fun save(page: Page) {
        val s = _store.value
        val list = if (s.pages.any { it.uid == page.uid }) s.pages.map { if (it.uid == page.uid) page else it } else s.pages + page
        _store.value = s.copy(pages = list, dirty = s.dirty + page.uid)
        persist()
    }

    fun deleteForever(uid: String) {
        val ids = mutableSetOf(uid)
        fun collect(id: String) { pages.filter { it.parentID == id }.forEach { ids += it.uid; collect(it.uid) } }
        collect(uid)
        val s = _store.value
        val keys = s.pages.filter { it.uid in ids }.map { "${it.zoneKey}|${it.uid}" }
        _store.value = s.copy(pages = s.pages.filterNot { it.uid in ids }, dirty = s.dirty - ids, deleted = s.deleted + keys)
        persist()
    }

    fun trash(uid: String) {
        val now = System.currentTimeMillis()
        fun mark(id: String) {
            page(id)?.let { save(it.copy(trashedAt = now, isFavorite = false, updatedAt = now)) }
            pages.filter { it.parentID == id }.forEach { mark(it.uid) }
        }
        mark(uid)
    }

    fun inbox(): Page {
        // Feste Kennung „ordo-inbox“ (sprachunabhängig, gleich wie in der Apple-App); ältere Eingänge über den Titel.
        pages.firstOrNull { it.uid == INBOX_UID && it.trashedAt == null }?.let { return it }
        pages.firstOrNull { it.title in INBOX_TITLES && it.trashedAt == null }?.let { return it }
        val p = Page(uid = INBOX_UID, title = context.getString(R.string.inbox_title), icon = "📥", sortIndex = -1.0)
            .withBlocks(listOf(Block(type = BlockType.CALLOUT, text = context.getString(R.string.inbox_callout), detail = "📥")))
        save(p)
        return p
    }

    fun addQuickNote(text: String, asTask: Boolean) {
        val i = inbox()
        save(i.withBlocks(i.blocks + Block(type = if (asTask) BlockType.TODO else BlockType.BULLET, text = text)))
    }

    // ---- Abgleich ----

    fun client(): CloudKitClient = CloudKitClient(context, environment, webAuthToken).also { c -> c.onTokenChanged = { webAuthToken = it } }

    fun completeSignIn(token: String) {
        webAuthToken = token
        signInUrl = null
        _state.value = SyncState.Idle
    }

    fun signOut() {
        if (storage == Storage.GDRIVE) { google.signOut(); drive.reset(); _store.value = _store.value.copy(zoneTokens = emptyMap()) }
        webAuthToken = null
        _store.value = _store.value.copy(syncToken = null)
        persist()
        _state.value = SyncState.NeedsSignIn
    }

    /** Lädt fremde Änderungen aller Bereiche, löst Konflikte nach updatedAt und lädt eigene Änderungen hoch. */
    suspend fun sync(): Boolean = mutex.withLock {
        val c: SyncBackend = if (storage == Storage.GDRIVE) {
            if (!google.isSignedIn) { _state.value = SyncState.NeedsSignIn; return false }
            drive
        } else {
            val ck = client()
            if (!ck.hasApiToken) { lastError.value = context.getString(R.string.error_no_api_token, environment); _state.value = SyncState.Error; return false }
            ck
        }
        _state.value = SyncState.Syncing
        try {
            if (c is CloudKitClient && webAuthToken == null) c.currentUser()
            val zones = c.listZones()
            val known = zones.map { it.key }.toSet()
            // Bereiche, aus denen man entfernt wurde oder die beendet wurden: lokale Kopien entfernen.
            run {
                val s = _store.value
                val gone = s.pages.filter { it.isSharedWithMe && it.zoneKey !in known }.map { it.uid }.toSet()
                if (gone.isNotEmpty()) _store.value = s.copy(pages = s.pages.filterNot { it.uid in gone }, dirty = s.dirty - gone)
            }
            // Eigene Freigabe-Bereiche, die es in dieser iCloud-Umgebung nicht gibt (z. B. nach einem Wechsel der
            // Umgebung): Projekte zurück in den eigenen Bereich, sonst würden sie nie mehr hochgeladen.
            run {
                val s = _store.value
                val verwaist = s.pages.filter { !it.isSharedWithMe && it.zoneName != "Ordo" && it.zoneKey !in known }.map { it.uid }.toSet()
                if (verwaist.isNotEmpty()) _store.value = s.copy(
                    pages = s.pages.map { if (it.uid in verwaist) it.copy(zoneName = "Ordo") else it }, dirty = s.dirty + verwaist)
            }
            for (zone in zones) {
                var token = _store.value.zoneTokens[zone.key] ?: if (zone.key == "/Ordo") _store.value.syncToken else null
                do {
                    val ch = c.fetchChanges(zone, token)
                    val s = _store.value
                    val map = s.pages.associateBy { it.uid }.toMutableMap()
                    var dirty = s.dirty
                    for (remote in ch.pages) {
                        val local = map[remote.uid]
                        if (local != null && remote.uid == INBOX_UID && remote.uid in dirty && local.zoneKey == remote.zoneKey &&
                            local.createdAt > (s.lastSync ?: 0L)) {
                            // Eingang, den dieses Gerät seit dem letzten Abgleich selbst angelegt hat, trifft auf den
                            // Eingang eines anderen Geräts (gleiche feste Kennung): zusammenführen statt überschreiben.
                            val alle = mergedInbox(remote.blocks, local.blocks)
                            if (alle.size > remote.blocks.size) map[remote.uid] = remote.withBlocks(alle)   // bleibt zum Hochladen markiert
                            else { map[remote.uid] = remote; dirty = dirty - remote.uid }
                            continue
                        }
                        if (local == null || remote.updatedAt >= local.updatedAt || local.zoneKey != remote.zoneKey) {
                            map[remote.uid] = remote
                            dirty = dirty - remote.uid
                        }
                    }
                    ch.deleted.forEach { uid -> if (map[uid]?.zoneKey == zone.key) { map.remove(uid); dirty = dirty - uid } }
                    token = ch.syncToken ?: token
                    _store.value = s.copy(pages = map.values.toList(), dirty = dirty,
                        zoneTokens = if (token != null) s.zoneTokens + (zone.key to token) else s.zoneTokens)
                } while (ch.moreComing)
            }

            val s = _store.value
            val byZone = s.pages.filter { it.uid in s.dirty }.groupBy { it.zoneKey }
            val delByZone = s.deleted.groupBy({ it.substringBefore("|") }, { it.substringAfter("|") })
            for (key in (byZone.keys + delByZone.keys).toSet()) {
                val z = zones.firstOrNull { it.key == key } ?: continue
                c.upload(z, byZone[key].orEmpty(), delByZone[key].orEmpty())
            }
            _store.value = _store.value.copy(dirty = _store.value.dirty - s.dirty, deleted = _store.value.deleted - s.deleted, lastSync = System.currentTimeMillis())
            persist()
            lastError.value = null
            _state.value = SyncState.Idle
            return true
        } catch (e: GoogleAuth.AuthRequired) {
            _state.value = SyncState.NeedsSignIn
        } catch (e: CloudKitClient.AuthRequired) {
            webAuthToken = null
            signInUrl = e.redirectUrl
            _state.value = SyncState.NeedsSignIn
        } catch (e: java.io.IOException) {
            // Kein Netz (Flugmodus, Funkloch, Server nicht erreichbar): verständlicher Hinweis statt technischer Meldung
            lastError.value = context.getString(R.string.sync_offline)
            _state.value = SyncState.Error
        } catch (e: Exception) {
            lastError.value = e.message ?: e.javaClass.simpleName
            _state.value = SyncState.Error
        }
        persist()
        false
    }

    /** Nimmt eine Einladung (Link oder Code) an und lädt das geteilte Projekt. */
    /** Mitglieder und Einladungsadresse eines Teams (bzw. geteilten Projekts). */
    suspend fun teamInfo(p: Page): Result<CloudKitClient.TeamInfo> = runCatching {
        client().teamInfo(CloudKitClient.Zone(p.zoneName, p.zoneOwner))
    }

    suspend fun acceptInvite(input: String): Result<String> = runCatching {
        val url = InviteLink.shareUrl(input) ?: error(context.getString(R.string.error_invalid_invite))
        client().acceptShare(InviteLink.shortGuid(url))
        sync()
        pages.filter { it.isSharedWithMe && (it.parentID == null || pages.none { p -> p.uid == it.parentID }) }
            .maxByOrNull { it.updatedAt }?.uid ?: ""
    }

    /** Fordert die Apple-Anmeldeadresse an. */
    suspend fun requestSignInUrl(): String? {
        webAuthToken = null
        return try {
            CloudKitClient(context, environment, null).currentUser()
            null
        } catch (e: CloudKitClient.AuthRequired) {
            signInUrl = e.redirectUrl
            e.redirectUrl
        } catch (e: Exception) {
            lastError.value = e.message
            null
        }
    }

    companion object {
        const val INBOX_UID = "ordo-inbox"
        val INBOX_TITLES = setOf("Eingang", "Inbox")

        /**
         * Zwei unabhängig entstandene Stände des Eingangs zusammenführen (gleiche Regel wie in der Apple-App):
         * Blöcke des Servers in ihrer Reihenfolge, eigene fehlende Blöcke dahinter, Einleitungs-Hinweis nur einmal.
         */
        fun mergedInbox(remote: List<Block>, local: List<Block>): List<Block> {
            val ids = remote.map { it.id }.toSet()
            fun istHinweis(b: Block) = b.type == BlockType.CALLOUT && b.detail == "📥"
            val hatHinweis = remote.any(::istHinweis)
            return remote + local.filter { it.id !in ids && !(hatHinweis && istHinweis(it)) }
        }
        @Volatile private var instance: Repository? = null
        fun get(context: Context): Repository = instance ?: synchronized(this) {
            instance ?: Repository(context.applicationContext).also { instance = it }
        }
    }
}
