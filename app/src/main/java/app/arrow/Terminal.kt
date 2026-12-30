package app.arrow

import android.graphics.Color.parseColor
import androidx.compose.runtime.*

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.connectbot.terminal.ModifierManager
import org.connectbot.terminal.TerminalEmulatorFactory
import java.io.IOException
import java.net.URI
import java.util.UUID

/** What goes to a running shell, in the order it happened. */
sealed interface ToShell {
    class Keys(val bytes: ByteArray) : ToShell
    class Size(val columns: Int, val rows: Int) : ToShell
}

/** Ctrl and Alt on the key row: a tap holds one for the next key, a second tap keeps it, a third lets go. */
class HeldKeys : ModifierManager {
    enum class Held { NO, ONCE, KEPT }
    var ctrl by mutableStateOf(Held.NO); var alt by mutableStateOf(Held.NO)
    fun next(now: Held) = Held.entries[(now.ordinal + 1) % 3]
    /** The numbers the terminal library uses: 2 is Alt, 4 is Ctrl. */
    val mask get() = (if (isAltActive()) 2 else 0) + (if (isCtrlActive()) 4 else 0)
    override fun isCtrlActive() = ctrl != Held.NO
    override fun isAltActive() = alt != Held.NO
    override fun isShiftActive() = false
    override fun clearTransients() { if (ctrl == Held.ONCE) ctrl = Held.NO; if (alt == Held.ONCE) alt = Held.NO }
}

/** One interactive shell. It lives outside the screen, so leaving and turning the phone don't end it. */
class TerminalSession(private val scope: CoroutineScope, private val computer: Computer, private val open: suspend (TerminalSession) -> Unit) {
    val input = Channel<ToShell>(Channel.UNLIMITED)
    val held = HeldKeys()
    /** `null` while it runs. */
    var ended by mutableStateOf<String?>(null); private set
    var connected by mutableStateOf(false)
    /** Text a program wants on the phone's clipboard. The owner decides. */
    var copy by mutableStateOf<String?>(null)
    private val filter = OutputFilter()
    val emulator = TerminalEmulatorFactory.create(
        onKeyboardInput = { input.trySend(ToShell.Keys(it)) },
        onResize = { input.trySend(ToShell.Size(it.columns, it.rows)) },
        onClipboardCopy = { if (it.isNotEmpty() && it.length <= OutputFilter.CLIPBOARD) copy = it },
        autoDetectUrls = true, maxScrollbackLines = 5_000,
    )
    private val job = scope.launch {
        ended = try { open(this@TerminalSession); "The session on ${computer.name} ended." } catch (e: CancellationException) { throw e
        } catch (e: Exception) { explain(e, computer.name) }
    }
    /** Whether the program on screen scrolls by itself, as `less`, `vim` and `tmux` do. Otherwise the terminal's own history scrolls. */
    val scrollsItself get() = filter.modes.any { it in FULL_SCREEN || it in MOUSE }
    fun wheel(up: Boolean, column: Int, row: Int) { input.trySend(ToShell.Keys(wheelKeys(filter.modes, up, column, row))) }
    fun show(bytes: ByteArray, count: Int) { val safe = filter.filter(bytes, count); if (safe.isNotEmpty()) emulator.writeInput(safe) }
    fun close() { job.cancel(); input.close(); scope.launch { job.join(); emulator.close() } }
}

