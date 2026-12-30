package app.arrow

import kotlinx.coroutines.delay
import kotlin.random.Random

/** Sample computers that need no network. They answer with the text real ones print, so the same code reads it. */
class DemoComputers : Computers {
    override suspend fun run(computer: Computer, script: Script): Output {
        delay(120)
        if ("arrow:done" in script.text) { if ("socket" in script.text.lowercase()) away -= "TV box"; return Output("arrow:started\narrow:done\n", "", 0) }
        return Output(when (script) {
            processScript(Platform.MAC), processScript(Platform.LINUX), processScript(Platform.WINDOWS) -> processes(computer.platform)
            healthScript(Platform.MAC) -> mac(if (computer.name == "Travel MacBook") 64 else null)
            healthScript(Platform.LINUX) -> LINUX
            healthScript(Platform.WINDOWS) -> """{"cpu":82,"memoryTotal":33554432,"memoryFree":9437184,"uptime":266400,"diskTotal":2000398934016,"diskFree":412316860416}"""
            else -> typed(script)
        }, "", 0)
    }
    override suspend fun isReachable(computer: Computer) = computer.name !in away
    override fun isConnected(computer: Computer) = computer.name !in away
    private var away = setOf("Workshop PC", "TV box")
    override fun disconnect(id: String) {}

    private fun processes(platform: Platform): String {
        val all = listOf(Triple("Final Cut Pro", 212, 9_400_000L), Triple("ffmpeg", 96, 1_100_000L), Triple("Safari", 14, 3_200_000L), Triple("WindowServer", 9, 820_000L), Triple("Mail", 1, 540_000L), Triple("sshd", 0, 12_000L))
        return if (platform == Platform.WINDOWS) all.withIndex().joinToString(",", """{"processes":[""", "]}") { (i, p) -> """{"id":${900 + i},"name":"${p.first}","start":"1","memory":${p.third * 1024},"cpu":${p.second}}""" }
        else if (platform == Platform.MAC) all.withIndex().joinToString("\n") { (i, p) -> "${900 + i} Mon Dec 1 08:00:00 2026 ${p.second}.0 ${p.third} /Applications/${p.first}" }
        else { fun stat(i: Int, p: Triple<String, Int, Long>, t: Int) = "${900 + i} (${p.first}) S 1 1 1 0 -1 0 0 0 0 0 $t 0 0 0 20 0 1 0 555 1000 ${p.third / 4} 0"
            "page 4096\nprocessors 1\nsample cpu 0 0 0 0 0\n" + all.withIndex().joinToString("\n") { (i, p) -> stat(i, p, 0) } + "\nsample cpu 100 0 0 0 0\n" + all.withIndex().joinToString("\n") { (i, p) -> stat(i, p, p.second) } }
    }

    private fun typed(script: Script): String {
        val all = script.text + (script.input?.decodeToString() ?: "")
        val mark = Regex("folder-[0-9a-f-]+:").find(all)?.value ?: throw UnexpectedOutput()
        val answer = if ("df -h" in all) DF else "This is a sample computer, so nothing ran. The output shows here."
        return "$answer\n$mark/Users/sam\n"
    }

    override suspend fun screen(computer: Computer): ScreenEngine = DemoScreen()
    override suspend fun files(computer: Computer): FileStore = stores.getOrPut(computer.id) { DemoFiles() }
    private val stores = mutableMapOf<String, DemoFiles>()

    /** Repeats what is typed, and knows two commands. */
    override suspend fun shell(computer: Computer, session: TerminalSession) {
        fun show(text: String) = text.replace("\n", "\r\n").toByteArray().let { session.show(it, it.size) }
        val prompt = "\u001b[1;34msam@${computer.name.lowercase().replace(' ', '-')}\u001b[0m ~ % "
        delay(200); session.connected = true
        show("Sample shell. Try df -h, seq 200, less or link.\n$prompt")
        val line = StringBuilder()
        var top = 0 // Above 0 while the sample of `less` shows, which scrolls by itself.
        fun page() = show("\u001b[H\u001b[2J" + (top until top + 20).joinToString("\n") { "Line $it" } + "\n(q to close)")
        for (item in session.input) if (item is ToShell.Keys) if (top > 0) {
            when (item.bytes.decodeToString()) { "\u001b[A" -> { top = maxOf(1, top - 1); page() }; "\u001b[B" -> { top++; page() }; "q" -> { top = 0; show("\u001b[?1049l$prompt") } }
        } else for (char in item.bytes.decodeToString()) when {
            char == '\r' -> {
                when (line.toString().trim()) {
                    "" -> show("\n")
                    "df -h" -> show("\n$DF\n")
                    "link" -> show("\nhttps://example.com/build/64\n")
                    "exit" -> return
                    "less" -> { line.clear(); top = 1; show("\n\u001b[?1049h"); page(); continue }
                    "seq 200" -> show("\n" + (1..200).joinToString("") { "$it\n" })
                    else -> show("\nThis is a sample computer, so nothing ran.\n")
                }
                line.clear(); show(prompt)
            }
            char == '\u007f' -> if (line.isNotEmpty()) { line.deleteCharAt(line.lastIndex); show("\b \b") }
            !char.isISOControl() -> { line.append(char); show(char.toString()) }
        }
    }

