package com.e472d4wgb2.ordo.sync

import android.content.Context
import com.e472d4wgb2.ordo.BuildConfig
import com.e472d4wgb2.ordo.R
import com.e472d4wgb2.ordo.data.Page
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Zugriff auf die private iCloud-Datenbank über CloudKit Web Services.
 * Anmeldung: GET users/current liefert 421 mit redirectURL → Apple-Anmeldung im Browser →
 * Rücksprung auf cloudkit-icloud.com.e472d4wgb2.ordo://auth?ckWebAuthToken=…
 * [context] liefert nur die Fehlertexte in der Gerätesprache.
 */
class CloudKitClient(private val context: Context, private val environment: String, private var webAuthToken: String?) : SyncBackend {
    class AuthRequired(val redirectUrl: String, message: String) : Exception(message)
    class CloudKitError(msg: String) : Exception(msg)

    var onTokenChanged: ((String) -> Unit)? = null

    private val http = OkHttpClient.Builder().callTimeout(60, TimeUnit.SECONDS).build()
    private val apiToken get() = if (environment == "production") BuildConfig.CK_TOKEN_PROD else BuildConfig.CK_TOKEN_DEV
    private val base get() = "https://api.apple-cloudkit.com/database/1/${BuildConfig.CK_CONTAINER}/$environment"
    private val zone = buildJsonObject { put("zoneName", "Ordo") }

    val hasApiToken get() = apiToken.isNotEmpty()

    private fun url(path: String): String {
        val b = "$base/$path".toHttpUrl().newBuilder().addQueryParameter("ckAPIToken", apiToken)
        webAuthToken?.let { b.addQueryParameter("ckWebAuthToken", it) }
        return b.build().toString()
    }

