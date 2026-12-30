package app.arrow

import android.graphics.Bitmap
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The computer's screen in memory, as 0xFFRRGGBB. One thread writes it. */
class Picture(val width: Int, val height: Int) {
    init { if (width !in 1..16384 || height !in 1..16384 || width.toLong() * height > 40_000_000) throw ScreenProblem("The computer sent a screen size Arrow can’t show.") }
    val pixels = IntArray(width * height) { 0xFF000000.toInt() }
    fun contains(x: Int, y: Int, w: Int, h: Int) = x >= 0 && y >= 0 && w >= 0 && h >= 0 && x + w <= width && y + h <= height
}
/** The part of a picture the graphics chip holds. Cut in pieces, so that a small change sends only a small piece. */
class Pieces(private val picture: Picture) {
    class Piece(val x: Int, val y: Int, val bitmap: Bitmap)
    private val across = (picture.width + SIZE - 1) / SIZE
    val all = (0 until picture.height step SIZE).flatMap { y -> (0 until picture.width step SIZE).map { x ->
        Piece(x, y, Bitmap.createBitmap(minOf(SIZE, picture.width - x), minOf(SIZE, picture.height - y), Bitmap.Config.ARGB_8888).apply { setHasAlpha(false); setHasMipMap(true) }) } }
    fun publish(x: Int, y: Int, w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        for (row in y / SIZE..(y + h - 1) / SIZE) for (column in x / SIZE..(x + w - 1) / SIZE) {
            val p = all[row * across + column]; val left = maxOf(x, p.x); val top = maxOf(y, p.y); val right = minOf(x + w, p.x + p.bitmap.width); val bottom = minOf(y + h, p.y + p.bitmap.height)
            p.bitmap.setPixels(picture.pixels, top * picture.width + left, picture.width, left - p.x, top - p.y, right - left, bottom - top)
        }
    }
    private companion object { const val SIZE = 512 }
}

class ScreenProblem(message: String, val wrongLogin: Boolean = false) : IOException(message)
/** The computer is there, but nothing answers on its screen port. */
class NoScreen : IOException("The computer doesn’t share its screen.")

enum class NamedKey { SHIFT, CTRL, ALT, CMD, ESC, TAB, ENTER, BACKSPACE, DELETE, INSERT, UP, DOWN, LEFT, RIGHT, HOME, END, PAGE_UP, PAGE_DOWN, F1, F2, F3, F4, F5, F6, F7, F8, F9, F10, F11, F12 }
sealed interface DeskKey { data class Char(val code: Int) : DeskKey; data class Named(val key: NamedKey) : DeskKey }

/** [buttons]: 1 is left, 2 is middle, 4 is right. */
sealed interface DeskInput {
    data class Pointer(val x: Int, val y: Int, val buttons: Int) : DeskInput
    /** Steps of the wheel. Positive is down and right. */
    data class Wheel(val x: Int, val y: Int, val across: Int, val down: Int) : DeskInput
    data class Key(val key: DeskKey, val down: Boolean) : DeskInput
    data class Clipboard(val text: String) : DeskInput
    /** Only this part of the picture is looked at, so only this part needs to travel. */
    data class Show(val x: Int, val y: Int, val width: Int, val height: Int) : DeskInput
}

