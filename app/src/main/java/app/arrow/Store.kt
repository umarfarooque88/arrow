package app.arrow

import android.util.AtomicFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

@Serializable data class Saved(val computers: List<Computer> = emptyList(), val lastUsed: String? = null, val commands: List<SavedCommand> = emptyList())

private val json = Json { ignoreUnknownKeys = true }

/** One small file, in a folder Android never backs up. It holds no secret. */
class Store(folder: File) {
    private val file = AtomicFile(File(folder, "computers.json"))

    // A damaged file must not be mistaken for "no computers" and overwritten, so that fails loudly.
    fun load(): Saved = if (!file.baseFile.exists()) Saved() else json.decodeFromString(file.readFully().decodeToString())

    @Synchronized fun save(saved: Saved) {
        val out = file.startWrite()
        try { out.write(json.encodeToString(saved).encodeToByteArray()); file.finishWrite(out) }
        catch (e: Exception) { file.failWrite(out); throw e }
    }
}
