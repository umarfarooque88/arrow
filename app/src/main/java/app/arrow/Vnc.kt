package app.arrow

import android.graphics.BitmapFactory
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

private fun damaged(): Nothing = throw ScreenProblem("The computer sent a picture Arrow can’t read.")

/**
 * Shows a screen shared over VNC (RFC 6143), such as by Mac Screen Sharing or TightVNC. It is our own client, because the
 * usual libraries are GPL. The protocol logic follows Plugged In (MIT).
 */
class VncEngine(private val tunnel: Tunnel, private val photo: (ByteArray, Picture, Int, Int, Int, Int) -> Unit = ::drawPhoto, override var patience: Int = 8, private val monitors: () -> List<Monitor> = { emptyList() }) : ScreenEngine {
    private val input = DataInputStream(BufferedInputStream(tunnel.input, 256 shl 10))
    private val lock = Any()
    private var isMac = false
    private lateinit var picture: Picture
    private val zrle = Zrle(); private val tight = Tight()
    // One update has many photos that don't overlap, so each can be unpacked on its own core.
    private val cores = Executors.newFixedThreadPool(4) { Thread(it, "screen-photo").apply { isDaemon = true } }; private val photos = ArrayList<Future<*>>()
    private fun photosDone() { try { photos.forEach { it.get() } } catch (e: ExecutionException) { throw e.cause ?: e } finally { photos.clear() } }
    private var tiles: AppleTiles? = null
    @Volatile private var fresh = true; @Volatile private var whole = false; private var held = 0
    @Volatile private var look: DeskInput.Show? = null; private val cursors = HashMap<Int, Cursor>(); private var shape = Inflater()
    @Volatile private var updates = 0; @Volatile private var reading = false; @Volatile private var open = true

    private fun write(bytes: ByteArray) = synchronized(lock) { tunnel.output.write(bytes); tunnel.output.flush() }
    private fun bytes(count: Int) = ByteArray(count).also { input.readFully(it) }
    private fun skip(count: Long) { var left = count; while (left > 0) { val n = input.skip(left); if (n > 0) left -= n else { input.readByte(); left-- } } }
    override fun close() { open = false; tunnel.close() }

    override fun run(user: String, password: CharArray, events: ScreenEvents, connected: () -> Unit) {
        val runner = Thread.currentThread(); val reminder = Thread({ remind(runner) }, "screen-reminder").apply { isDaemon = true; start() }
        try {
        try { logIn(user, password) } catch (e: EOFException) { throw ScreenProblem("The computer closed the screen connection. Check that screen sharing is on there.") }
        loggedIn = true; connected()
        Thread({ val all = runCatching(monitors).getOrDefault(emptyList()); if (open) events.monitors(all) }, "screen-monitors").apply { isDaemon = true; start() }
        while (true) when (val type = input.readUnsignedByte()) {
            0 -> update(events)
            1 -> { skip(3); skip(input.readUnsignedShort() * 6L) }
            2 -> {} // The bell.
            3 -> { skip(3); bounded(input.readInt())?.let { events.clipboard(String(it, Charsets.ISO_8859_1)) } }
            MacClipboard.STATUS -> if (isMac) macStatus() else damaged()
            MacClipboard.CONTENT -> if (isMac) macClipboard(events) else damaged()
            else -> damaged()
        }
        } catch (e: IOException) { if (silent) { Thread.interrupted(); throw NoPicture(loggedIn) }; throw e
        } finally { open = false; reminder.interrupt(); cores.shutdownNow() }
    }

