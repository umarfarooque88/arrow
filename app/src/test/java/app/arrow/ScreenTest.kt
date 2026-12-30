package app.arrow

import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.math.BigInteger
import java.security.MessageDigest
import java.util.zip.Deflater
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.math.*
import kotlin.random.Random

/** The tile streams are written by hand from the description of the format, as in Plugged In's tests (MIT). */
class ScreenTest {
    private val grey = 0xFF7F7F7F.toInt(); private val white = -1; private val black = 0xFF000000.toInt()
    private val marks = "01101101 01110110 01110011"; private val greyTile = "0 0 0  00 00  1110 000 0  0 01 0"
    private fun bits(text: String): ByteArray { val b = text.filter { it != ' ' }; return b.chunked(8).map { it.padEnd(8, '0').toInt(2).toByte() }.toByteArray() }
    private fun full(commands: String, data: String, coarse: Int = 3, fine: Int = 5): ByteArray { val c = bits("0" + commands + "01101101"); return byteArrayOf(0, coarse.toByte(), fine.toByte(), 0, 0, (6 + c.size).toByte()) + c + bits(data + "01101101") }
    private inner class Tiles(w: Int, h: Int) {
        val p = Picture(w, h); private val d = AppleTiles().also { assertFalse(it.decode(byteArrayOf(2) + ByteArray(128) { 1 }, p, 0, 0, 0, 0)) }
        fun decode(body: ByteArray, x: Int = 0, y: Int = 0, w: Int = p.width, h: Int = p.height) = assertTrue(d.decode(body, p, x, y, w, h))
        fun draw(commands: String, data: String, x: Int = 0, y: Int = 0, w: Int = p.width, h: Int = p.height) = decode(full(commands, data), x, y, w, h)
        fun at(x: Int, y: Int) = p.pixels[y * p.width + x]
        fun filled(x: Int, y: Int, w: Int, h: Int, color: Int) = assertTrue("$x $y", (y until y + h).all { r -> (x until x + w).all { at(it, r) == color } })
    }
    @Test fun repeatsAndClipsAtTheEdges() { val s = Tiles(24, 16); s.draw("000 1 0011  000 0", "", 0, 0, 20, 12); for (y in 0 until 16) for (x in 0 until 24) assertEquals(x < 20 && y < 12, s.at(x, y) == white) }
    @Test fun drawsMasksColorsAndCopies() {
        val m = Tiles(8, 8); m.draw("011 0", "01111111 10000001"); assertEquals(listOf(0, 7), (0..7).filter { m.at(it, 0) == white }); m.filled(0, 1, 8, 7, white)
        val s = Tiles(32, 8); val halves = "11110000".repeat(8)
        s.draw("100 1 0010", "0 0 01001100 100000 100000" + "1 0 01001100 010101 111111 00011101 111111 011010 00000000 $halves" + "0 1" + "1 1 11111111")
        s.filled(0, 0, 8, 8, 0xFF4C4C4C.toInt()); val red = s.at(8, 0); val blue = s.at(12, 0)
        assertTrue(red shr 16 and 255 > 240 && red and 255 < 10); assertTrue(blue shr 16 and 255 < 10 && blue and 255 > 240); s.filled(16, 0, 8, 8, 0xFF4C4C4C.toInt()); s.filled(24, 0, 8, 8, red)
        val c = Tiles(16, 16); c.draw("000 0  001 0  010 0  011 0", "00000000".repeat(9)); c.filled(0, 0, 16, 8, white); c.filled(0, 8, 8, 8, white); c.filled(8, 8, 8, 8, black)
    }
    @Test fun refinesTilesAndDrawsThemAgainByNumber() {
        val s = Tiles(16, 8); s.draw("101 0  000 0", greyTile); s.filled(0, 0, 8, 8, grey)
        s.decode(byteArrayOf(1, 14, 19) + bits("01 000000  0 1010  0 1010$marks"), 0, 0, 8, 8); s.filled(0, 0, 8, 8, grey); s.filled(8, 0, 8, 8, white)
        s.draw("111 0", "", 8, 0, 8, 8); s.filled(8, 0, 8, 8, grey); s.draw("000 0", "", 8, 0, 8, 8); s.draw("110 0", "00000000 00000001", 8, 0, 8, 8); s.filled(8, 0, 8, 8, grey)
    }
    @Test fun aRememberedTileDoesNotDisturbTheNextOne() {
        // A coded tile, a remembered one, then a coded one with no difference. The last must look like the first.
        val s = Tiles(24, 8); s.draw("101 0  000 1 0000", greyTile.replace("1110 000 0", "11110 000 0")) // -16
        s.decode(byteArrayOf(1, 14, 19) + bits("01 000000  0 1010  0 1010$marks"), 0, 0, 8, 8); val remembered = s.at(0, 0)
        s.draw("101 0  110 0  101 0", greyTile + " 00000000 00000001 " + "0 0 0  00 00  00  0 01 0"); s.filled(0, 0, 8, 8, grey); s.filled(8, 0, 8, 8, remembered); s.filled(16, 0, 8, 8, grey); assertNotEquals(grey, remembered)
    }
    @Test fun matchesTheExactCosineTransform() {
        // One coarse detail at each early place, against the formula in the JPEG standard.
        val zigzag = intArrayOf(0, 1, 8, 16, 9, 2)
        for (place in 1..5) for (sign in listOf(0, 1)) {
            val s = Tiles(8, 8); s.draw("101 0", "0 0 0 00 00 00" + "000".repeat(place - 1) + "0 1$sign" + "0 01 0")
            val value = (if (sign == 1) -1 else 1) * (1 shl if (place < 3) 3 else 4); val u = zigzag[place] % 8; val v = zigzag[place] / 8
            for (y in 0..7) for (x in 0..7) { val exact = value / 4.0 * (if (u == 0) sqrt(.5) else 1.0) * (if (v == 0) sqrt(.5) else 1.0) * cos((2 * x + 1) * u * PI / 16) * cos((2 * y + 1) * v * PI / 16) + 128
                assertEquals("$place at $x $y", exact, (s.at(x, y) and 255).toDouble(), 1.01) }
        }
    }
    @Test fun refusesBrokenTilesAndSurvivesRandomOnes() {
        for (body in listOf(byteArrayOf(), byteArrayOf(7), byteArrayOf(2, 1), byteArrayOf(0, 3, 5), byteArrayOf(0, 3, 5, 0, 0, -56), byteArrayOf(0, 3, 5, 0, 0, 6), byteArrayOf(1, 14), byteArrayOf(1, 14, 19))) assertThrows(ScreenProblem::class.java) { Tiles(8, 8).decode(body) }
        assertThrows(ScreenProblem::class.java) { AppleTiles().decode(full("000 0", ""), Picture(8, 8), 0, 0, 8, 8) }
        val r = Random(7); val s = Tiles(61, 43); var drawn = 0
        repeat(3000) { val body = r.nextBytes(r.nextInt(1, 401)); body[0] = (body[0].toInt() and 1).toByte(); if (body.size > 5) { body[3] = 0; body[4] = 0 }
            val x = r.nextInt(61); val y = r.nextInt(43); try { s.decode(body, x, y, r.nextInt(1, 62 - x), r.nextInt(1, 44 - y)); drawn++ } catch (_: ScreenProblem) {} }
        assertTrue(drawn < 3000)
    }