    private fun mac(battery: Int?) = """
CPU usage: 20.0% user, 14.0% sys, ${66 + Random.nextInt(-4, 5)}.0% idle
memory 68719476736
Mach Virtual Memory Statistics: (page size of 16384 bytes)
Pages wired down:                             655360.
Pages purgeable:                              0.
Anonymous pages:                              1703936.
Pages occupied by compressor:                 327680.
disk /dev/disk3s5 1953125000 781250000 1171875000 40% /System/Volumes/Data
boot { sec = 1000000, usec = 0 }
now 1950400
""" + if (battery != null) " -InternalBattery-0 (id=1)\t$battery%; discharging; 5:25 remaining present: true\n" else ""

    companion object {
        private const val DF = "Filesystem   Size  Used Avail\n/dev/disk3   2.0T  800G  1.2T"
        private const val LINUX = """before cpu 100 0 50 1000 50 0 0 0 0 0
after cpu 104 0 52 1090 54 0 0 0 0 0
MemTotal: 8000000 kB
MemAvailable: 5600000 kB
uptime 3801600
disk /dev/md0 11718750000 7031250000 4687500000 60% /
"""
        private fun sample(name: String, platform: Platform, drawing: String, mac: String? = null) = Computer(
            id = "demo-$name", name = name, address = name.lowercase().replace(' ', '-') + ".example.ts.net", user = "sam", platform = platform,
            screen = if (drawing == "nas") null else ScreenMethod(if (platform == Platform.WINDOWS) ScreenKind.RDP else ScreenKind.VNC, if (platform == Platform.WINDOWS) 3389 else 5900),
            drawing = drawing, mac = mac, wakeThrough = mac?.let { "demo-Attic NAS" }, pins = setOf("SHA256:" + "A".repeat(43)))
        val SAVED = Saved(listOf(
            sample("Travel MacBook", Platform.MAC, "macbook"), sample("Studio", Platform.MAC, "mac-studio"),
            sample("Render box", Platform.WINDOWS, "desktop-pc"), sample("Attic NAS", Platform.LINUX, "nas"),
            sample("Workshop PC", Platform.WINDOWS, "laptop"), sample("TV box", Platform.LINUX, "mini-pc", "02:00:00:aa:bb:cc"),
        ), "demo-Travel MacBook", listOf(SavedCommand(name = "Free disk space", command = "df -h"), SavedCommand(name = "Pull and build", command = "git pull && make site", folder = "~/site", ask = true)))
    }
}