    private fun logIn(user: String, password: CharArray) {
        val version = Regex("RFB (\\d{3})\\.(\\d{3})\n").matchEntire(String(bytes(12), Charsets.US_ASCII)) ?: throw ScreenProblem("What answers there isn’t screen sharing.")
        val major = version.groupValues[1].toInt(); val minor = version.groupValues[2].toInt()
        isMac = major == 3 && minor == 889 // Only Apple uses this number, for what is otherwise 3.8.
        val agreed = if (major > 3 || minor >= 8) 8 else if (minor == 7) 7 else 3
        // A Mac keeps its better messages for viewers that answer like Apple's own.
        write((if (isMac) "RFB 003.889\n" else "RFB 003.00$agreed\n").toByteArray())
        val type = if (agreed == 3) choose(byteArrayOf(input.readInt().toByte()), user, password) else {
            val count = input.readUnsignedByte(); if (count == 0) throw ScreenProblem("The computer refused the connection. It may have had too many wrong passwords.")
            choose(bytes(count), user, password).also { write(byteArrayOf(it.toByte())) }
        }
        when (type) {
            MAC_ACCOUNT -> { val generator = bytes(2); val length = input.readUnsignedShort(); if (length !in 128..1024) damaged(); write(VncLogin.mac(generator, bytes(length), bytes(length), user, password)) }
            PASSWORD -> write(VncLogin.classic(bytes(16), password))
        }
        if ((type != NONE || agreed == 8) && input.readInt() != 0) throw ScreenProblem("The user name or password is wrong.", wrongLogin = true)
        write(byteArrayOf(if (isMac) 0xC1.toByte() else 1)) // Share the screen with whoever else is watching.
        val width = input.readUnsignedShort(); val height = input.readUnsignedShort(); skip(16)
        val name = input.readInt(); if (name !in 0..65536) damaged(); skip(name.toLong())
        picture = Picture(width, height)
        if (isMac) { tiles = AppleTiles(); write(MacClipboard.START) }
        write(PIXELS + encodings() + request(false))
    }
    /** An account password is only used for an account login. The classic one sends something its first eight letters can be guessed from. */
    private fun choose(offered: ByteArray, user: String, password: CharArray): Int {
        val types = offered.map { it.toInt() and 0xff }
        return when {
            user.isNotEmpty() && MAC_ACCOUNT in types -> MAC_ACCOUNT
            user.isEmpty() && password.isNotEmpty() && PASSWORD in types -> PASSWORD
            NONE in types -> NONE
            MAC_ACCOUNT in types -> throw ScreenProblem("This computer wants a user name and password.", wrongLogin = true)
            PASSWORD in types -> throw ScreenProblem("This screen has only a password. Leave the user name empty.", wrongLogin = true)
            else -> throw ScreenProblem("This computer’s screen sharing uses a login Arrow doesn’t know.")
        }
    }
    private fun encodings(): ByteArray { val list = listOfNotNull(APPLE.takeIf { tiles != null }, TIGHT.takeIf { !isMac }, PHOTOS.takeIf { !isMac }, 16, 1, 0, -223, -224, -308, CURSOR.takeIf { isMac }); return byteArrayOf(2, 0) + u16(list.size) + list.map { u32(it) }.reduce(ByteArray::plus) }
    private fun request(changes: Boolean): ByteArray {
        val p = picture; val s = look?.takeIf { p.contains(it.x, it.y, it.width, it.height) } ?: DeskInput.Show(0, 0, p.width, p.height)
        return byteArrayOf(3, if (changes) 1 else 0) + u16(s.x) + u16(s.y) + u16(s.width) + u16(s.height)
    }

    /** The shape alone. Where it is, we know best, so it moves with the finger and not a trip later. */
    private fun cursor(events: ScreenEvents, x: Int, y: Int, w: Int, h: Int) {
        val id = input.readInt(); val length = input.readInt(); if (length !in 0..(4 shl 20)) damaged()
        if (length > 0) {
            if (w !in 1..512 || h !in 1..512) damaged()
            val packed = bytes(length); val raw = ByteArray(w * h * 5); if (packed.size > 1 && packed[0].toInt() == 0x78) { shape.end(); shape = Inflater() }
            shape.setInput(packed); var n = 0
            try { while (n < raw.size) { val r = shape.inflate(raw, n, raw.size - n); if (r == 0) break; n += r } } catch (_: DataFormatException) { return }
            if (n < raw.size) return
            if (cursors.size > 200) cursors.clear()
            cursors[id] = Cursor(w, h, x, y, IntArray(w * h) { val at = it * 4; ((raw[w * h * 4 + it].toInt() and 255) shl 24) or ((raw[at + 2].toInt() and 255) shl 16) or ((raw[at + 1].toInt() and 255) shl 8) or (raw[at].toInt() and 255) })
        }
        cursors[id]?.let(events::cursor)
    }