/** What an engine tells the screen. Called on the engine's own thread. */
interface ScreenEvents {
    fun resized(picture: Picture); /** Each one is x, y, width and height. */ fun changed(places: List<IntArray>); fun clipboard(text: String)
    /** Where the monitors stand, when the picture holds more than one. */
    fun monitors(all: List<Monitor>) {}
    /** The shape of the pointer, when the computer leaves drawing it to us. */
    fun cursor(shape: Cursor) {}
}
/** In the computer's own measure, which can differ from the pixels of the picture. */
data class Monitor(val x: Int, val y: Int, val width: Int, val height: Int, val main: Boolean, /** Pixels for each unit: 2 on a Retina screen. */ val density: Float = 1f)
/** Where each monitor is in the picture at full size, in pixels. */
fun places(all: List<Monitor>): List<Rect> {
    // A sharp monitor takes more pixels, and pushes what stands to its right further along.
    // ponytail: with monitors of mixed sharpness the heights are a guess when they aren't level. Only seen side by side so far.
    val lefts = HashMap<Monitor, Float>()
    fun left(m: Monitor): Float = lefts.getOrPut(m) { all.filter { it.x + it.width <= m.x }.maxOfOrNull { left(it) + it.width * it.density } ?: 0f }
    val even = all.all { it.density == all[0].density }; val x = all.minOfOrNull { it.x } ?: 0; val top = all.minOfOrNull { it.y * it.density } ?: 0f
    return all.map { Rect(Offset(if (even) (it.x - x) * it.density else left(it), it.y * it.density - top), androidx.compose.ui.geometry.Size(it.width * it.density, it.height * it.density)) }
}
/** [x] and [y] are the place in it that points. */
class Cursor(val width: Int, val height: Int, val x: Int, val y: Int, val pixels: IntArray)

interface ScreenEngine {
    /** Logs in and shows the screen until it ends. Blocks. [connected] is called once the login worked. */
    fun run(user: String, password: CharArray, events: ScreenEvents, connected: () -> Unit)
    fun send(input: List<DeskInput>)
    fun close()
    /** How long to wait for a first picture, in steps of 0.7 seconds. */
    var patience: Int get() = 8; set(_) {}
    /** The same for the login. */
    var loginPatience: Int get() = 28; set(_) {}
}

/** What travels from the phone. Pointer moves that waited behind each other become one. */
fun merged(waiting: List<DeskInput>): List<DeskInput> = waiting.filterIndexed { i, it ->
    val next = waiting.getOrNull(i + 1); !(it is DeskInput.Pointer && next is DeskInput.Pointer && it.buttons == next.buttons && waiting.getOrNull(i - 1).let { before -> before is DeskInput.Pointer && before.buttons == it.buttons })
}

/** Ways around the desktop, for three-finger swipes and the keys above the keyboard. */
class DeskShortcut(val name: String, vararg val keys: DeskKey)
class DeskShortcuts(platform: Platform) {
    private fun n(key: NamedKey) = DeskKey.Named(key); private fun c(char: Char) = DeskKey.Char(char.code)
    private val mac = platform == Platform.MAC; private val win = platform == Platform.WINDOWS
    val left = if (mac) DeskShortcut("Desk", n(NamedKey.CTRL), n(NamedKey.LEFT)) else DeskShortcut("Desk", n(NamedKey.CTRL), n(if (win) NamedKey.CMD else NamedKey.ALT), n(NamedKey.LEFT))
    val right = if (mac) DeskShortcut("Desk", n(NamedKey.CTRL), n(NamedKey.RIGHT)) else DeskShortcut("Desk", n(NamedKey.CTRL), n(if (win) NamedKey.CMD else NamedKey.ALT), n(NamedKey.RIGHT))
    val overview = if (mac) DeskShortcut("Mission Control", n(NamedKey.CTRL), n(NamedKey.UP)) else if (win) DeskShortcut("Task View", n(NamedKey.CMD), n(NamedKey.TAB)) else DeskShortcut("Activities", n(NamedKey.CMD))
    val windows = if (mac) DeskShortcut("App windows", n(NamedKey.CTRL), n(NamedKey.DOWN)) else DeskShortcut("Show desktop", n(NamedKey.CMD), c('d'))
    val search = if (mac) DeskShortcut("Spotlight", n(NamedKey.CMD), c(' ')) else if (win) DeskShortcut("Start", n(NamedKey.CMD)) else DeskShortcut("Apps", n(NamedKey.CMD), c('a'))
    val switch = DeskShortcut("Switch app", n(if (mac) NamedKey.CMD else NamedKey.ALT), n(NamedKey.TAB))
    private val main = if (mac) NamedKey.CMD else NamedKey.CTRL
    val editing = listOf(DeskShortcut("Copy", n(main), c('c')), DeskShortcut("Paste", n(main), c('v')), DeskShortcut("Undo", n(main), c('z')), DeskShortcut("Find", n(main), c('f')))
}