/** A few files in memory. Uploads, renames and deletes work until the demo ends. */
class DemoFiles : FileStore {
    private val files = java.util.TreeMap<String, ByteArray?>().apply {
        val home = "/Users/sam"
        for (folder in listOf("/Users", home, "$home/Ferry film", "$home/Ferry film/Audio", "$home/Ferry film/Exports", "$home/Documents")) put(folder, null)
        put("$home/Ferry film/Lemons.png", picture())
        put("$home/Ferry film/Shot list.csv", "Scene,Shot,Length\n1,Harbour at dawn,0:21\n2,\"Ferry, wide\",0:34\n3,Lemons on deck,0:09\n".toByteArray())
        put("$home/Ferry film/render.log", (1..60).joinToString("\n") { "[14:%02d:58] frame %d of 530".format(it % 60, it * 8) }.toByteArray())
        put("$home/Documents/Notes.txt", "These files are samples. They live only in this demo.\n".toByteArray())
    }
    private fun picture(): ByteArray {
        val image = android.graphics.Bitmap.createBitmap(640, 480, android.graphics.Bitmap.Config.ARGB_8888); val canvas = android.graphics.Canvas(image); val paint = android.graphics.Paint(1)
        canvas.drawColor(0xFFCFDAFA.toInt()); paint.color = 0xFF7789C3.toInt()
        for ((x, y) in listOf(180f to 250f, 330f to 200f, 460f to 290f)) canvas.drawOval(x - 80, y - 55, x + 80, y + 55, paint)
        return java.io.ByteArrayOutputStream().also { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }
    private fun bytes(path: String) = files[path] ?: throw FileProblem("It’s no longer there.")
    override suspend fun home() = "/Users/sam/Ferry film"
    override suspend fun list(folder: String): List<RemoteFile> {
        delay(120); if (folder != "/" && (folder !in files || files[folder] != null)) throw FileProblem("It’s no longer there.")
        return files.filterKeys { parentOf(it) == folder }.map { (path, bytes) -> RemoteFile(path, if (bytes == null) RemoteFile.Kind.FOLDER else RemoteFile.Kind.FILE, bytes?.size?.toLong() ?: 0) }
    }
    override suspend fun read(path: String, limit: Int) = bytes(path).let { it.copyOf(minOf(limit, it.size)) }
    override suspend fun download(path: String, to: java.io.OutputStream, progress: (Long) -> Unit) { val b = bytes(path); delay(400); to.write(b); progress(b.size.toLong()) }
    override suspend fun upload(from: java.io.InputStream, path: String, replace: Boolean, progress: (Long) -> Unit) {
        if (path in files && !replace) throw FileProblem("That name is already taken.")
        // ponytail: samples stay in memory, so only their first 5 MB are kept.
        val b = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { val all = ByteArray(5 shl 20); var n = 0; while (n < all.size) { val r = from.read(all, n, all.size - n); if (r < 0) break; n += r }; all.copyOf(n) }
        delay(400); progress(b.size.toLong()); files[path] = b
    }
    override suspend fun makeFolder(path: String) { if (path in files) throw FileProblem("That name is already taken."); files[path] = null }
    override suspend fun rename(path: String, to: String) {
        if (to in files) throw FileProblem("A file with this name is already here.")
        files.keys.filter { it == path || it.startsWith("$path/") }.forEach { files[to + it.removePrefix(path)] = files.remove(it) }
    }
    override suspend fun delete(file: RemoteFile) { if (files.keys.any { it.startsWith(file.path + "/") }) throw FileProblem("The folder isn’t empty. Delete what is in it first."); files.remove(file.path) }
}

/** A desktop with a week in a calendar. It moves windows for no one, but shows where you click and what you type. */
class DemoScreen : ScreenEngine {
    private val picture = Picture(2880, 900); private val inputs = java.util.concurrent.LinkedBlockingQueue<DeskInput>()
    private fun box(x: Int, y: Int, w: Int, h: Int, color: Long) { for (row in maxOf(0, y) until minOf(900, y + h)) picture.pixels.fill(color.toInt(), row * 2880 + maxOf(0, x), row * 2880 + minOf(2880, x + w)) }
    override fun run(user: String, password: CharArray, events: ScreenEvents, connected: () -> Unit) {
        box(0, 0, 1440, 900, 0xFFA9BCEB); box(0, 0, 1440, 26, 0xFFE8EDFB); box(120, 90, 1200, 700, 0xFFFBFCFF); box(120, 90, 1200, 44, 0xFFDDE3F2)
        for (day in 0..6) { box(120 + day * 171, 134, 1, 656, 0xFFDDE3F2); box(140 + day * 171, 150, 60, 10, 0xFF4E6099); box(128 + day * 171, 190 + (day * 97) % 260, 154, 70 + (day * 53) % 120, if (day % 2 == 0) 0xFFCFDAFA else 0xFF7789C3) }
        for (hour in 1..10) box(120, 134 + hour * 60, 1200, 1, 0xFFDDE3F2)
        // The second monitor shows a page of text.
        box(1440, 0, 1440, 900, 0xFF2B396C); box(1440, 0, 1440, 26, 0xFFE8EDFB); box(1800, 70, 720, 830, 0xFFFBFCFF); for (line in 0..17) box(1870, 130 + line * 40, if (line % 5 == 4) 300 else 580, 12, if (line == 0) 0xFF202D8F else 0xFFA3B0D5)
        connected(); events.resized(picture); var typed = 0
        events.monitors(listOf(Monitor(0, 0, 1440, 900, true), Monitor(1440, 0, 1440, 900, false)))
        while (true) when (val i = inputs.take()) {
            is DeskInput.Pointer -> if (i.buttons != 0) { box(i.x - 6, i.y - 6, 12, 12, if (i.buttons == 1) 0xFF202D8F else 0xFF4E6099); val x = maxOf(0, i.x - 6); val y = maxOf(0, i.y - 6); events.changed(listOf(intArrayOf(x, y, minOf(12, 2880 - x), minOf(12, 900 - y)))) }
            is DeskInput.Key -> if (i.down && i.key is DeskKey.Char) { box(140 + typed % 100 * 11, 750, 8, 14, 0xFF202D8F); events.changed(listOf(intArrayOf(140 + typed++ % 100 * 11, 750, 8, 14))) }
            is DeskInput.Clipboard -> events.clipboard(i.text)
            else -> {}
        }
    }
    override fun send(input: List<DeskInput>) { inputs.addAll(input) }
    override fun close() {}
}