    private fun packed(bytes: ByteArray): ByteArray { val d = Deflater(); d.setInput(bytes); val out = ByteArray(bytes.size + 100); val n = d.deflate(out, 0, out.size, Deflater.SYNC_FLUSH); return out.copyOf(n) }
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    @Test fun readsEveryKindOfZrleTile() {
        val r = 0xFFFF0000.toInt(); val l = 0xFF0000FF.toInt()
        fun tile(vararg v: Int) = Picture(2, 2).also { Zrle().decode(packed(b(*v)), it, 0, 0, 2, 2) }.pixels.toList()
        assertEquals(listOf(r, l, r, l), tile(0, 0, 0, 255, 255, 0, 0, 0, 0, 255, 255, 0, 0)); assertEquals(listOf(l, l, l, l), tile(1, 255, 0, 0))
        assertEquals(listOf(r, l, l, r), tile(2, 0, 0, 255, 255, 0, 0, 0x40, 0x80)); assertEquals(listOf(r, r, r, l), tile(128, 0, 0, 255, 2, 255, 0, 0, 0)); assertEquals(listOf(r, r, r, l), tile(130, 0, 0, 255, 255, 0, 0, 0x80, 2, 1))
        for (bad in listOf(b(), b(0, 1, 2, 3), b(17), b(129), b(3, 0, 0, 0, 1, 1, 1, 2, 2, 2, 0xF0, 0), b(128, 9, 9, 9, 4), b(128, 9, 9, 9, 255, 255, 255, 255), b(130, 0, 0, 0, 1, 1, 1, 0x7F)))
            assertThrows(ScreenProblem::class.java) { Zrle().decode(packed(bad), Picture(2, 2), 0, 0, 2, 2) }
        assertThrows(ScreenProblem::class.java) { Zrle().decode(b(1, 2, 3, 4, 5, 6), Picture(2, 2), 0, 0, 2, 2) }
    }

