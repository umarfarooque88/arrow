package app.arrow

import android.app.Application
import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.compose.runtime.*
import androidx.core.content.FileProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.*
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.EnumSet

/** Paths look the same on every system: separated by `/`, as in `/C:/Users/Sam`. */
data class RemoteFile(val path: String, val kind: Kind, val size: Long = 0, val modified: Long = 0) {
    enum class Kind { FOLDER, FILE, LINK, OTHER }
    val name get() = path.substringAfterLast('/')
    val folder get() = parentOf(path)
}
fun parentOf(path: String) = path.substringBeforeLast('/').ifEmpty { "/" }
/** `null` when the name would lead anywhere but directly inside the folder. Names come from the computer, so don't trust them. */
fun inside(folder: String, name: String): String? =
    if (name.isEmpty() || name == "." || name == ".." || '/' in name || '\u0000' in name) null else folder.trimEnd('/') + "/" + name

/** Characters that hide or reorder text could make a file look like something else. */
private fun isHidden(c: Char) = c.isISOControl() || c.category == CharCategory.FORMAT
fun shownName(name: String) = name.filterNot(::isHidden)
/** A name that is safe on the phone and shows its real extension. */
fun localName(name: String): String {
    val safe = shownName(name.map { if (it in "/\\:") '_' else it }.joinToString("")).trim().trimStart('.', ' ').ifEmpty { "Download" }
    if (safe.toByteArray().size <= 200) return safe
    val end = safe.substringAfterLast('.', "").let { if (it.isEmpty() || it.length > 20) "" else ".$it" }
    var start = safe.dropLast(end.length)
    while ((start + end).toByteArray().size > 200) start = start.dropLast(1)
    return start.trimEnd { it.isSurrogate() } + end
}
/** Adds a number, as in `notes 2.txt`, until the name isn't taken. */
fun freeName(name: String, isTaken: (String) -> Boolean): String {
    val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
    return generateSequence(2) { it + 1 }.map { "${name.take(dot)} $it${name.drop(dot)}" }.first { !isTaken(it) }
}
/** What is wrong with a name the owner typed. Windows gives some characters a meaning: `a:b` is a hidden part of `a`. */
fun nameProblem(name: String, platform: Platform): String? {
    val forbidden = if (platform == Platform.WINDOWS) "/\\:*?\"<>|" else "/"
    return if (inside("/", name) == null || name.any { it in forbidden || isHidden(it) } || (platform == Platform.WINDOWS && (name.endsWith('.') || name.endsWith(' '))))
        "That name can’t be used. Leave out: " + forbidden.toList().joinToString(" ") else null
}
/** Macs and Windows see `A.txt` and `a.txt` as the same file. */
fun isTaken(name: String, taken: Collection<String>, platform: Platform) = taken.any { it.equals(name, ignoreCase = platform != Platform.LINUX) }

enum class Clash { KEEP_BOTH, REPLACE, SKIP }
/** The name to upload under, or `null` to leave the file out. */
fun uploadName(name: String, taken: Collection<String>, platform: Platform, choice: Clash): String? = when {
    !isTaken(name, taken, platform) || choice == Clash.REPLACE -> name
    choice == Clash.SKIP -> null
    else -> freeName(name) { isTaken(it, taken, platform) }
}

class FileProblem(message: String) : IOException(message)

interface FileStore {
    suspend fun home(): String
    suspend fun list(folder: String): List<RemoteFile>
    suspend fun read(path: String, limit: Int): ByteArray
    suspend fun download(path: String, to: OutputStream, progress: (Long) -> Unit)
    /** Without [replace] it fails when the name is taken. An interrupted upload never touches the old file. */
    suspend fun upload(from: InputStream, path: String, replace: Boolean, progress: (Long) -> Unit)
    suspend fun makeFolder(path: String)
    suspend fun rename(path: String, to: String)
    suspend fun delete(file: RemoteFile)
}