/** Screen passwords the owner chose to save, encrypted with a key that never leaves the Keystore. Android never backs this folder up. */
class ScreenLogins(private val folder: File) {
    private fun file(id: String) = File(folder, "screen-" + id.filter { it.isLetterOrDigit() || it == '-' })
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).setUnlockedDeviceRequired(true).build())
        }.generateKey()
    }
    fun save(id: String, user: String, password: CharArray) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()); updateAAD(id.toByteArray()) }
        file(id).writeBytes(cipher.iv + cipher.doFinal((user + "\u0000" + String(password)).toByteArray()))
    }
    fun load(id: String): Pair<String, CharArray>? = try {
        val bytes = file(id).takeIf { it.exists() }?.readBytes() ?: return null
        val text = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12)); updateAAD(id.toByteArray()) }.doFinal(bytes, 12, bytes.size - 12).decodeToString()
        text.substringBefore('\u0000') to text.substringAfter('\u0000').toCharArray()
    } catch (_: java.security.GeneralSecurityException) { null } // Such as after the screen lock was removed. Ask again.
    fun forget(id: String) { file(id).delete() }
    private companion object { const val ALIAS = "arrow-screen" }
}

/** One open screen. It ends when its page closes. [open] runs off the main thread, after [ready]. */
class ScreenSession(private val scope: CoroutineScope, val computer: Computer, private val logins: ScreenLogins?, private val ready: suspend () -> Unit, private val openLive: suspend () -> Live? = { null }, /** The password that the setup file chose, which the computer itself can tell. */ private val ask: suspend () -> CharArray? = { null }, /** Ends the connection to the computer, so that the next one starts from nothing. */ private val drop: () -> Unit = {}, private val open: suspend () -> ScreenEngine) : ScreenEvents {
    sealed interface State { data object Connecting : State; data class NeedsLogin(val problem: String?) : State; data object Open : State; data object Off : State; data class Failed(val why: String) : State }
    var state by mutableStateOf<State>(State.Connecting); private set
    var picture by mutableStateOf<Picture?>(null); private set
    var pieces: Pieces? = null; private set
    /** Goes up with every change, so only the drawing repeats and nothing else. */
    val frame = mutableIntStateOf(0)
    var theirText by mutableStateOf<String?>(null); private set
    /** Both sides always hold the same text. */
    var sharesText by mutableStateOf(false)
    var onTheirText: (String) -> Unit = {}
    /** Where the pointer is, in pixels of the computer. */
    var pointer by mutableStateOf(Offset.Zero)
    val held = mutableStateListOf<NamedKey>()
    var monitors by mutableStateOf(emptyList<Monitor>()); private set
    /** The number of the monitor that fills the frame, or -1 for all of them. */
    var shown by mutableIntStateOf(-1); private set
    class Shape(val cursor: Cursor, val bitmap: Bitmap)
    var cursor by mutableStateOf<Shape?>(null); private set
    /** The Mac's screen as video, once it runs. Until then, and without it, the pieces show. */
    var live by mutableStateOf<Live?>(null); private set
    /** The monitor the video shows now, or -1. */
    var liveOn by mutableIntStateOf(-1); private set
    var muted by mutableStateOf(false); private set
    /** What the computer says when it can't send video. Empty when Arrow's program isn't there. */
    var liveProblem by mutableStateOf<String?>(null); private set
    private val liveIds = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    private var buttons = 0
    private var job: Job? = null
    /** Kept in memory while the page is open, so coming back from another app doesn't ask again. */
    private var login: Pair<String, CharArray>? = null
    private val waiting = ArrayList<DeskInput>(); private val signal = Object()