    @Volatile override var loginPatience = 28
    @Volatile private var silent = false; @Volatile private var loggedIn = false
    /** Asks again while nothing changes. A Mac can lose a request, and then the picture would stand still for good. Before the first picture it asks for all of it, and gives up when none comes. */
    private fun remind(runner: Thread) { var quiet = 0
        // A Mac stops its screen sharing after the last viewer left, and can take most of a minute to start it again. Calling again wouldn't be faster.
        try { while (open && !loggedIn) { Thread.sleep(700); if (!loggedIn && ++quiet >= loginPatience) { silent = true; runner.interrupt(); return } }; quiet = 0
            while (open) { val known = updates; Thread.sleep(if (fresh) 700 else 1000); if (updates != known || reading || !open) { quiet = 0; continue }
            quiet++; if (fresh && quiet >= patience) { silent = true; runner.interrupt(); return }
            if (!fresh || quiet % 2 == 0) write(request(!fresh)) } } catch (_: InterruptedException) {} catch (_: IOException) {} }

    private fun update(events: ScreenEvents) {
        reading = true; updates++; val began = System.nanoTime()
        // Asking for the next one while this one arrives saves a trip. A Mac can forget it, so it asks again below.
        val asked = !whole && !fresh; if (asked) write(request(true))
        val before = picture; val changed = ArrayList<IntArray>()
        skip(1); val count = input.readUnsignedShort()
        for (i in 0 until count) {
            val x = input.readUnsignedShort(); val y = input.readUnsignedShort(); val w = input.readUnsignedShort(); val h = input.readUnsignedShort()
            when (val encoding = input.readInt()) {
                -224 -> break
                CURSOR -> if (isMac) cursor(events, x, y, w, h) else damaged()
                -223 -> resize(w, h)
                -308 -> { val screens = input.readUnsignedByte(); skip(3 + screens * 16L); if (y == 0) resize(w, h) } // Anything but 0 leaves the size as it was.
                else -> { if (!picture.contains(x, y, w, h)) damaged(); if (draw(encoding, x, y, w, h)) changed.add(intArrayOf(x, y, w, h)) }
            }
        }
        photosDone()
        if (picture !== before) { whole = true; changed.clear() }
        // Until something has been drawn, asking for changes only could wait for a change that never comes.
        // The first one starts the next picture. This one waits there meanwhile, so that the one after it starts without a trip.
        // On a slow connection that would only make pictures queue up, and come later.
        val quick = System.nanoTime() - began < 40_000_000
        if (isMac || whole || !asked || quick) write(request(!whole && (!fresh || changed.isNotEmpty())))
        whole = false; reading = false
        if (fresh && (changed.isNotEmpty() || picture !== before)) { fresh = false; events.resized(picture) } else if (changed.isNotEmpty()) events.changed(changed)
    }
    private fun resize(w: Int, h: Int) { if (w != picture.width || h != picture.height) { picture = Picture(w, h); fresh = true } }
    private fun draw(encoding: Int, x: Int, y: Int, w: Int, h: Int): Boolean {
        val p = picture
        when (encoding) {
            0 -> { val row = ByteArray(w * 4); for (line in y until y + h) { input.readFully(row); for (i in 0 until w) p.pixels[line * p.width + x + i] = OPAQUE or ((row[i * 4 + 2].toInt() and 255) shl 16) or ((row[i * 4 + 1].toInt() and 255) shl 8) or (row[i * 4].toInt() and 255) } }
            1 -> { photosDone(); val fromX = input.readUnsignedShort(); val fromY = input.readUnsignedShort(); if (!p.contains(fromX, fromY, w, h)) damaged()
                for (line in if (fromY < y) h - 1 downTo 0 else 0 until h) System.arraycopy(p.pixels, (fromY + line) * p.width + fromX, p.pixels, (y + line) * p.width + x, w) }
            16 -> { val length = input.readInt(); if (length < 0 || length > w * h * 4 + (1 shl 16) + w * h / 8) damaged(); zrle.decode(bytes(length), p, x, y, w, h) }
            TIGHT -> tight.decode(input, p, x, y, w, h) { jpeg, on, px, py, pw, ph -> photos += cores.submit { photo(jpeg, on, px, py, pw, ph) } }
            APPLE -> { if (!isMac) damaged(); val length = input.readInt(); if (length < 0 || length > w * h * 4 + (64 shl 10)) damaged(); val body = bytes(length)
                try { return tiles?.decode(body, p, x, y, w, h) ?: false } catch (_: ScreenProblem) { tiles = null; whole = true; write(encodings()); return true } } // Ask for the public encoding instead.
            else -> damaged()
        }
        return true
    }
    /** Skips content that is too long to keep. */
    private fun bounded(length: Int): ByteArray? { if (length !in 0..(256 shl 20)) damaged(); if (length > TEXT_LIMIT) { skip(length.toLong()); return null }; return bytes(length) }
    private fun macStatus() { skip(1); val body = bytes(input.readUnsignedShort()); if (body.size >= 4 && body[2].toInt() == 0 && body[3].toInt() == 2) write(MacClipboard.fetch(true)) }
    private fun macClipboard(events: ScreenEvents) {
        val head = bytes(7); val size = input.readInt(); val packed = bounded(input.readInt()) ?: return
        if (size !in 1..4 * TEXT_LIMIT) return; val text = MacClipboard.read(packed, size) ?: return
        // Fetching only now keeps a copied picture from crossing the network for nothing.
        if (head[1].toInt() and 1 != 0) write(MacClipboard.fetch(false)) else if (text.length <= TEXT_LIMIT) events.clipboard(text)
    }