class SftpFiles(val client: SSHClient, private val platform: Platform) : FileStore {
    private val opening = Mutex()
    private var open: SFTPClient? = null
    private suspend fun <T> sftp(block: (SFTPClient) -> T): T = withContext(Dispatchers.IO) {
        val sftp = opening.withLock { open ?: client.newSFTPClient().also { open = it } }
        try { runInterruptible { block(sftp) } } catch (e: SFTPException) {
            throw FileProblem(when (e.statusCode) {
                Response.StatusCode.NO_SUCH_FILE, Response.StatusCode.NO_SUCH_PATH -> "It’s no longer there."
                Response.StatusCode.PERMISSION_DENIED -> if (platform == Platform.MAC) "The Mac didn’t allow that. For Desktop, Documents and Downloads, turn on “Allow full disk access for remote users” under Remote Login in its settings."
                    else "Your account isn’t allowed to do that."
                Response.StatusCode.FILE_ALREADY_EXISTS -> "That name is already taken."
                Response.StatusCode.DIR_NOT_EMPTY -> "The folder isn’t empty."
                Response.StatusCode.NO_SPACE_ON_FILESYSTEM -> "The computer’s disk is full."
                Response.StatusCode.CONNECITON_LOST, Response.StatusCode.NO_CONNECTION -> { opening.withLock { if (open === sftp) open = null }; throw Unreachable(e) } // The next try starts anew.
                else -> if (!client.isConnected) throw Unreachable(e) else "The computer couldn’t do that."
            })
        }
    }
    override suspend fun home() = sftp { it.canonicalize(".") }
    override suspend fun list(folder: String) = sftp { sftp ->
        sftp.ls(folder).mapNotNull { info ->
            val a = info.attributes; val path = inside(folder, info.name) ?: return@mapNotNull null
            RemoteFile(path, when (a.type) { FileMode.Type.DIRECTORY -> RemoteFile.Kind.FOLDER; FileMode.Type.REGULAR -> RemoteFile.Kind.FILE
                FileMode.Type.SYMLINK -> RemoteFile.Kind.LINK; else -> RemoteFile.Kind.OTHER }, a.size, a.mtime * 1000)
        }
    }
    override suspend fun read(path: String, limit: Int) = sftp { sftp ->
        sftp.open(path).use { file -> file.ReadAheadRemoteFileInputStream(IN_FLIGHT, 0, limit.toLong()).use { it.readNBytesCompat(limit) } }
    }
    override suspend fun download(path: String, to: OutputStream, progress: (Long) -> Unit) = sftp { sftp ->
        sftp.open(path).use { file -> file.ReadAheadRemoteFileInputStream(IN_FLIGHT).use { copy(it, to, progress) } }
    }
    override suspend fun upload(from: InputStream, path: String, replace: Boolean, progress: (Long) -> Unit) = sftp { sftp ->
        val old = sftp.statExistence(path)
        if (old != null && !replace) throw FileProblem("That name is already taken.")
        if (old?.type == FileMode.Type.DIRECTORY) throw FileProblem("A folder has that name.")
        val part = inside(parentOf(path), ".arrow-${java.util.UUID.randomUUID()}.part")!!
        var done = false
        try {
            sftp.open(part, EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL)).use { file -> file.RemoteFileOutputStream(0, IN_FLIGHT).use { copy(from, it, progress) } }
            if (old != null && platform != Platform.WINDOWS) sftp.setattr(part, FileAttributes.Builder().withPermissions(old.mode.permissionsMask).build())
            if (old == null) sftp.rename(part, path) else sftp.rename(part, path, EnumSet.of(RenameFlags.OVERWRITE))
            done = true
        } finally { if (!done) { Thread.interrupted(); runCatching { sftp.rm(part) } } }
    }
    override suspend fun makeFolder(path: String) = sftp { if (it.statExistence(path) != null) throw FileProblem("That name is already taken."); it.mkdir(path) }
    override suspend fun rename(path: String, to: String) = sftp {
        // Changing only capitals finds the file itself on a Mac or Windows.
        if (!path.equals(to, ignoreCase = true) && it.statExistence(to) != null) throw FileProblem("A file with this name is already here.")
        it.rename(path, to)
    }
    override suspend fun delete(file: RemoteFile) = sftp {
        if (file.kind != RemoteFile.Kind.FOLDER) it.rm(file.path)
        else if (it.ls(file.path).isNotEmpty()) throw FileProblem("The folder isn’t empty. Delete what is in it first.") else it.rmdir(file.path)
    }
    private fun copy(from: InputStream, to: OutputStream, progress: (Long) -> Unit) {
        val buffer = ByteArray(32 shl 10); var total = 0L
        while (true) {
            if (Thread.interrupted()) throw InterruptedException()
            val n = from.read(buffer); if (n < 0) return
            to.write(buffer, 0, n); total += n; progress(total)
        }
    }
    /** Pieces on their way at once, so a slow answer doesn't slow the whole transfer. */
    private companion object { const val IN_FLIGHT = 64 }
}
fun InputStream.readNBytesCompat(limit: Int): ByteArray {
    val out = ByteArray(limit); var n = 0
    while (n < limit) { val r = read(out, n, limit - n); if (r < 0) break; n += r }
    return out.copyOf(n)
}

