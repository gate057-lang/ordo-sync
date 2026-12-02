package com.e472d4wgb2.ordo.sync

import android.content.Context
import com.e472d4wgb2.ordo.data.OrdoJson
import com.e472d4wgb2.ordo.data.Page
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Speicherort Google Drive: Ordner „Ordo“ im Drive der Person, eine Datei „<uid>.json“ pro Seite
 * (Felder wie [Page], gleiches Format wie die Apple-Apps). Änderungen kommen über die Drive-„changes“-Liste,
 * Löschen verschiebt die Datei in den Drive-Papierkorb (dort wiederherstellbar).
 * Bereich: genau einer („Ordo“, eigener Speicher); Teams über Google Drive folgen in einer späteren Stufe.
 */
class DriveClient(context: Context, private val auth: GoogleAuth) : SyncBackend {
    class DriveError(msg: String) : Exception(msg)

    private val prefs = context.getSharedPreferences("ordo-drive", Context.MODE_PRIVATE)
    private val http = OkHttpClient.Builder().callTimeout(60, TimeUnit.SECONDS).build()
    private val api = "https://www.googleapis.com/drive/v3"
    private val upload = "https://www.googleapis.com/upload/drive/v3"
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val mapSer = MapSerializer(String.serializer(), String.serializer())

    private var folderId: String?
        get() = prefs.getString("folderId", null)
        set(v) { prefs.edit().putString("folderId", v).apply() }

    /** Zuordnung Seiten-uid → Drive-Datei-ID (für Aktualisieren und Löschen). */
    private var fileIds: Map<String, String>
        get() = runCatching { OrdoJson.decodeFromString(mapSer, prefs.getString("fileIds", "{}") ?: "{}") }.getOrDefault(emptyMap())
        set(v) { prefs.edit().putString("fileIds", OrdoJson.encodeToString(mapSer, v)).apply() }

    /** Beim Wechsel des Kontos oder Speicherorts alles vergessen. */
    fun reset() { prefs.edit().clear().apply() }