    override fun send(input: List<DeskInput>) {
        val out = ByteArrayOutputStream()
        fun pointer(x: Int, y: Int, mask: Int) { out.write(5); out.write(mask); out.write(u16(x)); out.write(u16(y)) }
        for (i in input) when (i) {
            // VNC numbers the middle button before the right one, as we do.
            is DeskInput.Pointer -> { held = i.buttons; pointer(i.x, i.y, held) }
            is DeskInput.Wheel -> { fun turn(steps: Int, forward: Int, back: Int) = repeat(minOf(Math.abs(steps), 100)) { pointer(i.x, i.y, held or (if (steps > 0) forward else back)); pointer(i.x, i.y, held) }
                turn(i.down, 16, 8); turn(i.across, 64, 32) }
            // Never ask a Mac for a smaller picture. Its screen sharing crashes when such a viewer leaves, and macOS then keeps it off for minutes.
            is DeskInput.Show -> { look = i; whole = true; out.write(request(false)) }
            is DeskInput.Key -> keysym(i.key, isMac)?.let { out.write(4); out.write(if (i.down) 1 else 0); out.write(0); out.write(0); out.write(u32(it)) }
            is DeskInput.Clipboard -> if (i.text.length <= TEXT_LIMIT) if (isMac) out.write(MacClipboard.content(i.text)) else { val latin = i.text.toByteArray(Charsets.ISO_8859_1); out.write(byteArrayOf(6, 0, 0, 0)); out.write(u32(latin.size)); out.write(latin) }
        }
        if (out.size() > 0) write(out.toByteArray())
    }
    companion object {
        private const val NONE = 1; private const val PASSWORD = 2; private const val MAC_ACCOUNT = 30; private const val APPLE = 0x3F3; private const val TIGHT = 7; /** Allows JPEG, at 8 of 9 for quality. */ private const val PHOTOS = -24; private const val CURSOR = 0x450;  private const val TEXT_LIMIT = 1 shl 20; private const val OPAQUE = 0xFF000000.toInt()
        /** 32-bit little-endian pixels with 8 bits per colour. */
        private val PIXELS = byteArrayOf(0, 0, 0, 0, 32, 24, 0, 1, 0, -1, 0, -1, 0, -1, 16, 8, 0, 0, 0, 0)
    }
}
fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
fun u32(v: Int) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())

/** The X11 key numbers VNC uses. */
fun keysym(key: DeskKey, mac: Boolean): Int? = when (key) {
    is DeskKey.Char -> when (key.code) { 9 -> 0xFF09; 10, 13 -> 0xFF0D; in 0x20..0x7E, in 0xA0..0xFF -> key.code; in 0x100..0x10FFFF -> 0x01000000 or key.code; else -> null }
    is DeskKey.Named -> when (key.key) {
        NamedKey.SHIFT -> 0xFFE1; NamedKey.CTRL -> 0xFFE3; NamedKey.CMD -> 0xFFEB
        NamedKey.ALT -> if (mac) 0xFFE7 else 0xFFE9 // Screen Sharing takes Meta as Option, and Alt as Command.
        NamedKey.ESC -> 0xFF1B; NamedKey.TAB -> 0xFF09; NamedKey.ENTER -> 0xFF0D; NamedKey.BACKSPACE -> 0xFF08; NamedKey.DELETE -> 0xFFFF; NamedKey.INSERT -> 0xFF63
        NamedKey.UP -> 0xFF52; NamedKey.DOWN -> 0xFF54; NamedKey.LEFT -> 0xFF51; NamedKey.RIGHT -> 0xFF53; NamedKey.HOME -> 0xFF50; NamedKey.END -> 0xFF57; NamedKey.PAGE_UP -> 0xFF55; NamedKey.PAGE_DOWN -> 0xFF56
        else -> 0xFFBE + key.key.ordinal - NamedKey.F1.ordinal
    }
}