/** Looks for a name in a folder and everything in it. SFTP can't search, so the computer does. */
fun findScript(platform: Platform, folder: String, text: String) = if (platform == Platform.WINDOWS) Script(platform, """
${'$'}p=[Management.Automation.WildcardPattern]::Escape(${psQuote(text)})
Get-ChildItem -LiteralPath ${psQuote(windowsPath(folder))} -Recurse -ErrorAction SilentlyContinue | Where-Object { ${'$'}_.Name -like "*${'$'}p*" } | Select-Object -First 200 | ForEach-Object {
if(${'$'}_.PSIsContainer){'d'+${'$'}_.FullName}else{'f'+${'$'}_.FullName} }
""", seconds = 60) else {
    val pattern = shQuote("*" + text.replace(Regex("[\\\\*?\\[\\]]")) { "\\" + it.value } + "*")
    val base = "find ${shQuote(folder.trimEnd('/') + "/")} -name '.?*' -prune -o -iname $pattern"
    Script(platform, "$base -type d -print 2>/dev/null | head -n 100 | sed 's/^/d/'\n$base ! -type d -print 2>/dev/null | head -n 100 | sed 's/^/f/'\n", seconds = 60)
}
private fun windowsPath(path: String) = path.trimStart('/').replace('/', '\\').let { if (it.endsWith(':')) "$it\\" else it }
fun parseFound(platform: Platform, output: Output): List<RemoteFile> = output.lines.mapNotNull { line ->
    val path = line.drop(1).let { if (platform == Platform.WINDOWS) "/" + it.replace('\\', '/') else it.replace("//", "/") }
    if (!path.startsWith("/")) null else when (line[0]) { 'd' -> RemoteFile(path, RemoteFile.Kind.FOLDER); 'f' -> RemoteFile(path, RemoteFile.Kind.FILE, -1); else -> null }
}.toList()

enum class FileType { IMAGE, MEDIA, PDF, TABLE, TEXT, OTHER }
fun typeOf(name: String) = when (name.substringAfterLast('.', "").lowercase()) {
    "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif" -> FileType.IMAGE
    "mp4", "mov", "m4v", "webm", "mkv", "3gp", "mp3", "m4a", "wav", "ogg", "opus", "flac", "aac" -> FileType.MEDIA
    "pdf" -> FileType.PDF
    "csv", "tsv" -> FileType.TABLE
    "zip", "gz", "7z", "rar", "dmg", "iso", "exe", "msi", "pkg", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "pages", "numbers", "key" -> FileType.OTHER
    else -> FileType.TEXT // Read as text only when it turns out to be text.
}
fun parseTable(text: String, separator: Char, rows: Int = 500): List<List<String>> {
    val table = mutableListOf<List<String>>(); var row = mutableListOf<String>(); val cell = StringBuilder(); var quoted = false; var i = 0
    fun endRow() { row.add(cell.toString()); cell.clear(); if (row.any { it.isNotEmpty() }) table.add(row); row = mutableListOf() }
    while (i < text.length && table.size < rows) {
        val c = text[i++]
        when {
            quoted && c == '"' && text.getOrNull(i) == '"' -> { cell.append('"'); i++ }
            c == '"' -> quoted = !quoted
            quoted -> cell.append(c)
            c == separator -> { row.add(cell.toString()); cell.clear() }
            c == '\n' -> endRow()
            c != '\r' -> cell.append(c)
        }
    }
    if (table.size < rows) endRow()
    return table
}