    private val prime = BigInteger("FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7EDEE386BFB5A899FA5AE9F24117C4B1FE649286651ECE65381FFFFFFFFFFFFFFFF", 16)
    private fun wide(n: BigInteger) = n.toByteArray().let { a -> ByteArray(128).also { o -> val t = a.takeLast(128); t.forEachIndexed { i, v -> o[128 - t.size + i] = v } } }
    @Test fun theMacCanReadTheLogin() {
        val key = BigInteger(1, ByteArray(64) { 0x5A }); val answer = VncLogin.mac(b(0, 2), wide(prime), wide(BigInteger.TWO.modPow(key, prime)), "ana", "pässword".toCharArray())
        assertEquals(256, answer.size); val shared = MessageDigest.getInstance("MD5").digest(wide(BigInteger(1, answer.copyOfRange(128, 256)).modPow(key, prime)))
        val login = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(shared, "AES")) }.doFinal(answer, 0, 128)
        assertArrayEquals("ana\u0000".toByteArray(), login.copyOf(4)); assertArrayEquals("pässword\u0000".toByteArray(), login.copyOfRange(64, 74))
        for (hostile in listOf(BigInteger.ZERO, BigInteger.ONE, prime - BigInteger.ONE, prime)) assertThrows(ScreenProblem::class.java) { VncLogin.mac(b(0, 2), wide(prime), wide(hostile), "ana", "x".toCharArray()) }
        assertThrows(ScreenProblem::class.java) { VncLogin.mac(b(0, 2), wide(prime), wide(BigInteger.valueOf(7)), "a".repeat(64), "x".toCharArray()) }
    }
    @Test fun readsEveryKindOfTightRectangle() {
        val red = 0xFFFF0000.toInt(); val blue = 0xFF0000FF.toInt(); val tight = Tight(); val z = Deflater()
        fun zipped(vararg v: Int): ByteArray { z.setInput(b(*v)); val out = ByteArray(200); val n = z.deflate(out, 0, 200, Deflater.SYNC_FLUSH); return byteArrayOf(n.toByte()) + out.copyOf(n) }
        fun draw(w: Int, h: Int, body: ByteArray, by: Tight = tight) = Picture(w, h).also { by.decode(DataInputStream(body.inputStream()), it, 0, 0, w, h) { jpeg, p, _, _, _, _ -> p.pixels.fill(jpeg.size) } }.pixels.toList()
        assertEquals(List(4) { red }, draw(2, 2, b(0x80, 255, 0, 0)))
        assertEquals(List(4) { 200 }, draw(2, 2, b(0x90, 0xC8, 1) + ByteArray(200)))
        assertEquals(listOf(red, blue), draw(2, 1, b(0, 255, 0, 0, 0, 0, 255)))
        assertEquals(listOf(red, blue, blue, red), draw(4, 1, b(0x40, 1, 1, 255, 0, 0, 0, 0, 255, 0x60)))
        assertEquals(listOf(red, blue, white), draw(3, 1, b(0x40, 1, 2, 255, 0, 0, 0, 0, 255, 255, 255, 255, 0, 1, 2)))
        // The stream goes on from one rectangle to the next.
        repeat(3) { assertEquals(List(6) { if (it % 2 == 0) red else blue }, draw(6, 1, b(0) + zipped(255, 0, 0, 0, 0, 255, 255, 0, 0, 0, 0, 255, 255, 0, 0, 0, 0, 255))) }
        assertEquals(List(4) { 0xFF0A141E.toInt() }, draw(2, 2, b(0x40, 2) + zipped(10, 20, 30, 0, 0, 0, 0, 0, 0, 0, 0, 0)))
        for (bad in listOf(b(0xA0), b(0x40, 3), b(0x40, 1, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 3))) assertThrows(ScreenProblem::class.java) { draw(3, 1, bad, Tight()) }
        assertThrows(ScreenProblem::class.java) { draw(6, 1, b(0, 4, 1, 2, 3, 4), Tight()) }
    }
    @Test fun answersAClassicChallenge() = assertEquals("b866924125c8eebb9debc1db61c538e2", VncLogin.classic(ByteArray(16) { it.toByte() }, "password, but longer".toCharArray()).joinToString("") { "%02x".format(it) })
    @Test fun clipboardSurvivesTheTrip() {
        val sent = MacClipboard.content("Ferry 09:40 ⛴"); val size = java.nio.ByteBuffer.wrap(sent).getInt(8); assertEquals("Ferry 09:40 ⛴", MacClipboard.read(sent.copyOfRange(16, sent.size), size))
        assertThrows(ScreenProblem::class.java) { MacClipboard.read(packed(b(0, 0, 0, 1, 127, 0, 0, 0)), 8) }
    }

    /** Plays the computer's part with pipes. [offer] is the kind of login. */
    private fun talk(offer: Int, user: String, password: String, version: String = "003.008", seen: (ScreenEvents) -> ScreenEvents = { it }, first: DeskInput = DeskInput.Pointer(1, 0, 1), made: (ScreenEngine) -> Unit = {}, patience: Int = 8, computer: (DataInputStream, DataOutputStream) -> Unit): Triple<Picture?, MutableList<List<Int>>, Throwable?> {
        val toPhone = PipedOutputStream(); val phoneIn = PipedInputStream(toPhone, 65536); val fromPhone = PipedOutputStream(); val computerIn = PipedInputStream(fromPhone, 65536)
        var picture: Picture? = null; val changes = mutableListOf<List<Int>>(); val engine = VncEngine(Tunnel(phoneIn, fromPhone) {}, patience = patience).also(made)
        val server = Thread { try { val i = DataInputStream(computerIn); val o = DataOutputStream(toPhone); o.writeBytes("RFB $version\n"); i.readFully(ByteArray(12)); o.write(b(1, offer)); if (i.read() == offer) computer(i, o) } catch (_: IOException) {} finally { toPhone.close() } }.apply { start() }
        val end = runCatching { engine.run(user, password.toCharArray(), seen(object : ScreenEvents { override fun resized(p: Picture) { picture = p }; override fun changed(places: List<IntArray>) { places.forEach { changes += it.toList() } }; override fun clipboard(text: String) {} })) { engine.send(listOf(first)) } }.exceptionOrNull()
        server.join(5000); return Triple(picture, changes, end)
    }
    @Test fun showsAPictureAndSendsClicks() {
        val clicks = ByteArrayOutputStream()
        val (picture, changes, _) = talk(1, "", "") { i, o ->
            o.writeInt(0); i.read(); o.writeShort(2); o.writeShort(1); o.write(ByteArray(16)); o.writeInt(3); o.writeBytes("box")
            i.readFully(ByteArray(20)); i.readFully(ByteArray(4 + 8 * 4)); i.readFully(ByteArray(10)); clicks.write(ByteArray(6).also { i.readFully(it) })
            o.write(0); o.write(0); o.writeShort(1); for (n in intArrayOf(0, 0, 2, 1)) o.writeShort(n); o.writeInt(0); o.write(b(0, 0, 255, 0, 255, 0, 0, 0))
            i.readFully(ByteArray(10)); o.write(0); o.write(0); o.writeShort(1); for (n in intArrayOf(0, 0, 1, 1)) o.writeShort(n); o.writeInt(1); o.writeShort(1); o.writeShort(0); o.flush()
            val next = ByteArray(20); i.readFully(next); assertEquals(listOf(3, 1, 3, 1), listOf(next[0], next[1], next[10], next[11]).map { it.toInt() }) // One to start on now, and one to wait there.
        }
        assertEquals(listOf(0xFF0000FF.toInt(), 0xFF0000FF.toInt()), picture!!.pixels.toList()); assertEquals(listOf(listOf(0, 0, 1, 1)), changes); assertArrayEquals(b(5, 1, 0, 1, 0, 0), clicks.toByteArray())
    }
    @Test fun asksAgainForAFirstPictureThatNeverComes() {
        val asked = mutableListOf<Int>()
        val (picture, _, end) = talk(1, "", "", patience = 3) { i, o ->
            o.writeInt(0); i.read(); o.writeShort(2); o.writeShort(1); o.write(ByteArray(16)); o.writeInt(0); o.flush()
            i.readFully(ByteArray(20)); i.readFully(ByteArray(4 + 8 * 4)); i.readFully(ByteArray(10)); i.readFully(ByteArray(6))
            val again = ByteArray(10); i.readFully(again); asked += again[1].toInt(); Thread.sleep(3000)
        }
        // All of it, because a still screen has no changes to send.
        assertEquals(listOf(0), asked); assertNull(picture); assertTrue("$end", end is NoPicture && end.answered)
    }
    @Test fun givesUpOnALoginThatIsNeverAnswered() {
        val (_, _, end) = talk(2, "", "secret", made = { it.loginPatience = 1 }) { _, _ -> Thread.sleep(2000) }; assertTrue("$end", end is NoPicture && !end.answered)
    }
    @Test fun aWrongPasswordIsSaidAsSuch() {
        val (_, _, end) = talk(2, "", "nope") { i, o -> o.write(ByteArray(16)); i.readFully(ByteArray(16)); o.writeInt(1); o.flush() }; assertTrue(end is ScreenProblem && end.wrongLogin)
    }
    @Test fun anAccountPasswordNeverGoesThroughTheClassicLogin() {
        var asked = false; val (_, _, end) = talk(2, "ana", "secret") { _, _ -> asked = true }; assertTrue(end is ScreenProblem && end.wrongLogin); assertFalse(asked)
    }
    @Test fun onlyMovesThatPiledUpAreDropped() {
        fun p(x: Int, buttons: Int = 0) = DeskInput.Pointer(x, 0, buttons)
        assertEquals(listOf(p(1), p(4), p(4, 1), p(9, 1), p(9)), merged(listOf(p(1), p(2), p(3), p(4), p(4, 1), p(6, 1), p(9, 1), p(9))))
        assertEquals(0xFFE7, keysym(DeskKey.Named(NamedKey.ALT), true)); assertEquals(0xFFBE + 11, keysym(DeskKey.Named(NamedKey.F12), false)); assertEquals(0x010020AC, keysym(DeskKey.Char(0x20AC), false))
    }
    @Test fun takesThePointerOfAMacAndAsksForOneMonitor() {
        var cursor: Cursor? = null; var asked = byteArrayOf()
        val (_, _, end) = talk(1, "", "", "003.889", { real -> object : ScreenEvents by real { override fun cursor(shape: Cursor) { cursor = shape } } }, DeskInput.Show(1, 0, 1, 1)) { i, o ->
            o.writeInt(0); i.read(); o.writeShort(2); o.writeShort(1); o.write(ByteArray(16)); o.writeInt(0)
            i.readFully(ByteArray(74 + 20 + 4 + 8 * 4 + 10)); asked = ByteArray(10).also { i.readFully(it) }; o.write(b(0, 0, 0, 2))
            val shape = packed(b(3, 2, 1, 0, 128)); for (n in intArrayOf(0, 0, 1, 1)) o.writeShort(n); o.writeInt(0x450); o.writeInt(1000); o.writeInt(shape.size); o.write(shape)
            for (n in 0..3) o.writeShort(0); o.writeInt(0x450); o.writeInt(1000); o.writeInt(0); o.flush(); i.readFully(ByteArray(10))
        }
        assertTrue("$end", end is EOFException); assertEquals(0x80010203.toInt(), cursor!!.pixels.single()); assertArrayEquals(b(3, 0, 0, 1, 0, 0, 0, 1, 0, 1), asked)
    }
    /** Linux sends bare samples. When its sound tool stops, that must end the sound and not play what is left over. */
    @Test fun endsWhenLinuxStopsSendingSound() {
        var closed = false; val sent = java.io.ByteArrayOutputStream()
        val live = Live(Tunnel(ByteArrayInputStream(ByteArray(1920 * 3 + 5)), sent) { closed = true }, video = false, bare = true).apply { muted = true }
        assertThrows(java.io.EOFException::class.java) { live.run {} }; live.close(); assertTrue(closed); assertEquals(0, sent.size())
    }
    @Test fun readsTheScreenPasswordOfWindows() { // Made by Arrow-Setup.bat's own Protect-VncPassword.
        assertEquals("abc23+xy", String(readWindowsScreenPassword("arrow:D2-96-C5-8C-1F-19-FB-81\r\n")!!))
        for (bad in listOf("", "arrow:", "arrow:D2-96", "D2-96-C5-8C-1F-19-FB-81")) assertNull(readWindowsScreenPassword(bad))
    }
    @Test fun readsTheVideoAMacSends() {
        val body = b(7, 1, 1) + u32(2560) + u32(1440) + u32(41) + b(0, 0, 0, 1, 64)
        val (kind, read) = LiveWire.read(DataInputStream(ByteArrayInputStream(b(LiveWire.VIDEO) + u32(body.size) + body))); val p = LiveWire.picture(read)
        assertEquals(LiveWire.VIDEO, kind); assertEquals(listOf(7, 2560, 1440, 41, 5), listOf(p.monitor, p.width, p.height, p.number, p.data.size - p.at)); assertTrue(p.key && p.hevc)
        assertArrayEquals(b(1, 7, 255, 255, 246, 0, 0, 0, 0, 0, 0, 0, 10, 0), LiveWire.show(7, Monitor(-2560, 0, 2560, 1440, false), 2560))
        assertThrows(IOException::class.java) { LiveWire.read(DataInputStream(ByteArrayInputStream(b(1, 127, 0, 0, 0)))) }
        assertThrows(IOException::class.java) { LiveWire.picture(body.copyOf(15)) }; assertThrows(IOException::class.java) { LiveWire.picture(b(7, 1, 1) + ByteArray(20)) }
    }
    @Test fun placesTheMonitorsOfAMac() {
        // The second one stands left of the main one and reaches higher.
        val level = macMonitors("0 0 1920 1080 1\n-2560 0 2560 1440 1\n"); assertEquals(listOf(Monitor(0, 0, 1920, 1080, true), Monitor(-2560, -360, 2560, 1440, false)), level)
        assertEquals(listOf(listOf(2560f, 360f, 4480f, 1440f), listOf(0f, 0f, 2560f, 1440f)), places(level).map { listOf(it.left, it.top, it.right, it.bottom) })
        // A real pair: a Retina screen with an ordinary one on its left share a picture of 7680 by 2880.
        assertEquals(listOf(listOf(2560f, 0f, 7680f, 2880f), listOf(0f, 0f, 2560f, 1440f)), places(macMonitors("0 0 2560 1440 2\n-2560 0 2560 1440 1")).map { listOf(it.left, it.top, it.right, it.bottom) })
        assertEquals(emptyList<Monitor>(), macMonitors("execution error"))
    }
}
