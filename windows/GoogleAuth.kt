package com.e472d4wgb2.ordo.sync

import android.content.Context
import android.net.Uri
import com.e472d4wgb2.ordo.BuildConfig
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Google-Anmeldung unter Windows (OAuth 2.0 für Desktop-Apps mit PKCE und Rücksprung auf 127.0.0.1).
 * Gleiche Schnittstelle wie die Android-Fassung; Zugriff nur auf Ordos eigene Dateien (drive.file).
 * Die Tokens liegen in den Ordo-Einstellungen im Benutzerprofil (%APPDATA%\Ordo), nie das Passwort.
 */
class GoogleAuth(context: Context) {
    class AuthRequired : Exception("Google sign-in required")

    private val prefs = context.getSharedPreferences("ordo-google", Context.MODE_PRIVATE)
    private val http = OkHttpClient()
    private var server: HttpServer? = null

    val isSignedIn get() = prefs.contains("refresh")
    val email: String? get() = prefs.getString("email", null)

    /** Startet einen kurzen Empfänger auf 127.0.0.1 und liefert die Google-Anmeldeadresse für den Browser. */
    fun authorizationUrl(): String {
        server?.stop(0)
        val srv = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        val redirect = "http://127.0.0.1:${srv.address.port}"
        val verifier = random(64)
        val state = random(24)
        prefs.edit().putString("verifier", verifier).putString("state", state).putString("redirect", redirect).apply()
        srv.createContext("/") { ex ->
            val uri = Uri.parse(redirect + ex.requestURI.toString())
            val ok = uri.getQueryParameter("code") != null
            val html = """<!doctype html><meta charset="utf-8"><title>Ordo</title><body style="font-family:Segoe UI,sans-serif;text-align:center;padding:60px">
                <h2>${if (ok) "Ordo ist mit Google Drive verbunden." else "Anmeldung abgebrochen."}</h2>
                <p>${if (ok) "Ordo is connected to Google Drive." else "Sign-in was cancelled."}</p><p>Du kannst dieses Fenster schließen. · You can close this window.</p>""".toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
            if (uri.getQueryParameter("code") != null || uri.getQueryParameter("error") != null) {
                onRedirect?.invoke(uri)
                Thread { Thread.sleep(500); srv.stop(0) }.start()
            }
        }
        srv.start()
        server = srv
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        return Uri.parse("https://accounts.google.com/o/oauth2/v2/auth").buildUpon()
            .appendQueryParameter("client_id", BuildConfig.GOOGLE_CLIENT_ID)
            .appendQueryParameter("redirect_uri", redirect)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("scope", SCOPES)
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("state", state)
            .appendQueryParameter("prompt", "consent")
            .build().toString()
    }

    /** Rücksprung aus dem Browser: Code gegen Tokens tauschen. */
    suspend fun complete(uri: Uri) = withContext(Dispatchers.IO) {
        val code = uri.getQueryParameter("code") ?: error(uri.getQueryParameter("error") ?: "no code")
        check(uri.getQueryParameter("state") == prefs.getString("state", null)) { "state mismatch" }
        val form = FormBody.Builder()
            .add("client_id", BuildConfig.GOOGLE_CLIENT_ID).add("client_secret", BuildConfig.GOOGLE_CLIENT_SECRET)
            .add("code", code).add("grant_type", "authorization_code")
            .add("redirect_uri", prefs.getString("redirect", "") ?: "")
            .add("code_verifier", prefs.getString("verifier", "") ?: "")
            .build()
        val json = post(form)
        val refresh = json["refresh_token"]?.jsonPrimitive?.contentOrNull ?: error("no refresh token")
        store(json["access_token"]?.jsonPrimitive?.contentOrNull, json["expires_in"]?.jsonPrimitive?.longOrNull)
        prefs.edit().putString("refresh", refresh).remove("verifier").remove("state").apply()
        json["id_token"]?.jsonPrimitive?.contentOrNull?.let { idToken ->
            runCatching {
                val payload = String(Base64.getUrlDecoder().decode(idToken.split(".")[1]))
                Json.parseToJsonElement(payload).jsonObject["email"]?.jsonPrimitive?.contentOrNull
            }.getOrNull()?.let { prefs.edit().putString("email", it).apply() }
        }
    }

    suspend fun accessToken(): String = withContext(Dispatchers.IO) {
        val until = prefs.getLong("expires", 0)
        val cached = prefs.getString("access", null)
        if (cached != null && System.currentTimeMillis() < until - 60_000) return@withContext cached
        val refresh = prefs.getString("refresh", null) ?: throw AuthRequired()
        val form = FormBody.Builder().add("client_id", BuildConfig.GOOGLE_CLIENT_ID).add("client_secret", BuildConfig.GOOGLE_CLIENT_SECRET)
            .add("grant_type", "refresh_token").add("refresh_token", refresh).build()
        val json = try { post(form) } catch (e: IllegalStateException) {
            if (e.message?.contains("invalid_grant") == true) { signOut(); throw AuthRequired() } else throw e
        }
        val token = json["access_token"]?.jsonPrimitive?.contentOrNull ?: throw AuthRequired()
        store(token, json["expires_in"]?.jsonPrimitive?.longOrNull)
        token
    }

    fun signOut() { prefs.edit().clear().apply() }

    private fun store(access: String?, expiresIn: Long?) {
        if (access == null) return
        prefs.edit().putString("access", access).putLong("expires", System.currentTimeMillis() + (expiresIn ?: 3600) * 1000).apply()
    }

    private fun post(form: FormBody) = http.newCall(Request.Builder().url("https://oauth2.googleapis.com/token").post(form).build()).execute().use { r ->
        val text = r.body?.string().orEmpty()
        val json = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
        if (!r.isSuccessful || json == null) error(json?.get("error")?.jsonPrimitive?.contentOrNull ?: "HTTP ${r.code}")
        json
    }

    private fun random(len: Int): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
        val r = SecureRandom()
        return (1..len).map { chars[r.nextInt(chars.length)] }.joinToString("")
    }

    companion object {
        const val SCHEME = "ordo-google-unused"
        const val SCOPES = "https://www.googleapis.com/auth/drive.file openid email"
        /** Wird von Main.kt gesetzt: Rücksprung an das Repository weitergeben. */
        @Volatile var onRedirect: ((Uri) -> Unit)? = null
    }
}