class Transfer(val name: String, val up: Boolean) {
    var done by mutableLongStateOf(0L); var total by mutableLongStateOf(-1L)
    /** "Done", or what went wrong. `null` while it waits or runs. */
    var result by mutableStateOf<String?>(null)
}
class ClashQuestion(val name: String, val others: Int, val canReplace: Boolean) { val answer = CompletableDeferred<Pair<Clash, Boolean>>() }

/** The files of one computer. It lives outside the screen, so transfers go on when you look at something else. */
class FilesModel(private val app: Application, private val scope: CoroutineScope, val computer: Computer,
    private val store: suspend () -> FileStore, private val find: suspend (Script) -> Output) {
    var folder by mutableStateOf<String?>(null); private set
    var files by mutableStateOf<List<RemoteFile>>(emptyList()); private set
    var loading by mutableStateOf(false); private set
    var problem by mutableStateOf<String?>(null)
    var hidden by mutableStateOf(false)
    var search by mutableStateOf("")
    /** What a search in all folders found, or `null` when only this folder shows. */
    var found by mutableStateOf<List<RemoteFile>?>(null)
    val transfers = mutableStateListOf<Transfer>()
    var question by mutableStateOf<ClashQuestion?>(null); private set
    private var loadJob: Job? = null; private val transferJobs = mutableSetOf<Job>()
    private val turn = Mutex()

    val shown get() = found ?: files.filter { (hidden || !it.name.startsWith(".")) && it.name.contains(search.trim(), ignoreCase = true) }

    fun show(path: String? = folder) {
        loadJob?.cancel(); loading = true; problem = null
        loadJob = scope.launch {
            try {
                val files = store(); val at = path ?: files.home()
                val list = files.list(at).sortedWith(compareBy<RemoteFile> { it.kind != RemoteFile.Kind.FOLDER }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
                if (at != folder) { search = ""; found = null; folder?.let { trail.add(it) } }
                this@FilesModel.files = list; folder = at
            } catch (e: CancellationException) { throw e } catch (e: Exception) { problem = say(e) }
            loading = false
        }
    }
    /** The phone's back key goes back through the folders first. */
    private val trail = mutableStateListOf<String>()
    val canGoUp get() = trail.isNotEmpty()
    fun goUp() { val last = trail.removeAt(trail.lastIndex); folder = null; show(last) }
    private fun say(e: Exception) = if (e is FileProblem) e.message!! else explain(e, computer.name)

    fun findEverywhere() {
        val at = folder ?: return; val text = search.trim(); if (text.isEmpty()) return
        loadJob?.cancel(); loading = true; problem = null
        loadJob = scope.launch {
            try { found = parseFound(computer.platform, find(findScript(computer.platform, at, text))) } catch (e: CancellationException) { throw e } catch (e: Exception) { problem = say(e) }
            loading = false
        }
    }
    /** Runs one change, then shows the folder again. Returns what went wrong. */
    suspend fun change(block: suspend FileStore.() -> Unit): String? = try { store().block(); show(); null } catch (e: CancellationException) { throw e } catch (e: Exception) { say(e) }

    /** A link can lead to a folder or a file. Only trying tells. */
    fun follow(link: RemoteFile, onFile: () -> Unit) { scope.launch { try { store().list(link.path); show(link.path) } catch (_: IOException) { onFile() } } }

    fun upload(uris: List<Uri>) {
        val at = folder ?: return; if (uris.isEmpty()) return
        val batch = uris.map { uri ->
            var name = uri.lastPathSegment ?: "Upload"; var size = -1L
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst()) { it.getString(0)?.let { n -> name = n }; if (!it.isNull(1)) size = it.getLong(1) }
            }
            uri to Transfer(localName(name), true).apply { total = size }
        }
        begin(batch.map { it.second }) {
            val store = store(); val here = store.list(at); val taken = here.map { it.name }.toMutableList(); var all: Clash? = null
            for ((index, item) in batch.withIndex()) {
                val (uri, transfer) = item; var choice = all ?: Clash.KEEP_BOTH
                val canReplace = here.none { it.kind == RemoteFile.Kind.FOLDER && isTaken(it.name, listOf(transfer.name), computer.platform) }
                if (isTaken(transfer.name, taken, computer.platform) && (all == null || (all == Clash.REPLACE && !canReplace))) {
                    val q = ClashQuestion(transfer.name, batch.size - index - 1, canReplace); question = q
                    try { val (answer, forAll) = q.answer.await(); choice = answer; if (forAll) all = answer } finally { question = null }
                }
                val name = uploadName(transfer.name, taken, computer.platform, choice)
                if (name == null) { transfer.result = "Skipped"; continue }
                val replaces = choice == Clash.REPLACE && isTaken(name, taken, computer.platform)
                attempt(transfer) { (app.contentResolver.openInputStream(uri) ?: throw FileProblem("The phone couldn’t open it.")).use { store.upload(it, inside(at, name)!!, replaces) { n -> transfer.done = n } } }
                taken.add(name)
            }
            if (folder == at) show()
        }
    }

    fun save(file: RemoteFile) {
        val transfer = Transfer(localName(file.name), false).apply { total = file.size }
        begin(listOf(transfer)) {
            attempt(transfer) {
                val resolver = app.contentResolver; val values = ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, transfer.name); put(MediaStore.Downloads.IS_PENDING, 1) }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw FileProblem("The phone couldn’t save it.")
                var done = false
                try {
                    resolver.openOutputStream(uri)!!.use { store().download(file.path, it) { n -> transfer.done = n } }
                    values.clear(); values.put(MediaStore.Downloads.IS_PENDING, 0); resolver.update(uri, values, null, null); done = true
                } finally { if (!done) resolver.delete(uri, null, null) }
            }
        }
    }
    /** Downloads a copy that another app may read, and hands it over. */
    fun share(file: RemoteFile, open: (Uri) -> Unit) {
        val transfer = Transfer(localName(file.name), false).apply { total = file.size }
        begin(listOf(transfer)) { attempt(transfer) { val copy = copy(file, "shared") { transfer.done = it }; open(FileProvider.getUriForFile(app, app.packageName + ".files", copy)) } }
    }
    suspend fun copy(file: RemoteFile, place: String, progress: (Long) -> Unit = {}): File {
        val target = File(app.cacheDir, place).apply { mkdirs() }.resolve(localName(file.name))
        try { target.outputStream().use { store().download(file.path, it, progress) } } catch (e: Throwable) { target.delete(); throw e }
        return target
    }
    suspend fun read(file: RemoteFile, limit: Int) = store().read(file.path, limit)

    private suspend fun attempt(transfer: Transfer, block: suspend () -> Unit) {
        transfer.result = try { block(); "Done" } catch (e: CancellationException) { throw e } catch (e: Exception) { say(e) }
    }
    private fun begin(batch: List<Transfer>, block: suspend () -> Unit) {
        if (transfers.all { it.result != null }) transfers.clear()
        transfers.addAll(batch)
        val job = scope.launch { turn.withLock { try { Notices.working(app) { block() }; tell(batch) } catch (e: CancellationException) { throw e } catch (e: Exception) { batch.forEach { if (it.result == null) it.result = say(e) } } } }
        transferJobs.add(job); job.invokeOnCompletion { scope.launch { transferJobs.remove(job); batch.forEach { if (it.result == null) it.result = "Stopped" } } }
    }
    private fun tell(batch: List<Transfer>) {
        val failed = batch.filter { it.result != "Done" && it.result != "Skipped" }; val one = batch.singleOrNull(); val up = batch.first().up
        Notices.show(app, Notice.FILES, computer.id, if (failed.isNotEmpty()) (if (up) "Upload to" else "Download from") + " ${computer.name} failed" else if (up) "Uploaded to ${computer.name}" else "Downloaded from ${computer.name}",
            if (failed.isNotEmpty()) failed.joinToString("\n", limit = 3) { "${it.name}: ${it.result}" } else one?.name ?: "${batch.size} files")
    }
    fun stop() { transferJobs.toList().forEach { it.cancel() } }
    fun close() { stop(); loadJob?.cancel() }
}