    fun start() {
        if (job?.isActive == true) return
        scope.launch {
            val known = login ?: withContext(Dispatchers.IO) { logins?.load(computer.id) } ?: if (logins == null) "" to CharArray(0) else null
            if (known != null) { connect(known.first, known.second, false); return@launch }
            val told = try { ask() } catch (e: CancellationException) { throw e } catch (_: Exception) { null } // Then the owner is asked.
            if (told != null) connect("", told, true) else state = State.NeedsLogin(null)
        }
    }
    fun connect(user: String, password: CharArray, save: Boolean) {
        job?.cancel(); state = State.Connecting; login = user to password
        job = scope.launch {
            try {
                for (attempt in 1..3) try { ready()
                withContext(Dispatchers.IO) {
                    // A Mac either sends it at once, or not at all on this connection.
                    val engine = open().apply { if (computer.platform == Platform.MAC) { loginPatience = 100; if (attempt < 3) patience = 2 } }
                    // Closing talks to the computer, so it happens here and never on the main thread.
                    try { runInterruptible { engine.run(user, password, this@ScreenSession) {
                        // Not being able to save is no reason to end a screen that works. It only asks again next time.
                        if (save) runCatching { logins?.save(computer.id, user, password) }
                        synchronized(signal) { waiting.clear() }; state = State.Open
                        this@launch.launch(Dispatchers.IO) { runInterruptible { forward(engine) } }
                        this@launch.launch(Dispatchers.IO) { watch() }
                    } } } finally { engine.close() }
                }; break
                } catch (e: NoPicture) {
                    ensureActive(); coroutineContext.cancelChildren(); state = State.Connecting
                    if (!e.answered) throw ScreenProblem(if (computer.platform == Platform.MAC) "The screen sharing of ${computer.name} doesn’t answer. After a crash, macOS keeps it off for up to 20 minutes. To use it now, turn Screen Sharing off and on in the Mac’s settings, under General, Sharing."
                        else "The screen sharing of ${computer.name} doesn’t answer. Restarting that computer usually helps.")
                    if (attempt == 3) throw ScreenProblem("${computer.name} sends no picture. Its display may be asleep. Move its mouse, then try again.")
                    if (attempt == 2) drop()
                }
                state = State.Failed("The screen was closed on ${computer.name}.")
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                ensureActive()
                state = when {
                    e is NoScreen -> State.Off
                    e is ScreenProblem && e.wrongLogin -> { forget(); State.NeedsLogin(e.message) }
                    e is ScreenProblem -> State.Failed(e.message!!)
                    else -> State.Failed(explain(e, computer.name))
                }
            } finally { coroutineContext.cancelChildren() }
        }
    }
    private fun forget() { login?.second?.fill('\u0000'); login = null; logins?.forget(computer.id) }
    /** Sends input the moment it comes. What piles up while the network is busy goes out together. */
    private fun forward(engine: ScreenEngine) {
        try { while (true) engine.send(merged(synchronized(signal) { while (waiting.isEmpty()) signal.wait(); waiting.toList().also { waiting.clear() } }))
        } catch (_: IOException) {} // The reading side notices too, and says so.
    }
    /** Video is a bonus: when it fails, the picture from screen sharing takes over again. */
    private suspend fun watch() {
        if (computer.platform == Platform.MAC) snapshotFlow { monitors }.first { it.isNotEmpty() }
        val opened = try { openLive() } catch (_: IOException) { null } ?: return
        try {
            opened.muted = muted; live = opened; liveProblem = null
            coroutineScope {
                val shows = launch { if (opened.video) snapshotFlow { monitors.getOrNull(shown) ?: monitors.singleOrNull() }.collect { m ->
                    if (m == null) stopVideo() else runCatching { liveIds[opened.show(m)] = monitors.indexOf(m) } } }
                try { runInterruptible { opened.run { id -> val on = liveIds[id] ?: -1; if (on != liveOn) { liveOn = on; look() } } } } finally { shows.cancel() }
            }
        } catch (e: IOException) { liveProblem = if (e is ScreenProblem) e.message else ""
        } finally { opened.close(); live = null; stopVideo() }
    }
    private fun stopVideo() { if (liveOn != -1) { liveOn = -1; look() } }
    /** Whether the video covers what the page shows now. */
    fun isLive() = live != null && liveOn >= 0 && (liveOn == shown || monitors.size == 1)
    fun mute(on: Boolean) { muted = on; live?.muted = on }
    fun send(vararg input: DeskInput) { if (state == State.Open) synchronized(signal) { waiting.addAll(input); signal.notify() } }