/** The protocol dictates these dated ciphers. What protects the password is the SSH connection around them. */
object VncLogin {
    fun classic(challenge: ByteArray, password: CharArray): ByteArray {
        // Only the first eight bytes count, with the bits of each in the opposite order from every other use of DES.
        val key = String(password).toByteArray(Charsets.ISO_8859_1).copyOf(8).map { (Integer.reverse(it.toInt()) ushr 24).toByte() }.toByteArray()
        return Cipher.getInstance("DES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "DES")) }.doFinal(challenge)
    }
    /** Encrypts the name and password with a key agreed through Diffie-Hellman, followed by our half of that agreement. */
    fun mac(generator: ByteArray, prime: ByteArray, theirs: ByteArray, user: String, password: CharArray, secret: BigInteger = BigInteger(512, SecureRandom())): ByteArray {
        val p = BigInteger(1, prime); val other = BigInteger(1, theirs)
        // 0, 1 and p - 1 would make the shared secret predictable.
        fun check(key: BigInteger) { if (key <= BigInteger.ONE || key >= p - BigInteger.ONE) damaged() }
        if (!p.testBit(0)) damaged(); check(other); val ours = BigInteger(1, generator).modPow(secret, p); check(ours)
        val key = MessageDigest.getInstance("MD5").digest(padded(other.modPow(secret, p), prime.size))
        val login = field(user.toByteArray()) + field(String(password).toByteArray())
        return Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES")) }.doFinal(login) + padded(ours, prime.size)
    }
    private fun padded(n: BigInteger, size: Int) = n.toByteArray().let { it.takeLast(size).toByteArray() }.let { ByteArray(size - it.size) + it }
    private fun field(text: ByteArray): ByteArray {
        if (text.size >= 64 || text.any { it == 0.toByte() }) throw ScreenProblem("Mac Screen Sharing takes at most 63 letters.", wrongLogin = true)
        return text + 0 + ByteArray(63 - text.size).also { SecureRandom().nextBytes(it) }
    }
}

/** The setup file gives TightVNC a password nobody has to type. An administrator can read it there, through SSH. */
fun windowsScreenPassword(c: Computer) = if (c.platform == Platform.WINDOWS && c.screen?.kind == ScreenKind.VNC)
    Script(Platform.WINDOWS, "\$p=(Get-ItemProperty 'HKLM:\\SOFTWARE\\TightVNC\\Server' -ErrorAction SilentlyContinue).Password\nif(\$p){'arrow:'+[BitConverter]::ToString(\$p)}") else null
/** TightVNC keeps it encrypted with a key that is the same everywhere. That is a file format, and no protection. */
fun readWindowsScreenPassword(answer: String): CharArray? {
    val bytes = Regex("arrow:((?:[0-9A-F]{2}-){7}[0-9A-F]{2})\\b").find(answer)?.groupValues?.get(1)?.split('-')?.map { it.toInt(16).toByte() }?.toByteArray() ?: return null
    val key = intArrayOf(0xE8, 0x4A, 0xD6, 0x60, 0xC4, 0x72, 0x1A, 0xE0).map { it.toByte() }.toByteArray()
    val plain = Cipher.getInstance("DES/ECB/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "DES")) }.doFinal(bytes)
    return String(plain, Charsets.ISO_8859_1).trimEnd('\u0000').toCharArray().takeIf { it.isNotEmpty() }
}

/** The messages Mac Screen Sharing uses for the clipboard. It ignores the standard ones, and Apple doesn't document these. */
object MacClipboard {
    const val STATUS = 0x14; const val CONTENT = 0x1F
    private const val TEXT = "public.utf8-plain-text"
    /** Says which of Apple's messages we understand, then asks to hear about clipboard changes. */
    val START = ByteArray(66).also { it[0] = 0x21; it[3] = 62; it[34 + STATUS / 8] = (0x80 shr (STATUS % 8)).toByte() } + byteArrayOf(0x15, 0, 0, 1, 0, 0, 0, 0)
    fun fetch(typesOnly: Boolean) = byteArrayOf(0x0B, if (typesOnly) 1 else 0, 0, 0, 0, 0, 0, 0)
    private fun counted(b: ByteArray) = u32(b.size) + b
    fun content(text: String): ByteArray {
        val archive = u32(1) + counted(TEXT.toByteArray()) + u32(0) + u32(0) + counted(text.toByteArray())
        val packed = ByteArrayOutputStream(); val d = Deflater(); val buffer = ByteArray(8192); d.setInput(archive)
        while (true) { val n = d.deflate(buffer, 0, buffer.size, Deflater.SYNC_FLUSH); packed.write(buffer, 0, n); if (n < buffer.size) break }; d.end()
        return byteArrayOf(CONTENT.toByte(), 0, 0, 0) + u32(0) + u32(archive.size) + u32(packed.size()) + packed.toByteArray()
    }
    /** Empty in an archive that holds only types, `null` when there is no text. */
    fun read(packed: ByteArray, size: Int): String? {
        val bytes = ByteArray(size); val inflater = Inflater()
        try { inflater.setInput(packed); var n = 0; while (n < size) { val r = inflater.inflate(bytes, n, size - n); if (r == 0) damaged(); n += r } } catch (_: DataFormatException) { damaged() } finally { inflater.end() }
        var at = 0
        fun int(): Int { if (at + 4 > size) damaged(); at += 4; return java.nio.ByteBuffer.wrap(bytes).getInt(at - 4) }
        fun count() = int().also { if (it !in 0..1024) damaged() }
        fun field(): String { val n = int(); if (n < 0 || n > size - at) damaged(); at += n; return String(bytes, at - n, n) }
        repeat(count()) { val type = field(); int(); repeat(count()) { field(); field() }; val content = field(); if (type == TEXT) return content }
        return null
    }
}

private fun drawPhoto(jpeg: ByteArray, p: Picture, x: Int, y: Int, w: Int, h: Int) {
    // The size first, so that a small file can't claim a picture that fills the memory.
    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, o)
    if (o.outWidth != w || o.outHeight != h) damaged()
    val b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: damaged()
    b.getPixels(p.pixels, y * p.width + x, p.width, 0, 0, w, h); b.recycle()
}

/** The computer went silent before its first picture. A new connection usually helps, but not when it never [answered]. */
class NoPicture(val answered: Boolean) : IOException()

/** What TightVNC sends fastest: JPEG where there are many colours, and exact pixels in one of four zlib streams for the rest. */
class Tight {
    private val streams = Array(4) { Inflater() }; private val rest = ByteArray(64)
    fun decode(input: DataInputStream, p: Picture, x: Int, y: Int, w: Int, h: Int, photo: (ByteArray, Picture, Int, Int, Int, Int) -> Unit) {
        fun bytes(n: Int) = ByteArray(n).also { input.readFully(it) }
        fun packed(): ByteArray { var n = 0; for (i in 0..2) { val b = input.readUnsignedByte(); n = n or ((if (i == 2) b else b and 127) shl (7 * i)); if (b < 128) break }; return bytes(n) }
        fun color(b: ByteArray, at: Int) = 0xFF000000.toInt() or ((b[at].toInt() and 255) shl 16) or ((b[at + 1].toInt() and 255) shl 8) or (b[at + 2].toInt() and 255)
        val control = input.readUnsignedByte(); for (i in 0..3) if (control shr i and 1 == 1) streams[i].reset()
        val kind = control shr 4; val out = p.pixels
        if (kind == 8) { val c = color(bytes(3), 0); for (line in y until y + h) out.fill(c, line * p.width + x, line * p.width + x + w); return }
        if (kind == 9) return photo(packed(), p, x, y, w, h)
        if (kind > 7) damaged()
        val filter = if (kind and 4 != 0) input.readUnsignedByte() else 0; if (filter > 2) damaged()
        val palette = if (filter == 1) { val n = input.readUnsignedByte() + 1; val b = bytes(n * 3); IntArray(n) { color(b, it * 3) } } else null
        val row = if (palette == null) w * 3 else if (palette.size <= 2) (w + 7) / 8 else w
        val b = if (row * h < 12) bytes(row * h) else unpack(streams[kind and 3], packed(), row * h)
        // The gradient filter sends how far each pixel is from what its neighbours suggest.
        if (filter == 2) for (at in b.indices) { val left = if (at % row >= 3) b[at - 3].toInt() and 255 else 0; val up = if (at >= row) b[at - row].toInt() and 255 else 0
            val corner = if (at % row >= 3 && at >= row) b[at - row - 3].toInt() and 255 else 0; b[at] = (b[at] + (left + up - corner).coerceIn(0, 255)).toByte() }
        for (line in 0 until h) { val to = (y + line) * p.width + x; val from = line * row
            for (i in 0 until w) out[to + i] = if (palette == null) color(b, from + i * 3) else {
                val n = if (palette.size <= 2) b[from + i / 8].toInt() shr (7 - i % 8) and 1 else b[from + i].toInt() and 255
                if (n >= palette.size) damaged(); palette[n] } }
    }
    private fun unpack(z: Inflater, packed: ByteArray, size: Int): ByteArray {
        val b = ByteArray(size); z.setInput(packed); var n = 0
        try { while (n < size) { val r = z.inflate(b, n, size - n); if (r == 0) damaged(); n += r }
            while (!z.needsInput() && z.inflate(rest) > 0) {} } catch (_: DataFormatException) { damaged() }
        return b
    }
}

/** Tiles of 64 by 64 pixels in one zlib stream that lasts as long as the connection. */
class Zrle {
    private val inflater = Inflater(); private val buffer = ByteArray(64 shl 10); private var at = 0; private var end = 0; private val palette = IntArray(128)
    private fun byte(): Int { if (at == end) { at = 0; end = try { inflater.inflate(buffer) } catch (_: DataFormatException) { damaged() }; if (end <= 0) damaged() }; return buffer[at++].toInt() and 255 }
    private fun pixel(): Int { val b = byte(); val g = byte(); return 0xFF000000.toInt() or (byte() shl 16) or (g shl 8) or b }
    private fun run(): Int { var n = 1; while (true) { val b = byte(); n += b; if (b != 255) return n; if (n > 4096) damaged() } }
    fun decode(packed: ByteArray, p: Picture, x: Int, y: Int, w: Int, h: Int) {
        inflater.setInput(packed); val out = p.pixels
        for (ty in y until y + h step 64) for (tx in x until x + w step 64) {
            val tw = minOf(64, x + w - tx); val th = minOf(64, y + h - ty); val kind = byte(); val size = kind and 127
            if (kind in 17..127 || kind == 129) damaged()
            if (kind != 0 && kind != 128) for (i in 0 until size) palette[i] = pixel()
            fun fill(next: () -> Int) { for (line in ty until ty + th) { val start = line * p.width + tx; for (i in start until start + tw) out[i] = next() } }
            when {
                kind == 0 -> fill(::pixel)
                kind == 1 -> { val c = palette[0]; for (line in ty until ty + th) out.fill(c, line * p.width + tx, line * p.width + tx + tw) }
                kind < 17 -> { val bits = if (size == 2) 1 else if (size <= 4) 2 else 4; for (line in ty until ty + th) { var held = 0; var value = 0; val start = line * p.width + tx
                    for (i in start until start + tw) { if (held == 0) { value = byte(); held = 8 }; held -= bits; val c = (value shr held) and ((1 shl bits) - 1); if (c >= size) damaged(); out[i] = palette[c] } } }
                else -> { var left = 0; var color = 0; var total = tw * th; fill { if (left == 0) { if (kind == 128) { color = pixel(); left = run() } else { val i = byte(); if (i and 127 >= size) damaged(); color = palette[i and 127]; left = if (i >= 128) run() else 1 }; total -= left; if (total < 0) damaged() }; left--; color } }
            }
        }
        while (!inflater.needsInput()) { val n = try { inflater.inflate(buffer) } catch (_: DataFormatException) { damaged() }; if (n == 0) break }
        at = 0; end = 0
    }
}
