package com.e472d4wgb2.ordo.data

import android.content.Context
import com.e472d4wgb2.ordo.BuildConfig
import com.e472d4wgb2.ordo.R
import com.e472d4wgb2.ordo.desktop.AppDirs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Updates für Windows aus den GitHub-Releases (Tags „windows-x.y“): passendes Installationsprogramm
 * für x64 oder ARM64 laden, starten und Ordo beenden. Gleiche Schnittstelle wie die Android-Fassung.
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
    private val arch get() = if (BuildConfig.TARGET.contains("arm64") || System.getProperty("os.arch").contains("aarch64")) "arm64" else "x64"

    fun token(c: Context): String? = null
    fun setToken(c: Context, t: String?) {}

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
        state.value = State.Checking
        val result = runCatching {
            val req = Request.Builder().url("https://api.github.com/repos/$REPO/releases?per_page=30")
                .header("Accept", "application/vnd.github+json").build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching State.Failed(c.getString(R.string.update_error_http, resp.code))
                val best = Json.parseToJsonElement(resp.body!!.string()).jsonArray.map { it.jsonObject }
                    .filter { it["tag_name"]?.jsonPrimitive?.content?.startsWith("windows-") == true && it["draft"]?.jsonPrimitive?.boolean != true }
                    .maxByOrNull { r -> r["tag_name"]!!.jsonPrimitive.content.removePrefix("windows-").split(".").fold(0L) { acc, s -> acc * 1000 + (s.toLongOrNull() ?: 0) } }
                    ?: return@runCatching State.UpToDate
                val version = best["tag_name"]!!.jsonPrimitive.content.removePrefix("windows-")
                if (!newer(version, BuildConfig.VERSION_NAME)) return@runCatching State.UpToDate
                val asset = best["assets"]?.jsonArray?.map { it.jsonObject }?.firstOrNull {
                    val n = it["name"]?.jsonPrimitive?.content.orEmpty()
                    n.endsWith(".exe") && n.contains(arch)
                } ?: return@runCatching State.UpToDate
                State.Available(version, best["body"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    asset["browser_download_url"]!!.jsonPrimitive.content, (asset["size"]?.jsonPrimitive?.longOrNull ?: 0) / 1_048_576.0)
            }
        }.getOrElse { State.Failed(c.getString(R.string.update_error_offline)) }
        state.value = result
        result
    }

    /** Lädt das Installationsprogramm, startet es und beendet Ordo (das Programm ersetzt die Dateien). */
    suspend fun downloadAndInstall(c: Context, update: State.Available) {
        val file = withContext(Dispatchers.IO) {
            runCatching {
                val dir = File(AppDirs.cache, "updates").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
                val out = File(dir, "Ordo-Setup-${update.version}-$arch.exe")
                http.newCall(Request.Builder().url(update.assetUrl).build()).execute().use { resp ->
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
        ProcessBuilder(file.absolutePath).start()
        exitProcess(0)
    }
}