    override fun resized(picture: Picture) { pieces = Pieces(picture).also { it.publish(0, 0, picture.width, picture.height) }; this.picture = picture; pointer = area(picture).center; frame.intValue++; look() }
    override fun changed(places: List<IntArray>) { pieces?.let { for ((x, y, w, h) in places) it.publish(x, y, w, h) }; frame.intValue++ }
    override fun clipboard(text: String) { if (text.isNotEmpty() && text != theirText) { theirText = text; scope.launch { if (sharesText) onTheirText(text) } } }

    override fun monitors(all: List<Monitor>) {
        val sorted = all.sortedWith(compareBy({ it.x }, { it.y })); if (sorted == monitors) { look(); return } // Back after a break, on the same monitor.
        monitors = sorted; if (sorted.size > 1) show(sorted.indexOfFirst { it.main }.coerceAtLeast(0)) else shown = -1
    }
    /** The part of the picture that monitor [n] takes. */
    fun area(p: Picture, n: Int = shown): Rect {
        val whole = Rect(0f, 0f, p.width.toFloat(), p.height.toFloat()); val places = places(monitors); val m = places.getOrNull(n) ?: return whole
        val k = p.width / places.maxOf { it.right }; return Rect(m.left * k, m.top * k, m.right * k, m.bottom * k).intersect(whole)
    }
    private fun look() { picture?.let { val a = area(it).let { all -> if (isLive()) Rect(all.topLeft, androidx.compose.ui.geometry.Size(1f, 1f)) else all } // The video brings the rest.
        send(DeskInput.Show(a.left.toInt(), a.top.toInt(), a.width.toInt(), a.height.toInt())) } }
    fun show(monitor: Int) { shown = monitor; picture?.let { pointer = area(it).center }; look() }
    override fun cursor(shape: Cursor) { cursor = Shape(shape, Bitmap.createBitmap(shape.pixels, shape.width, shape.height, Bitmap.Config.ARGB_8888)) }

    /** With [crosses], going past the edge of one monitor leads to the next, as on a desk. */
    fun point(to: Offset, pressed: Int = buttons, crosses: Boolean = false) {
        val p = picture ?: return; buttons = pressed; var a = area(p)
        if (crosses && shown >= 0 && !a.contains(to)) monitors.indices.find { area(p, it).contains(to) }?.let { shown = it; a = area(p); look() }
        pointer = Offset(to.x.coerceIn(a.left, a.right - 1f), to.y.coerceIn(a.top, a.bottom - 1f)); send(DeskInput.Pointer(pointer.x.toInt(), pointer.y.toInt(), pressed))
    }
    fun click(button: Int = 1) { point(pointer, 0); point(pointer, button); point(pointer, 0) }
    fun wheel(across: Int, down: Int) { if (across != 0 || down != 0) send(DeskInput.Wheel(pointer.x.toInt(), pointer.y.toInt(), across, down)) }
    fun press(keys: List<DeskKey>) = send(*(keys.map { DeskInput.Key(it, true) } + keys.reversed().map { DeskInput.Key(it, false) }).toTypedArray())
    /** With the held keys, which are then let go. */
    fun tap(key: DeskKey) { press(held.map { DeskKey.Named(it) } + key); held.clear() }
    fun type(text: String) { var i = 0; while (i < text.length) { val code = text.codePointAt(i); i += Character.charCount(code); tap(if (code == 10) DeskKey.Named(NamedKey.ENTER) else DeskKey.Char(code)) } }
    /** Leaves the screen, but can start again. */
    fun pause() { job?.cancel(); job = null; cursor = null; held.clear(); buttons = 0 }
    fun close() { pause(); login?.second?.fill('\u0000'); login = null; picture = null; pieces = null }
}
/** Both ends of a connection that runs inside SSH. */
class Tunnel(val input: InputStream, val output: OutputStream, val close: () -> Unit)
