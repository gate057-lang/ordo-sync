package com.e472d4wgb2.ordo.sync

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Anmeldung bei Google (OAuth 2.0 mit PKCE, ohne Client-Geheimnis) für den Speicherort Google Drive.
 * Zugriff nur auf die Dateien, die Ordo selbst anlegt (Scope drive.file). Die Tokens liegen nur auf diesem Gerät,
 * verschlüsselt mit einem Schlüssel aus dem Android Keystore.
 * Kennung: Android-Client im Google-Cloud-Projekt (siehe docs/MULTICLOUD.md), eigenes URI-Schema = Paketname.
 */
class GoogleAuth(context: Context) {
    class AuthRequired : Exception("Google sign-in required")

    private val prefs = context.getSharedPreferences("ordo-google", Context.MODE_PRIVATE)
    private val http = OkHttpClient()

    val isSignedIn get() = prefs.contains("refresh")
    val email: String? get() = prefs.getString("email", null)

    /** Anmeldeadresse für den Browser; merkt sich Prüfwert und Zustand für [complete]. */
    fun authorizationUrl(): String {
        val verifier = randomString(64)
        val state = randomString(24)
        prefs.edit().putString("verifier", verifier).putString("state", state).apply()
        val challenge = Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()),
            Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        return Uri.parse("https://accounts.google.com/o/oauth2/v2/auth").buildUpon()
            .appendQueryParameter("client_id", CLIENT_ID)
            .appendQueryParameter("redirect_uri", REDIRECT)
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
            .add("client_id", CLIENT_ID).add("code", code).add("grant_type", "authorization_code")
            .add("redirect_uri", REDIRECT).add("code_verifier", prefs.getString("verifier", "") ?: "")
            .build()
        val json = post(form)
        val refresh = json["refresh_token"]?.jsonPrimitive?.contentOrNull ?: error("no refresh token")
        store(json["access_token"]?.jsonPrimitive?.contentOrNull, json["expires_in"]?.jsonPrimitive?.longOrNull)
        prefs.edit().putString("refresh", encrypt(refresh)).remove("verifier").remove("state").apply()
        // E-Mail-Adresse nur zur Anzeige in den Einstellungen (aus dem ID-Token, ohne weitere Anfrage).
        json["id_token"]?.jsonPrimitive?.contentOrNull?.let { idToken ->
            runCatching {
                val payload = String(Base64.decode(idToken.split(".")[1], Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP))
                Json.parseToJsonElement(payload).jsonObject["email"]?.jsonPrimitive?.contentOrNull
            }.getOrNull()?.let { prefs.edit().putString("email", it).apply() }
        }
    }

    /** Gültiges Zugriffstoken; erneuert es bei Bedarf mit dem gespeicherten Refresh-Token. */
    suspend fun accessToken(): String = withContext(Dispatchers.IO) {
        val until = prefs.getLong("expires", 0)
        val cached = prefs.getString("access", null)?.let { decrypt(it) }
        if (cached != null && System.currentTimeMillis() < until - 60_000) return@withContext cached
        val refresh = prefs.getString("refresh", null)?.let { decrypt(it) } ?: throw AuthRequired()
        val form = FormBody.Builder().add("client_id", CLIENT_ID).add("grant_type", "refresh_token").add("refresh_token", refresh).build()
        val json = try { post(form) } catch (e: IllegalStateException) {
            // invalid_grant: Zugriff in den Google-Kontoeinstellungen widerrufen → neu anmelden
            if (e.message?.contains("invalid_grant") == true) { signOut(); throw AuthRequired() } else throw e
        }
        val token = json["access_token"]?.jsonPrimitive?.contentOrNull ?: throw AuthRequired()
        store(token, json["expires_in"]?.jsonPrimitive?.longOrNull)
        token
    }

    fun signOut() { prefs.edit().clear().apply() }

    private fun store(access: String?, expiresIn: Long?) {
        if (access == null) return
        prefs.edit().putString("access", encrypt(access)).putLong("expires", System.currentTimeMillis() + (expiresIn ?: 3600) * 1000).apply()
    }

    private fun post(form: FormBody) = http.newCall(Request.Builder().url("https://oauth2.googleapis.com/token").post(form).build()).execute().use { r ->
        val text = r.body?.string().orEmpty()
        val json = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
        if (!r.isSuccessful || json == null) error(json?.get("error")?.jsonPrimitive?.contentOrNull ?: "HTTP ${r.code}")
        json
    }

    // ---- Verschlüsselung mit Android Keystore (AES-GCM) ----

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(c.iv + c.doFinal(plain.toByteArray()), Base64.NO_WRAP)
    }

    private fun decrypt(enc: String): String? = runCatching {
        val all = Base64.decode(enc, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, all, 0, 12)) }
        String(c.doFinal(all, 12, all.size - 12))
    }.getOrNull()

    private fun randomString(len: Int): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
        val r = SecureRandom()
        return (1..len).map { chars[r.nextInt(chars.length)] }.joinToString("")
    }

    companion object {
        const val CLIENT_ID = "676840351597-b5g078u3kae93bovtlu21a72065020k9.apps.googleusercontent.com"
        const val SCHEME = "com.e472d4wgb2.ordo"
        const val REDIRECT = "$SCHEME:/oauth2redirect"
        const val SCOPES = "https://www.googleapis.com/auth/drive.file openid email"
        private const val ALIAS = "ordo-google-tokens"
    }
}