    private suspend fun send(req: Request.Builder): JsonObject = withContext(Dispatchers.IO) {
        val r = req.header("Authorization", "Bearer ${auth.accessToken()}").build()
        http.newCall(r).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (resp.code == 401) throw GoogleAuth.AuthRequired()
            if (resp.code == 404) throw NotFound()
            if (!resp.isSuccessful) {
                val msg = runCatching { Json.parseToJsonElement(text).jsonObject["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull }.getOrNull()
                throw DriveError(msg ?: "Google Drive: HTTP ${resp.code}")
            }
            runCatching { Json.parseToJsonElement(text).jsonObject }.getOrElse { JsonObject(emptyMap()) }
        }
    }

    private class NotFound : Exception("not found")

    private suspend fun download(fileId: String): String = withContext(Dispatchers.IO) {
        val r = Request.Builder().url("$api/files/$fileId?alt=media").header("Authorization", "Bearer ${auth.accessToken()}").build()
        http.newCall(r).execute().use { resp ->
            if (resp.code == 401) throw GoogleAuth.AuthRequired()
            if (!resp.isSuccessful) throw DriveError("Google Drive: HTTP ${resp.code}")
            resp.body?.string().orEmpty()
        }
    }

    /** Ordner „Ordo“ finden oder anlegen. Mit drive.file sieht Ordo nur selbst angelegte Ordner. */
    private suspend fun ensureFolder(): String {
        folderId?.let { id ->
            val ok = runCatching { send(Request.Builder().url("$api/files/$id?fields=id,trashed")) }.getOrNull()
            if (ok != null && ok["trashed"]?.jsonPrimitive?.booleanOrNull != true) return id
        }
        val q = "name = 'Ordo' and mimeType = 'application/vnd.google-apps.folder' and trashed = false and 'root' in parents"
        val found = send(Request.Builder().url("$api/files".toHttpUrl().newBuilder()
            .addQueryParameter("q", q).addQueryParameter("fields", "files(id)").addQueryParameter("spaces", "drive").build()))
        val id = found["files"]?.jsonArray?.firstOrNull()?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull
            ?: send(Request.Builder().url("$api/files?fields=id").post(buildJsonObject {
                put("name", "Ordo"); put("mimeType", "application/vnd.google-apps.folder")
            }.toString().toRequestBody(jsonType)))["id"]!!.jsonPrimitive.content
        if (id != folderId) { prefs.edit().remove("fileIds").apply() }
        folderId = id
        return id
    }

    override suspend fun listZones(): List<CloudKitClient.Zone> {
        ensureFolder()
        return listOf(CloudKitClient.Zone("Ordo", ""))
    }

    private fun parse(text: String): Page? =
        runCatching { OrdoJson.decodeFromString(Page.serializer(), text).copy(zoneName = "Ordo", zoneOwner = "") }.getOrNull()

    override suspend fun fetchChanges(zoneRef: CloudKitClient.Zone, syncToken: String?): CloudKitClient.Changes {
        val folder = ensureFolder()
        val ids = fileIds.toMutableMap()
        if (syncToken == null) {
            // Erster Abgleich: Marke vorher holen, damit keine Änderung zwischen Auflisten und Marke verloren geht.
            val start = send(Request.Builder().url("$api/changes/startPageToken"))["startPageToken"]!!.jsonPrimitive.content
            val pages = mutableListOf<Page>()
            var pageToken: String? = null
            do {
                val b = "$api/files".toHttpUrl().newBuilder()
                    .addQueryParameter("q", "'$folder' in parents and trashed = false")
                    .addQueryParameter("fields", "nextPageToken,files(id,name)")
                    .addQueryParameter("pageSize", "200")
                pageToken?.let { b.addQueryParameter("pageToken", it) }
                val list = send(Request.Builder().url(b.build()))
                for (f in list["files"]?.jsonArray.orEmpty()) {
                    val o = f.jsonObject
                    val name = o["name"]?.jsonPrimitive?.contentOrNull ?: continue
                    if (!name.endsWith(".json")) continue
                    val id = o["id"]!!.jsonPrimitive.content
                    parse(download(id))?.let { pages += it; ids[it.uid] = id }
                }
                pageToken = list["nextPageToken"]?.jsonPrimitive?.contentOrNull
            } while (pageToken != null)
            fileIds = ids
            return CloudKitClient.Changes(pages, emptyList(), start, false)
        }
        val b = "$api/changes".toHttpUrl().newBuilder()
            .addQueryParameter("pageToken", syncToken)
            .addQueryParameter("fields", "nextPageToken,newStartPageToken,changes(fileId,removed,file(id,name,parents,trashed))")
            .addQueryParameter("pageSize", "200").addQueryParameter("spaces", "drive")
        val json = send(Request.Builder().url(b.build()))
        val pages = mutableListOf<Page>()
        val deleted = mutableListOf<String>()
        val byFile = ids.entries.associate { (uid, fid) -> fid to uid }
        for (c in json["changes"]?.jsonArray.orEmpty()) {
            val o = c.jsonObject
            val fid = o["fileId"]?.jsonPrimitive?.contentOrNull ?: continue
            val file = o["file"]?.jsonObject
            val removed = o["removed"]?.jsonPrimitive?.booleanOrNull == true || file?.get("trashed")?.jsonPrimitive?.booleanOrNull == true
            if (removed) { byFile[fid]?.let { deleted += it; ids.remove(it) }; continue }
            val inFolder = file?.get("parents")?.jsonArray?.any { it.jsonPrimitive.contentOrNull == folder } == true
            if (!inFolder || file?.get("name")?.jsonPrimitive?.contentOrNull?.endsWith(".json") != true) continue
            parse(download(fid))?.let { pages += it; ids[it.uid] = fid }
        }
        fileIds = ids
        val next = json["nextPageToken"]?.jsonPrimitive?.contentOrNull
        return CloudKitClient.Changes(pages, deleted, next ?: json["newStartPageToken"]?.jsonPrimitive?.contentOrNull, next != null)
    }

    override suspend fun upload(zoneRef: CloudKitClient.Zone, pages: List<Page>, deletions: List<String>) {
        val folder = ensureFolder()
        val ids = fileIds.toMutableMap()
        for (p in pages) {
            val body = OrdoJson.encodeToString(Page.serializer(), p.copy(zoneName = "Ordo", zoneOwner = "")).toRequestBody(jsonType)
            val existing = ids[p.uid]
            // Nur wenn die Datei nicht mehr existiert neu anlegen – sonst entstünden bei Serverfehlern Doppel.
            val updated = existing != null && try {
                send(Request.Builder().url("$upload/files/$existing?uploadType=media").patch(body)); true
            } catch (e: NotFound) { false }
            if (!updated) {
                val meta = buildJsonObject {
                    put("name", "${p.uid}.json"); put("mimeType", "application/json")
                    putJsonArray("parents") { add(folder) }
                }.toString().toRequestBody(jsonType)
                val multipart = MultipartBody.Builder().setType("multipart/related".toMediaType())
                    .addPart(meta).addPart(OrdoJson.encodeToString(Page.serializer(), p.copy(zoneName = "Ordo", zoneOwner = "")).toRequestBody(jsonType)).build()
                val created = send(Request.Builder().url("$upload/files?uploadType=multipart&fields=id").post(multipart))
                ids[p.uid] = created["id"]!!.jsonPrimitive.content
            }
        }
        for (uid in deletions) {
            val fid = ids[uid] ?: continue
            runCatching { send(Request.Builder().url("$api/files/$fid").patch(buildJsonObject { put("trashed", true) }.toString().toRequestBody(jsonType))) }
            ids.remove(uid)
        }
        fileIds = ids
    }
}
