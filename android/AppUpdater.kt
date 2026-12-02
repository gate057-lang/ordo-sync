package com.e472d4wgb2.ordo.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.e472d4wgb2.ordo.BuildConfig
import com.e472d4wgb2.ordo.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Holt neue Versionen aus den GitHub-Releases des öffentlichen Download-Repos (Tags „android-x.y“) und installiert sie.
 * Ein Token ist nicht nötig; ist einer hinterlegt, wird er nur für höhere Abrufgrenzen mitgeschickt.
 */
object AppUpdater {
    private const val REPO = "gate057-lang/ordo-releases"

    sealed interface State {
        data object Idle : State
        data object Checking : State
        data object UpToDate : State
        data class Available(val version: String, val notes: String, val assetUrl: String, val sizeMb: Double) : State
        data class Downloading(val percent: Int) : State
        data class Failed(val message: String) : State
    }

    val state = MutableStateFlow<State>(State.Idle)
    private val http = OkHttpClient.Builder().callTimeout(10, TimeUnit.MINUTES).build()

    fun token(c: Context): String? = c.getSharedPreferences("ordo", Context.MODE_PRIVATE).getString("githubToken", null)?.takeIf { it.isNotBlank() }
    fun setToken(c: Context, t: String?) = c.getSharedPreferences("ordo", Context.MODE_PRIVATE).edit().putString("githubToken", t?.trim()).apply()

    private fun newer(a: String, b: String): Boolean {
        val x = a.split(".").map { it.toIntOrNull() ?: 0 }
        val y = b.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val l = x.getOrElse(i) { 0 }; val r = y.getOrElse(i) { 0 }
            if (l != r) return l > r
        }
        return false
    }

    suspend fun check(c: Context): State = withContext(Dispatchers.IO) {
        val token = token(c)
        state.value = State.Checking
        val result = runCatching {
            val req = Request.Builder().url("https://api.github.com/repos/$REPO/releases?per_page=30")
                .header("Accept", "application/vnd.github+json")
                .apply { if (token != null) header("Authorization", "Bearer $token") }.build()
            http.newCall(req).execute().use { resp ->
                if (resp.code == 401) return@runCatching State.Failed(c.getString(R.string.update_error_token))
                if (!resp.isSuccessful) return@runCatching State.Failed(c.getString(R.string.update_error_http, resp.code))
                val releases = Json.parseToJsonElement(resp.body!!.string()).jsonArray
                val best = releases.map { it.jsonObject }
                    .filter { it["tag_name"]?.jsonPrimitive?.content?.startsWith("android-") == true && it["draft"]?.jsonPrimitive?.boolean != true }
                    .maxByOrNull { r -> r["tag_name"]!!.jsonPrimitive.content.removePrefix("android-").split(".").fold(0L) { acc, s -> acc * 1000 + (s.toLongOrNull() ?: 0) } }
                    ?: return@runCatching State.UpToDate
                val version = best["tag_name"]!!.jsonPrimitive.content.removePrefix("android-")
                if (!newer(version, BuildConfig.VERSION_NAME)) return@runCatching State.UpToDate
                val asset = best["assets"]?.jsonArray?.map { it.jsonObject }?.firstOrNull { it["name"]?.jsonPrimitive?.content?.endsWith(".apk") == true }
                    ?: return@runCatching State.Failed(c.getString(R.string.update_error_no_apk, version))
                State.Available(version, best["body"]?.jsonPrimitive?.contentOrNull.orEmpty(), asset["url"]!!.jsonPrimitive.content,
                    (asset["size"]?.jsonPrimitive?.longOrNull ?: 0) / 1_048_576.0)
            }
        }.getOrElse { State.Failed(c.getString(R.string.update_error_offline)) }
        state.value = result
        result
    }

    /** Lädt die APK und öffnet die Android-Installation. */
    suspend fun downloadAndInstall(c: Context, update: State.Available) {
        if (!c.packageManager.canRequestPackageInstalls()) {
            c.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${c.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            state.value = State.Failed(c.getString(R.string.update_error_install_permission))
            return
        }
        val token = token(c)
        val file = withContext(Dispatchers.IO) {
            runCatching {
                val dir = File(c.cacheDir, "updates").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
                val out = File(dir, "Ordo-${update.version}.apk")
                val req = Request.Builder().url(update.assetUrl)
                    .header("Accept", "application/octet-stream")
                    .apply { if (token != null) header("Authorization", "Bearer $token") }.build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code}")
                    val body = resp.body!!
                    val total = body.contentLength().takeIf { it > 0 } ?: 1L
                    body.byteStream().use { input ->
                        out.outputStream().use { output ->
                            val buf = ByteArray(64 * 1024)
                            var done = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                output.write(buf, 0, n)
                                done += n
                                state.value = State.Downloading((done * 100 / total).toInt().coerceIn(0, 100))
                            }
                        }
                    }
                }
                out
            }.getOrElse { state.value = State.Failed(c.getString(R.string.update_error_download, it.message.orEmpty())); null }
        } ?: return
        val uri = FileProvider.getUriForFile(c, "${c.packageName}.updates", file)
        c.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        state.value = update
    }
}
