package com.e472d4wgb2.ordo.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Teams über Cloud-Grenzen (docs/TEAM-RELAY.md): Ende-zu-Ende verschlüsselter Austausch über den Ordo-Vermittler.
 * Der Schlüssel steht nur im Einladungslink (nach „#“) und auf den Geräten; der Server sieht nur verschlüsselte Daten.
 * Reines Kotlin/Java – läuft unverändert unter Android und Windows.
 */
@Serializable
data class RelayTeam(
    val teamId: String,
    /** Teamschlüssel, base64url (32 Byte). */
    val key: String,
    val name: String,
    /** Seiten-uid der obersten Team-Seite auf diesem Gerät. */
    val rootUid: String,
    /** Letzte gelesene Folgenummer des Vermittlers. */
    val since: Long = 0,
    /** Eigene Mitglieds-Kennung in diesem Team. */
    val memberId: String = RelayCrypto.randomId(12),
    val owner: Boolean = false,
) {
    val inviteLink get() = RelayLink.make(teamId, key, name)
}

@Serializable
data class RelayMember(
    val id: String,
    val name: String,
    val platform: String,
    val storage: String,
    val joinedAt: Long,
    val role: String = "member",
)

object RelayCrypto {
    private val rnd = SecureRandom()
    private val b64 = Base64.getUrlEncoder().withoutPadding()
    private val b64d = Base64.getUrlDecoder()

    fun randomId(bytes: Int = 16): String = ByteArray(bytes).also { rnd.nextBytes(it) }.let { b64.encodeToString(it) }
    fun newKey(): String = randomId(32)

    /** Zugangsnachweis gegenüber dem Server: HMAC-SHA256(schlüssel, "ordo-relay-auth:" + teamId). */
    fun auth(key: String, teamId: String): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(b64d.decode(key), "HmacSHA256")) }
        return b64.encodeToString(mac.doFinal("ordo-relay-auth:$teamId".toByteArray()))
    }

    /** Das speichert der Server: SHA-256 des Zugangsnachweises (hex). */
    fun authHash(auth: String): String = MessageDigest.getInstance("SHA-256").digest(auth.toByteArray()).joinToString("") { "%02x".format(it) }

    /** base64(nonce 12 Byte ‖ AES-256-GCM(schlüssel, klartext)) – Standard-Base64 wie im Spezifikationsdokument. */
    fun encrypt(key: String, plain: String): String {
        val nonce = ByteArray(12).also { rnd.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(b64d.decode(key), "AES"), GCMParameterSpec(128, nonce)) }
        return Base64.getEncoder().encodeToString(nonce + c.doFinal(plain.toByteArray(Charsets.UTF_8)))
    }

    fun decrypt(key: String, data: String): String? = runCatching {
        val all = Base64.getDecoder().decode(data)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(b64d.decode(key), "AES"), GCMParameterSpec(128, all, 0, 12)) }
        String(c.doFinal(all, 12, all.size - 12), Charsets.UTF_8)
    }.getOrNull()
}

/** Einladungslink: https://ordo.moducura.de/t/<teamId>#<schlüssel>.<teamname> (Schlüssel nie an einen Server). */
object RelayLink {
    const val BASE = "https://ordo.moducura.de/t/"
    fun make(teamId: String, key: String, name: String) =
        BASE + teamId + "#" + key + "." + URLEncoder.encode(name, Charsets.UTF_8).replace("+", "%20")

    /** Erkennt https://ordo.moducura.de/t/…, ordo://team/… und „ordo-team:…“. Liefert (teamId, schlüssel, name). */
    fun parse(input: String): Triple<String, String, String>? {
        var s = input.trim()
        for (p in listOf(BASE, "ordo://team/", "ordo-team:")) if (s.startsWith(p)) { s = s.removePrefix(p); break } else if (p == "ordo-team:") return null
        val teamId = s.substringBefore('#')
        val frag = s.substringAfter('#', "")
        if (teamId.isBlank() || frag.isBlank()) return null
        val key = frag.substringBefore('.')
        val name = URLDecoder.decode(frag.substringAfter('.', ""), Charsets.UTF_8)
        if (key.length < 40) return null
        return Triple(teamId, key, name)
    }

    fun isTeamLink(input: String) = parse(input) != null
}

/** HTTP-Zugriff auf den Vermittler (https://ordo.moducura.de/relay). */
class RelayClient(private val base: String = "https://ordo.moducura.de/relay") {
    class RelayError(msg: String) : Exception(msg)
    data class Change(val recordId: String, val seq: Long, val data: String?, val deleted: Boolean)

    private val http = OkHttpClient.Builder().callTimeout(60, TimeUnit.SECONDS).build()
    private val json = "application/json; charset=utf-8".toMediaType()

    private suspend fun call(method: String, path: String, auth: String?, body: JsonObject? = null): JsonObject = withContext(Dispatchers.IO) {
        val b = Request.Builder().url(base + path)
        if (auth != null) b.header("Authorization", "Bearer $auth")
        val rb = body?.toString()?.toRequestBody(json)
        when (method) {
            "GET" -> b.get()
            "POST" -> b.post(rb ?: "{}".toRequestBody(json))
            "PUT" -> b.put(rb ?: "{}".toRequestBody(json))
            "DELETE" -> if (rb != null) b.delete(rb) else b.delete()
        }
        http.newCall(b.build()).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw RelayError("Team-Vermittler: HTTP ${r.code}")
            runCatching { Json.parseToJsonElement(text).jsonObject }.getOrElse { JsonObject(emptyMap()) }
        }
    }

    suspend fun createTeam(teamId: String, auth: String) {
        call("POST", "/v1/teams", null, buildJsonObject { put("teamId", teamId); put("authHash", RelayCrypto.authHash(auth)) })
    }

    suspend fun put(teamId: String, auth: String, recordId: String, data: String): Long =
        call("PUT", "/v1/teams/$teamId/records/${enc(recordId)}", auth, buildJsonObject { put("data", data) })["seq"]?.jsonPrimitive?.longOrNull ?: 0

    suspend fun delete(teamId: String, auth: String, recordId: String) {
        call("DELETE", "/v1/teams/$teamId/records/${enc(recordId)}", auth)
    }

    suspend fun changes(teamId: String, auth: String, since: Long): Pair<List<Change>, Long> {
        val j = call("GET", "/v1/teams/$teamId/changes?since=$since&limit=500", auth)
        val list = j["changes"]?.jsonArray.orEmpty().map { e ->
            val o = e.jsonObject
            Change(o["recordId"]!!.jsonPrimitive.content, o["seq"]!!.jsonPrimitive.long,
                o["data"]?.jsonPrimitive?.contentOrNull, o["deleted"]?.jsonPrimitive?.let { it.booleanOrNull ?: (it.intOrNull == 1) } == true)
        }
        return list to (j["latest"]?.jsonPrimitive?.longOrNull ?: list.maxOfOrNull { it.seq } ?: since)
    }

    suspend fun rotate(teamId: String, auth: String, newAuth: String) {
        call("POST", "/v1/teams/$teamId/rotate", auth, buildJsonObject { put("authHash", RelayCrypto.authHash(newAuth)) })
    }

    suspend fun dissolve(teamId: String, auth: String) { call("DELETE", "/v1/teams/$teamId", auth) }

    private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8)
}
