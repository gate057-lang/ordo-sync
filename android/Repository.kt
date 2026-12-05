package com.e472d4wgb2.ordo.data

import android.content.Context
import com.e472d4wgb2.ordo.R
import com.e472d4wgb2.ordo.sync.CloudKitClient
import com.e472d4wgb2.ordo.sync.DriveClient
import com.e472d4wgb2.ordo.sync.GoogleAuth
import com.e472d4wgb2.ordo.sync.RelayClient
import com.e472d4wgb2.ordo.sync.RelayCrypto
import com.e472d4wgb2.ordo.sync.RelayLink
import com.e472d4wgb2.ordo.sync.RelayMember
import com.e472d4wgb2.ordo.sync.RelayTeam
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
        /** Team-Seiten (Vermittler), die noch an den Vermittler gehen: Seiten-uid. */
        val relayDirty: Set<String> = emptySet(),
        /** Gelöschte Team-Seiten: „teamId|uid“. */
        val relayDeleted: Set<String> = emptySet(),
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
        val inTeam = relayTeamOf(page.uid, list) != null
        _store.value = s.copy(pages = list, dirty = s.dirty + page.uid, relayDirty = if (inTeam) s.relayDirty + page.uid else s.relayDirty)
        persist()
    }

    fun deleteForever(uid: String) {
        val ids = mutableSetOf(uid)
        fun collect(id: String) { pages.filter { it.parentID == id }.forEach { ids += it.uid; collect(it.uid) } }
        collect(uid)
        val s = _store.value
        val keys = s.pages.filter { it.uid in ids }.map { "${it.zoneKey}|${it.uid}" }
        val relayKeys = ids.mapNotNull { id -> relayTeamOf(id, s.pages)?.let { "${it.teamId}|$id" } }
        _store.value = s.copy(pages = s.pages.filterNot { it.uid in ids }, dirty = s.dirty - ids, deleted = s.deleted + keys,
            relayDirty = s.relayDirty - ids, relayDeleted = s.relayDeleted + relayKeys)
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
        runCatching { relaySync() }.onFailure { lastRelayError.value = it.message }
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
        if (RelayLink.isTeamLink(input)) return@runCatching joinRelayTeam(input).also { sync() }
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

    // ---- Teams über den Vermittler (docs/TEAM-RELAY.md) ----

    private val relay = RelayClient()
    val lastRelayError = MutableStateFlow<String?>(null)
    private val relayTeamSer = kotlinx.serialization.builtins.ListSerializer(RelayTeam.serializer())
    private val memberSer = kotlinx.serialization.builtins.ListSerializer(RelayMember.serializer())

    /** Teams dieses Geräts (Schlüssel nur lokal). */
    var relayTeams: List<RelayTeam>
        get() = runCatching { OrdoJson.decodeFromString(relayTeamSer, prefs.getString("relayTeams", "[]") ?: "[]") }.getOrDefault(emptyList())
        private set(v) { prefs.edit().putString("relayTeams", OrdoJson.encodeToString(relayTeamSer, v)).apply(); _relayVersion.value++ }
    private val _relayVersion = MutableStateFlow(0)
    /** Ändert sich, wenn Teams oder Mitglieder sich ändern (für die Oberfläche). */
    val relayVersion: StateFlow<Int> = _relayVersion.asStateFlow()

    private fun updateTeam(t: RelayTeam) { relayTeams = relayTeams.map { if (it.teamId == t.teamId) t else it } }

    /** Gehört die Seite (oder einer ihrer Vorfahren) zu einem Vermittler-Team? */
    fun relayTeamOf(uid: String, list: List<Page> = pages): RelayTeam? {
        val teams = relayTeams.associateBy { it.rootUid }
        var cur: String? = uid
        var guard = 0
        while (cur != null && guard++ < 50) {
            teams[cur]?.let { return it }
            cur = list.firstOrNull { it.uid == cur }?.parentID
        }
        return null
    }

    fun relayTeamForRoot(rootUid: String) = relayTeams.firstOrNull { it.rootUid == rootUid }

    fun relayMembers(teamId: String): List<RelayMember> =
        runCatching { OrdoJson.decodeFromString(memberSer, prefs.getString("relayMembers_$teamId", "[]") ?: "[]") }.getOrDefault(emptyList())
            .sortedWith(compareBy({ it.role != "owner" }, { it.name.lowercase() }))

    private fun setMembers(teamId: String, list: List<RelayMember>) {
        prefs.edit().putString("relayMembers_$teamId", OrdoJson.encodeToString(memberSer, list)).apply(); _relayVersion.value++
    }

    private fun myName() = prefs.getString("displayName", null)?.takeIf { it.isNotBlank() } ?: android.os.Build.MODEL
    private fun myPlatform() = if (System.getProperty("os.name").orEmpty().lowercase().contains("win")) "windows" else "android"

    private suspend fun putMember(t: RelayTeam) {
        val m = RelayMember(t.memberId, myName(), myPlatform(), storage, System.currentTimeMillis(), if (t.owner) "owner" else "member")
        relay.put(t.teamId, RelayCrypto.auth(t.key, t.teamId), "m:${t.memberId}", RelayCrypto.encrypt(t.key, OrdoJson.encodeToString(RelayMember.serializer(), m)))
    }

    private suspend fun putPage(t: RelayTeam, p: Page) {
        val plain = OrdoJson.encodeToString(Page.serializer(), p.copy(zoneName = "Ordo", zoneOwner = ""))
        relay.put(t.teamId, RelayCrypto.auth(t.key, t.teamId), "p:${p.uid}", RelayCrypto.encrypt(t.key, plain))
    }

    /** Neues Team: oberste Seite anlegen, beim Vermittler anmelden, sich selbst als Besitzer eintragen. */
    suspend fun createRelayTeam(name: String): RelayTeam = mutex.withLock {
        val root = Page(title = name, icon = "👥", space = Spaces.TEAM).withBlocks(listOf(Block()))
        val t = RelayTeam(RelayCrypto.randomId(16), RelayCrypto.newKey(), name, root.uid, owner = true)
        relay.createTeam(t.teamId, RelayCrypto.auth(t.key, t.teamId))
        relayTeams = relayTeams + t
        val s = _store.value
        _store.value = s.copy(pages = s.pages + root, dirty = s.dirty + root.uid)
        persist()
        putMember(t)
        putPage(t, root)
        t
    }

    /** Einladung zu einem Vermittler-Team annehmen: Seiten holen, sich als Mitglied eintragen. Liefert die Team-Seite. */
    suspend fun joinRelayTeam(link: String): String = mutex.withLock {
        val (teamId, key, name) = RelayLink.parse(link) ?: error(context.getString(R.string.error_invalid_invite))
        relayTeams.firstOrNull { it.teamId == teamId }?.let { return@withLock it.rootUid }
        var t = RelayTeam(teamId, key, name, rootUid = "")
        relayTeams = relayTeams + t
        pullRelay(t)
        t = relayTeams.first { it.teamId == teamId }
        putMember(t)
        t.rootUid
    }

    /** Vermittler abgleichen: fremde Änderungen holen, eigene Team-Seiten senden. */
    private suspend fun relaySync() {
        for (t0 in relayTeams) {
            pullRelay(t0)
            val t = relayTeams.firstOrNull { it.teamId == t0.teamId } ?: continue
            val auth = RelayCrypto.auth(t.key, t.teamId)
            val s = _store.value
            val mine = s.pages.filter { it.uid in s.relayDirty && relayTeamOf(it.uid, s.pages)?.teamId == t.teamId }
            for (p in mine) putPage(t, p)
            val dels = s.relayDeleted.filter { it.startsWith("${t.teamId}|") }
            for (d in dels) runCatching { relay.delete(t.teamId, auth, "p:" + d.substringAfter('|')) }
            _store.value = _store.value.copy(relayDirty = _store.value.relayDirty - mine.map { it.uid }.toSet(), relayDeleted = _store.value.relayDeleted - dels.toSet())
            persist()
        }
        lastRelayError.value = null
    }

    private suspend fun pullRelay(t0: RelayTeam) {
        var t = t0
        val auth = RelayCrypto.auth(t.key, t.teamId)
        var since = t.since
        val members = relayMembers(t.teamId).associateBy { it.id }.toMutableMap()
        while (true) {
            val (changes, latest) = relay.changes(t.teamId, auth, since)
            if (changes.isEmpty()) break
            val s = _store.value
            val map = s.pages.associateBy { it.uid }.toMutableMap()
            var dirty = s.dirty
            var relayDirty = s.relayDirty
            for (c in changes) {
                if (c.recordId.startsWith("m:")) {
                    val id = c.recordId.removePrefix("m:")
                    if (c.deleted) members.remove(id)
                    else c.data?.let { RelayCrypto.decrypt(t.key, it) }?.let { runCatching { OrdoJson.decodeFromString(RelayMember.serializer(), it) }.getOrNull() }?.let { members[id] = it }
                    continue
                }
                val uid = c.recordId.removePrefix("p:")
                if (c.deleted) {
                    if (uid !in relayDirty) { map.remove(uid); dirty = dirty - uid }
                    continue
                }
                val remote = c.data?.let { RelayCrypto.decrypt(t.key, it) }
                    ?.let { runCatching { OrdoJson.decodeFromString(Page.serializer(), it) }.getOrNull() }
                    ?.copy(zoneName = "Ordo", zoneOwner = "") ?: continue
                val local = map[uid]
                if (local == null || remote.updatedAt >= local.updatedAt) {
                    map[uid] = remote
                    dirty = dirty + uid          // in den eigenen Speicher übernehmen
                    relayDirty = relayDirty - uid
                }
                if (remote.parentID == null && remote.space == Spaces.TEAM && t.rootUid.isEmpty()) t = t.copy(rootUid = remote.uid)
            }
            _store.value = s.copy(pages = map.values.toList(), dirty = dirty, relayDirty = relayDirty)
            persist()
            since = latest
            if (changes.size < 500) break
        }
        setMembers(t.teamId, members.values.toList())
        if (since != t.since || t != t0) updateTeam(t.copy(since = since))
    }

    /** Mitglied entfernen: neuer Schlüssel, alles neu verschlüsselt; der neue Link muss an die übrigen Mitglieder. */
    suspend fun removeRelayMember(teamId: String, memberId: String): RelayTeam = mutex.withLock {
        val t = relayTeams.first { it.teamId == teamId }
        val oldAuth = RelayCrypto.auth(t.key, t.teamId)
        relay.delete(t.teamId, oldAuth, "m:$memberId")
        val nt = t.copy(key = RelayCrypto.newKey())
        relay.rotate(t.teamId, oldAuth, RelayCrypto.auth(nt.key, nt.teamId))
        relayTeams = relayTeams.map { if (it.teamId == teamId) nt else it }
        val teamPages = pages.filter { relayTeamOf(it.uid)?.teamId == teamId }
        for (p in teamPages) putPage(nt, p)
        val others = relayMembers(teamId).filter { it.id != memberId }
        for (m in others) relay.put(nt.teamId, RelayCrypto.auth(nt.key, nt.teamId), "m:${m.id}", RelayCrypto.encrypt(nt.key, OrdoJson.encodeToString(RelayMember.serializer(), m)))
        setMembers(teamId, others)
        nt
    }

    /** Team auflösen (Besitzer): Daten beim Vermittler löschen; die Seiten bleiben bei dir. */
    suspend fun dissolveRelayTeam(teamId: String) = mutex.withLock {
        val t = relayTeams.first { it.teamId == teamId }
        runCatching { relay.dissolve(t.teamId, RelayCrypto.auth(t.key, t.teamId)) }
        relayTeams = relayTeams.filterNot { it.teamId == teamId }
    }

    /** Team verlassen (Mitglied): Eintrag entfernen, Team-Seiten von diesem Gerät und aus dem eigenen Speicher löschen. */
    suspend fun leaveRelayTeam(teamId: String) {
        val t = mutex.withLock {
            val t = relayTeams.first { it.teamId == teamId }
            runCatching { relay.delete(t.teamId, RelayCrypto.auth(t.key, t.teamId), "m:${t.memberId}") }
            relayTeams = relayTeams.filterNot { it.teamId == teamId }
            t
        }
        if (t.rootUid.isNotEmpty()) deleteForever(t.rootUid)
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