    private suspend fun call(path: String, body: JsonObject?): JsonObject = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url(path)).apply {
            if (body != null) post(body.toString().toRequestBody("application/json".toMediaType())) else get()
        }.build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val json = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrElse { JsonObject(emptyMap()) }
            json["ckWebAuthToken"]?.jsonPrimitive?.contentOrNull?.let { t -> webAuthToken = t; onTokenChanged?.invoke(t) }
            if (resp.code == 421 || resp.code == 401) {
                val redirect = json["redirectURL"]?.jsonPrimitive?.contentOrNull
                    ?: throw CloudKitError(context.getString(R.string.error_no_sign_in_url, resp.code))
                throw AuthRequired(redirect, context.getString(R.string.error_apple_sign_in_required))
            }
            if (!resp.isSuccessful) {
                val reason = json["reason"]?.jsonPrimitive?.contentOrNull ?: json["serverErrorCode"]?.jsonPrimitive?.contentOrNull ?: "HTTP ${resp.code}"
                throw CloudKitError(reason)
            }
            json
        }
    }

    /** Prüft die Anmeldung; wirft AuthRequired mit Apple-Anmeldeadresse, wenn nötig. */
    suspend fun currentUser(): String {
        val json = call("public/users/current", null)
        return json["userRecordName"]?.jsonPrimitive?.contentOrNull ?: ""
    }

    /** Legt die Zone „Ordo“ an, falls es sie noch nicht gibt (erste Nutzung ohne Apple-Gerät). */
    suspend fun ensureZone() {
        runCatching {
            call("private/zones/modify", buildJsonObject {
                putJsonArray("operations") { addJsonObject { put("operationType", "create"); putJsonObject("zone") { put("zoneID", zone) } } }
            })
        }
    }

    /** Ein Bereich (Zone) in der privaten oder geteilten Datenbank. owner leer = eigene private Datenbank. */
    data class Zone(val name: String, val owner: String) {
        val db get() = if (owner.isEmpty()) "private" else "shared"
        val key get() = "$owner/$name"
        fun json() = buildJsonObject { put("zoneName", name); if (owner.isNotEmpty()) put("ownerRecordName", owner) }
    }

    /** Eigene Ordo-Bereiche (privat) und Bereiche, zu denen man eingeladen wurde (geteilt). */
    override suspend fun listZones(): List<Zone> {
        val out = mutableListOf<Zone>()
        val priv = call("private/zones/list", null)
        priv["zones"]?.jsonArray.orEmpty().forEach { z ->
            val n = z.jsonObject["zoneID"]?.jsonObject?.get("zoneName")?.jsonPrimitive?.contentOrNull ?: return@forEach
            if (n == "Ordo" || n.startsWith("share-")) out += Zone(n, "")
        }
        if (out.none { it.name == "Ordo" }) { ensureZone(); out += Zone("Ordo", "") }
        runCatching { call("shared/zones/list", null) }.getOrNull()?.get("zones")?.jsonArray.orEmpty().forEach { z ->
            val id = z.jsonObject["zoneID"]?.jsonObject ?: return@forEach
            val n = id["zoneName"]?.jsonPrimitive?.contentOrNull ?: return@forEach
            val o = id["ownerRecordName"]?.jsonPrimitive?.contentOrNull ?: return@forEach
            out += Zone(n, o)
        }
        return out
    }

    /** Nimmt eine iCloud-Einladung an (shortGUID aus https://www.icloud.com/share/<GUID>). */
    suspend fun acceptShare(shortGuid: String) {
        val json = call("public/records/accept", buildJsonObject {
            putJsonArray("shortGUIDs") { addJsonObject { put("value", shortGuid) } }
        })
        val err = json["results"]?.jsonArray?.firstOrNull()?.jsonObject?.get("serverErrorCode")?.jsonPrimitive?.contentOrNull
        if (err != null && err != "ALREADY_SHARED") throw CloudKitError(context.getString(R.string.error_invite_not_accepted, err))
    }

    /** Mitglied eines Teams bzw. geteilten Projekts. */
    data class Member(val name: String, val owner: Boolean, val accepted: Boolean)
    data class TeamInfo(val members: List<Member>, val shareUrl: String?)

    /** Liest die Freigabe eines Bereichs: Mitglieder und iCloud-Freigabeadresse. */
    suspend fun teamInfo(zoneRef: Zone): TeamInfo {
        val json = call("${zoneRef.db}/records/lookup", buildJsonObject {
            putJsonArray("records") { addJsonObject { put("recordName", "cloudkit.zoneshare") } }
            put("zoneID", zoneRef.json())
        })
        val r = json["records"]?.jsonArray?.firstOrNull()?.jsonObject ?: return TeamInfo(emptyList(), null)
        if (r["serverErrorCode"] != null) return TeamInfo(emptyList(), null)
        val guid = r["shortGUID"]?.jsonPrimitive?.contentOrNull
        val members = r["participants"]?.jsonArray.orEmpty().map { e ->
            val p = e.jsonObject
            val ui = p["userIdentity"]?.jsonObject
            val nc = ui?.get("nameComponents")?.jsonObject
            val name = listOfNotNull(nc?.get("givenName")?.jsonPrimitive?.contentOrNull, nc?.get("familyName")?.jsonPrimitive?.contentOrNull)
                .joinToString(" ").ifBlank { ui?.get("lookupInfo")?.jsonObject?.get("emailAddress")?.jsonPrimitive?.contentOrNull ?: "" }
            Member(name, p["type"]?.jsonPrimitive?.contentOrNull == "OWNER", p["acceptanceStatus"]?.jsonPrimitive?.contentOrNull == "ACCEPTED")
        }.sortedBy { if (it.owner) 0 else 1 }
        return TeamInfo(members, guid?.let { "https://www.icloud.com/share/$it" })
    }

    data class Changes(val pages: List<Page>, val deleted: List<String>, val syncToken: String?, val moreComing: Boolean)

    override suspend fun fetchChanges(zoneRef: Zone, syncToken: String?): Changes {
        val json = call("${zoneRef.db}/changes/zone", buildJsonObject {
            putJsonArray("zones") {
                addJsonObject {
                    put("zoneID", zoneRef.json())
                    if (syncToken != null) put("syncToken", syncToken)
                    put("desiredRecordTypes", buildJsonArray { add("Page") })
                }
            }
        })
        val z = json["zones"]?.jsonArray?.firstOrNull()?.jsonObject ?: throw CloudKitError(context.getString(R.string.error_no_zone_data))
        z["serverErrorCode"]?.jsonPrimitive?.contentOrNull?.let { code ->
            if (code == "ZONE_NOT_FOUND") { if (zoneRef.owner.isEmpty() && zoneRef.name == "Ordo") ensureZone(); return Changes(emptyList(), emptyList(), null, false) }
            throw CloudKitError(code)
        }
        val pages = mutableListOf<Page>()
        val deleted = mutableListOf<String>()
        for (r in z["records"]?.jsonArray.orEmpty()) {
            val o = r.jsonObject
            val name = o["recordName"]?.jsonPrimitive?.content ?: continue
            if (o["deleted"]?.jsonPrimitive?.booleanOrNull == true) { deleted += name; continue }
            if (o["recordType"]?.jsonPrimitive?.contentOrNull != "Page") continue
            pages += fromRecord(name, o["fields"]?.jsonObject ?: continue).copy(zoneName = zoneRef.name, zoneOwner = zoneRef.owner)
        }
        return Changes(pages, deleted, z["syncToken"]?.jsonPrimitive?.contentOrNull, z["moreComing"]?.jsonPrimitive?.booleanOrNull == true)
    }

    override suspend fun upload(zoneRef: Zone, pages: List<Page>, deletions: List<String>) {
        if (pages.isEmpty() && deletions.isEmpty()) return
        val ops = buildJsonArray {
            pages.forEach { p ->
                addJsonObject {
                    put("operationType", "forceReplace")
                    putJsonObject("record") {
                        put("recordName", p.uid)
                        put("recordType", "Page")
                        put("fields", toFields(p))
                    }
                }
            }
            deletions.forEach { uid ->
                addJsonObject {
                    put("operationType", "forceDelete")
                    putJsonObject("record") { put("recordName", uid) }
                }
            }
        }
        val json = call("${zoneRef.db}/records/modify", buildJsonObject { put("operations", ops); put("zoneID", zoneRef.json()) })
        val failed = json["records"]?.jsonArray.orEmpty().mapNotNull { it.jsonObject["serverErrorCode"]?.jsonPrimitive?.contentOrNull }
            .filter { it != "NOT_FOUND" }
        if (failed.isNotEmpty()) throw CloudKitError(context.getString(R.string.error_upload_failed, failed.first()))
    }

    private fun str(v: String) = buildJsonObject { put("value", v) }
    private fun int(v: Long) = buildJsonObject { put("value", v); put("type", "INT64") }
    private fun dbl(v: Double) = buildJsonObject { put("value", v); put("type", "DOUBLE") }
    private fun ts(v: Long) = buildJsonObject { put("value", v); put("type", "TIMESTAMP") }

    private fun toFields(p: Page) = buildJsonObject {
        put("title", str(p.title)); put("icon", str(p.icon)); put("kind", str(p.kind))
        put("parentID", str(p.parentID.orEmpty())); put("space", str(p.space)); put("sortIndex", dbl(p.sortIndex))
        put("isFavorite", int(if (p.isFavorite) 1 else 0)); put("isLocked", int(if (p.isLocked) 1 else 0))
        put("isFullWidth", int(if (p.isFullWidth) 1 else 0)); put("coverIndex", int(p.coverIndex.toLong()))
        put("createdAt", ts(p.createdAt)); put("updatedAt", ts(p.updatedAt))
        p.trashedAt?.let { put("trashedAt", ts(it)) }
        put("content", str(p.content)); put("contentVersion", int(1))
    }

    private fun fromRecord(name: String, f: JsonObject): Page {
        fun s(k: String) = f[k]?.jsonObject?.get("value")?.jsonPrimitive?.contentOrNull
        fun l(k: String) = f[k]?.jsonObject?.get("value")?.jsonPrimitive?.longOrNull
        fun d(k: String) = f[k]?.jsonObject?.get("value")?.jsonPrimitive?.doubleOrNull
        return Page(
            uid = name, title = s("title").orEmpty(), icon = s("icon") ?: "📄", kind = s("kind") ?: "document",
            parentID = s("parentID")?.takeIf { it.isNotEmpty() }, space = s("space") ?: "Persönlich",
            sortIndex = d("sortIndex") ?: 0.0, isFavorite = (l("isFavorite") ?: 0) != 0L, isLocked = (l("isLocked") ?: 0) != 0L,
            isFullWidth = (l("isFullWidth") ?: 0) != 0L, coverIndex = (l("coverIndex") ?: -1).toInt(),
            createdAt = l("createdAt") ?: System.currentTimeMillis(), updatedAt = l("updatedAt") ?: 0,
            trashedAt = l("trashedAt"), content = s("content").orEmpty(),
        )
    }
}
