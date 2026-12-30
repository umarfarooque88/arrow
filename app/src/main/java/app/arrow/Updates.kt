package app.arrow

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Where an update stands. */
sealed interface Updating { data class Loading(val part: Float) : Updating; data class Ready(val file: File) : Updating; data class Failed(val why: String) : Updating }

class Release(val version: String, val notes: String, val url: String, val size: Long)

/**
 * Asks GitHub for the newest Arrow. This is the only thing Arrow says to anyone but your own computers, and it carries
 * nothing about you or them. Android itself refuses an update that isn't signed with the same key as this app.
 */
object Updates {
    private const val REPO = "umarfarooque88/arrow"
    private const val LARGEST = 200L shl 20
    private val json = Json { ignoreUnknownKeys = true }
    @Serializable private class Answer(val tag_name: String, val body: String? = null, val assets: List<Asset> = emptyList())
    @Serializable private class Asset(val name: String, val size: Long, val browser_download_url: String)

    private fun numbers(version: String): List<Int>? = version.removePrefix("v").split('.').map { it.toIntOrNull() }.let { all -> all.filterNotNull().takeIf { it.size == all.size } }
    /** Anything that isn't plain numbers is never newer. */
    fun isNewer(theirs: String, mine: String): Boolean {
        val a = numbers(theirs) ?: return false; val b = numbers(mine) ?: return false
        for (i in 0 until maxOf(a.size, b.size)) { val by = a.getOrElse(i) { 0 }.compareTo(b.getOrElse(i) { 0 }); if (by != 0) return by > 0 }
        return false
    }
    fun read(answer: String): Release? {
        val r = json.decodeFromString<Answer>(answer)
        val apk = r.assets.find { it.name.endsWith(".apk") && it.size in 1..LARGEST && it.browser_download_url.startsWith("https://github.com/$REPO/releases/download/") } ?: return null
        return Release(r.tag_name.removePrefix("v"), r.body.orEmpty().trim().take(600), apk.browser_download_url, apk.size)
    }
    fun mine(context: Context) = context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0"

    private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10_000; readTimeout = 20_000; setRequestProperty("User-Agent", "Arrow")
        if (responseCode != 200) { disconnect(); throw IOException("GitHub answered $responseCode") }
    }
    /** `null` when this is the newest. Throws when GitHub can't be asked now. */
    suspend fun find(context: Context): Release? = withContext(Dispatchers.IO) {
        val web = open("https://api.github.com/repos/$REPO/releases/latest")
        try { read(web.inputStream.readNBytesCompat(1 shl 20).decodeToString())?.takeIf { isNewer(it.version, mine(context)) } }
        catch (e: IllegalArgumentException) { throw IOException("GitHub answered something unreadable", e) } finally { web.disconnect() }
    }
    suspend fun download(context: Context, release: Release, progress: (Float) -> Unit): File = withContext(Dispatchers.IO) {
        val file = File(context.cacheDir, "update").apply { mkdirs() }.resolve("arrow.apk"); val web = open(release.url)
        try {
            web.inputStream.use { from -> file.outputStream().use { to ->
                val buffer = ByteArray(64 shl 10); var done = 0L
                while (true) {
                    ensureActive(); val n = from.read(buffer); if (n < 0) break
                    done += n; if (done > release.size) throw IOException("The file is longer than GitHub said.")
                    to.write(buffer, 0, n); progress(done.toFloat() / release.size)
                }
                if (done != release.size) throw IOException("The download broke off.")
            } }
            file
        } catch (e: Throwable) { file.delete(); throw e } finally { web.disconnect() }
    }
}