private val FULL_SCREEN = setOf("47", "1047", "1049"); private val MOUSE = setOf("1000", "1002", "1003")
/** One step of the wheel, told the way the program asked for: as a mouse, or else as an arrow key. */
fun wheelKeys(modes: Set<String>, up: Boolean, column: Int, row: Int): ByteArray {
    val button = if (up) 64 else 65
    return if (modes.none { it in MOUSE }) "\u001b${if ("1" in modes) "O" else "["}${if (up) "A" else "B"}".toByteArray()
    else if ("1006" in modes) "\u001b[<$button;$column;${row}M".toByteArray()
    else byteArrayOf(0x1b, '['.code.toByte(), 'M'.code.toByte(), (32 + button).toByte(), (32 + column.coerceAtMost(223)).toByte(), (32 + row.coerceAtMost(223)).toByte())
}

fun explain(e: Exception, name: String): String = when (e) {
    is Unreachable -> "Can’t reach $name. Check that it’s awake, and that Tailscale is on for both devices."
    is IdentityChanged -> "$name isn’t who it was. Arrow stopped before sending anything."
    is LoginRefused -> "$name no longer accepts this phone’s key. Pair it again."
    is Locked, is TookTooLong, is TooLong, is HandshakeFailed -> e.message!!
    is IOException -> "The connection to $name was lost."
    else -> e.message ?: "Something went wrong."
}

/** Several lines would run one after another as soon as they land. */
fun linesIn(text: String) = text.replace("\r\n", "\n").split('\n', '\r').size
/** Control characters could end a marked paste early or press keys, so they become spaces. */
fun safePaste(text: String) = text.replace("\r\n", "\n").map { if (it.isISOControl() && it != '\n' && it != '\t') ' ' else it }.joinToString("")

/** The computer chose where a link leads. Only plain web addresses open; the text is what would really be opened. */
fun webAddress(text: String): String? = try {
    URI(text).takeIf { text.length <= 4096 && it.scheme?.lowercase() in setOf("http", "https") && !it.host.isNullOrEmpty() }?.toASCIIString()
} catch (_: java.net.URISyntaxException) { null }

/** Runs one command in a folder and tells in which folder it ended, so that `cd` works between commands. */
class CommandScript(command: String, folder: String?, platform: Platform) {
    /** Comes before the folder in the output. Random, so that the command can't print it by accident. */
    private val mark = "folder-${UUID.randomUUID()}:"
    /**
     * On Mac and Linux the command goes through standard input, because every account there can see the arguments of a
     * running program, and the command may hold a password. It runs in the owner's own login shell, because only that
     * one knows where their programs are.
     */
    val script = if (platform == Platform.WINDOWS) Script(platform,
        (if (folder == null) "" else "try{Set-Location -LiteralPath ${if (folder.startsWith("~")) "(\$HOME+" + psQuote(folder.drop(1)) + ")" else psQuote(folder)} -ErrorAction Stop}catch{\"\$_\";\"$mark\$HOME\";exit 1}\n") +
            "& {\n$command\n} 2>&1 | Out-String -Stream -Width 120\n\$status = if (\$LASTEXITCODE) { \$LASTEXITCODE } else { 0 }\n" +
            "\"$mark\$((Get-Location).ProviderPath)\"\nexit \$status\n", seconds = 120)
    else Script(platform, LAUNCHER,
        ("exec 9<&-\ntrap 'printf \"\\n%s%s\\n\" $mark \"\$PWD\"' EXIT\n" + (if (folder == null) "" else "cd -- ${if (folder == "~" || folder.startsWith("~/")) "\"\$HOME\"" + shQuote(folder.drop(1)) else shQuote(folder)} || exit\n") + command + "\n").toByteArray(), 120)

    fun read(printed: String): Pair<String, String?> {
        val at = printed.lastIndexOf(mark); if (at < 0) return printed to null
        return printed.substring(0, at) to printed.substring(at + mark.length).lineSequence().first().trim('\r').ifEmpty { null }
    }
    private companion object {
        const val LAUNCHER = "case \"\${SHELL##*/}\" in zsh|bash) shell=\$SHELL ;; *) shell=/bin/sh ;; esac\n" +
            "exec \"\$shell\" -lc 'eval \"\$(cat <&9)\"' 9<&0 2>&1 </dev/null\n"
    }
}

/** What a command printed, without the codes only a terminal understands. */
fun plainOutput(printed: String): String = printed.replace("\r\n", "\n").replace(ESCAPES, "").split('\n').joinToString("\n") { line ->
    // A progress bar returns to the start of the line and writes over it.
    (line.split('\r').lastOrNull { it.isNotEmpty() } ?: "").filter { it == '\t' || !it.isISOControl() }
}.trim('\n')
private val ESCAPES = Regex("\u001B(?:\\[[0-?]*[ -/]*[@-~]|\\][^\u0007\u001B]*(?:\u0007|\u001B\\\\)?|[@-Z\\\\-_])")

/** The commands run on one computer and what they printed. Kept only while the app is open. */
class Transcript {
    class Entry(val command: String) { var output by mutableStateOf(""); var note by mutableStateOf<String?>(null); var running by mutableStateOf(true) }
    val entries = mutableStateListOf<Entry>()
    var folder: String? = null
    var job: Job? = null
    val running get() = entries.lastOrNull()?.running == true
}

/**
 * Lets only the escape sequences through that a shell on a phone needs. A file shown with `cat`, or a hostile computer,
 * can put any bytes in the output. This drops images, status strings, window commands, reading the screen back, palette
 * changes and unknown system commands. Ported from Plugged In (MIT).
 */
class OutputFilter {
    private enum class In { GROUND, ESCAPE, MIDDLE, CONTROL, SYSTEM, SYSTEM_END, DROPPED }
    private var state = In.GROUND
    private val pending = java.io.ByteArrayOutputStream()
    private val out = java.io.ByteArrayOutputStream()
    /** The private modes that are on, such as 1049 for a program that takes the whole screen. */
    val modes: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    fun filter(bytes: ByteArray, count: Int = bytes.size): ByteArray {
        out.reset(); for (i in 0 until count) step(bytes[i].toInt() and 0xff); return out.toByteArray()
    }
    private fun begin(next: In) { state = next; pending.reset() }
    private fun pass(start: Char?) { out.write(ESC); if (start != null) out.write(start.code); pending.writeTo(out) }

    private fun step(b: Int) {
        if (state == In.GROUND) { if (b == ESC) begin(In.ESCAPE) else out.write(b); return }
        if (b == 0x18 || b == 0x1a) return begin(In.GROUND) // These cancel a sequence.
        when (state) {
            In.GROUND -> {}
            In.ESCAPE -> when {
                b == '['.code -> begin(In.CONTROL)
                b == ']'.code -> begin(In.SYSTEM)
                b.toChar() in "PX^_k" -> begin(In.DROPPED)
                b == ESC -> begin(In.ESCAPE)
                b in 0x20..0x2f -> { begin(In.MIDDLE); pending.write(b) }
                b in 0x30..0x7e && b != '\\'.code -> { if (b == 'c'.code) modes.clear(); out.write(ESC); out.write(b); begin(In.GROUND) }
                else -> begin(In.GROUND)
            }
            In.MIDDLE -> when {
                b == ESC -> begin(In.ESCAPE)
                b in 0x20..0x2f && pending.size() < 4 -> pending.write(b)
                b in 0x30..0x7e -> { pass(null); out.write(b); begin(In.GROUND) }
                else -> begin(In.GROUND)
            }
            In.CONTROL -> when {
                b == ESC -> begin(In.ESCAPE)
                b < 0x20 -> out.write(b) // Terminals act on these even in the middle of a sequence.
                b < 0x40 -> if (pending.size() <= 256) pending.write(b)
                b < 0x7f -> { if (pending.size() <= 256 && allowsControl(pending.toString("US-ASCII"), b.toChar())) { pass('['); out.write(b) }; begin(In.GROUND) }
                else -> begin(In.GROUND)
            }
            In.SYSTEM -> when (b) { 0x07 -> endSystem(); ESC -> state = In.SYSTEM_END; else -> if (pending.size() <= SYSTEM) pending.write(b) }
            In.SYSTEM_END -> if (b == '\\'.code) endSystem() else { begin(In.ESCAPE); step(b) }
            In.DROPPED -> if (b == ESC) begin(In.ESCAPE)
        }
    }
    private fun endSystem() {
        if (pending.size() <= SYSTEM && allowsSystem(pending.toByteArray())) { pass(']'); out.write(ESC); out.write('\\'.code) }
        begin(In.GROUND)
    }
    private fun allowsControl(parameters: String, final: Char): Boolean {
        val numbers = parameters.split(Regex("[^0-9]+")).filter { it.isNotEmpty() }
        if (numbers.any { it.length > 5 }) return false
        return when (final) {
            't' -> false // Window commands and reports.
            's', 'u' -> parameters.isEmpty() // Saving and restoring the cursor, and nothing else.
            'y' -> '*' !in parameters // A checksum of an area would tell the computer what is on screen.
            'h', 'l' -> { if (parameters.startsWith("?")) if (final == 'h') modes.addAll(numbers.take(32)) else modes.removeAll(numbers.toSet()); !parameters.startsWith("?") || numbers.none { it in setOf("3", "40", "69") } } // 132 columns and margins.
            else -> true
        }
    }
    private fun allowsSystem(command: ByteArray): Boolean {
        if (command.any { it !in 0x20..0x7e }) return false
        val text = String(command, Charsets.US_ASCII); val rest = text.substringAfter(';', "\u0000")
        if (rest == "\u0000") return false
        return when (text.substringBefore(';')) {
            "8" -> rest.length <= 4096 // Links.
            "10", "11", "12" -> rest == "?" // Asking for the colours, to pick a readable theme.
            "52" -> !rest.endsWith("?") // Setting the clipboard, which the owner has to allow. Reading it never passes.
            else -> false
        }
    }
    companion object { private const val ESC = 0x1b; const val CLIPBOARD = 100_000; private const val SYSTEM = CLIPBOARD / 3 * 4 + 64 }
}

/** Program colours that stay readable on Arrow's light and dark ground. */
object Palette {
    private fun of(vararg hex: String) = IntArray(16) { parseColor("#" + hex[it]) }
    val light = of("202d8f", "a8324a", "2b6b45", "7d5a10", "2f49c4", "7a3a96", "1f6a80", "4e6099", "4e6099", "c23b56", "2f7a4e", "8f6714", "3d5ae0", "9046b0", "247c95", "0b1127")
    val dark = of("252f4c", "f08fa0", "8fd3a5", "e3c27a", "93a9f5", "d0a2e8", "86cde0", "d3ddf9", "6172a7", "ffb0bd", "abe6bd", "f2d89c", "b3c3ff", "e2bff5", "a6e2f0", "fbfcff")
}
