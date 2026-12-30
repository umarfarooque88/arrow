package app.arrow

/**
 * Decodes the 8 by 8 pixel tiles Macs send to Apple's own Screen Sharing (encoding 0x3F3). They take a small part of what
 * the public encodings do, because photos and shadows are packed much like JPEG. While the picture changes, the Mac sends a
 * coarse version, and then refines it.
 *
 * Apple doesn't document the format. This is ported from Plugged In (MIT), which follows the remotex project (MIT),
 * including what Apple's viewer does with odd input, because the Mac counts on it.
 */
class AppleTiles {
    private fun bad(): Nothing = throw ScreenProblem("The Mac sent a picture Arrow can’t read.")
    private lateinit var p: Picture; private var width = 0; private var height = 0; private var across = 0; private var count = 0
    // What the Mac still knows about each tile it has sent. Zigzag order, the average first.
    private var precision = ByteArray(0); private var light = ByteArray(0); private var colored = BooleanArray(0); private var red = ByteArray(0); private var blue = ByteArray(0)
    private var updated = IntArray(0); private var copyTile = IntArray(0); private var copyPixel = IntArray(0)
    private var updates = 0
    /** Refined tiles by number: 64 for light, 15 for red, 20 for blue. */
    private var cache = ByteArray(0); private var cached = 0; private var lastWritten = 0; private var lastDrawn = 0
    private val px = IntArray(64); private val y = IntArray(64); private val cb = IntArray(64); private val cr = IntArray(64)
    private val lightFactors = IntArray(64); private val colorFactors = IntArray(64); private var ready = false

    /** Returns whether something was drawn. */
    fun decode(body: ByteArray, picture: Picture, x: Int, y: Int, w: Int, h: Int): Boolean {
        val kind = body.firstOrNull()?.toInt() ?: bad()
        if (kind == 2) { if (body.size != 129) bad(); for (i in 0 until 64) { lightFactors[i] = body[1 + i].toInt() and 255; colorFactors[i] = body[65 + i].toInt() and 255 }; ready = true; return false }
        if (!ready || w <= 0 || h <= 0) bad()
        p = picture
        if (width != picture.width || height != picture.height) {
            width = picture.width; height = picture.height; across = (width + 7) / 8; count = across * ((height + 7) / 8)
            precision = ByteArray(count); light = ByteArray(count * 64); colored = BooleanArray(count); red = ByteArray(count); blue = ByteArray(count); updated = IntArray(count); copyTile = IntArray(count) { -1 }; copyPixel = IntArray(count)
        }
        val scan = Scan(x, y, w, h); when (kind) { 0 -> full(body, scan); 1 -> refine(body, scan); else -> bad() }
        return true
    }

    /** Walks over the tiles of a rectangle, row by row. */
    private inner class Scan(val left: Int, val top: Int, val w: Int, val h: Int) {
        var dx = 0; var dy = 0; private var row = top / 8 * across + left / 8; var index = row
        val pixel get() = (top + dy) * width + left + dx
        fun advance(): Boolean { dx += 8; index++; if (dx < w) return true; dx = 0; dy += 8; row += across; index = row; return dy < h }
        fun read() { val n = minOf(8, w - dx); for (r in 0 until minOf(8, h - dy)) System.arraycopy(p.pixels, pixel + r * width, px, r * 8, n) }
        fun write() { val n = minOf(8, w - dx); for (r in 0 until minOf(8, h - dy)) System.arraycopy(px, r * 8, p.pixels, pixel + r * width, n) }
    }
    private fun fill(color: Int) = px.fill(color)

    private fun full(body: ByteArray, scan: Scan) {
        if (body.size < 6) bad()
        val coarse = body[1].toInt() and 255; val fine = body[2].toInt() and 255; val start = ((body[3].toInt() and 255) shl 16) or ((body[4].toInt() and 255) shl 8) or (body[5].toInt() and 255)
        if (start > body.size) bad()
        val commands = Bits(body, 6); val data = Bits(body, start); commands.bit(); updates++
        var single = BLACK; var one = WHITE; var two = 0xFFFED5B5.toInt(); var coded = -1; var before = scan.pixel
        y.fill(0); cb.fill(0); cr.fill(0)
        while (true) {
            if (commands.isPastEnd || data.isPastEnd) bad()
            val command = commands.bits(3)
            for (i in 0 until repeats(commands)) {
                val index = scan.index; val here = scan.pixel; if (index !in 0 until count) bad()
                updated[index] = updates; copyTile[index] = -1
                when (command) {
                    0 -> fill(WHITE)
                    1 -> { if (index > 0) { copyTile[index] = index - 1; copyPixel[index] = before }; scan.read(); copy(before) }
                    2 -> { val above = here - 8 * width; if (index >= across) { copyTile[index] = index - across; copyPixel[index] = maxOf(0, above) }; scan.read(); copy(above) }
                    3 -> mask(data, WHITE, BLACK)
                    4 -> { val twoColors = data.bit(); val same = data.bit()
                        if (twoColors) { if (!same) { one = color(data); two = color(data) }; mask(data, one, two) } else { if (!same) single = color(data); fill(single) } }
                    5 -> { block(data, coarse, fine, index, coded); coded = index; transform() }
                    else -> { scan.read(); drawCached(if (command == 6) data.bits(16) else lastDrawn + 1) }
                }
                scan.write(); before = here
                if (!scan.advance()) { if (commands.bits(8) != 0x6D || data.bits(8) != 0x6D) bad(); return }
            }
        }
    }
    /** How many tiles a command covers. */
    private fun repeats(b: Bits): Int {
        if (!b.bit()) return 1
        val short = b.bits(4); if (short != 15) return short + 2
        val first = b.bits(8); if (first < 0x80) return first + 17
        val second = b.bits(8); if (second < 0x80) return (second shl 7 or (first and 0x7F)) + 17
        return (b.bits(8) shl 14 or ((second and 0x7F) shl 7) or (first and 0x7F)) + 17
    }
    private fun color(d: Bits): Int { val y = d.bits(8); val b = d.bits(6) shl 2; return rgb(y, b, d.bits(6) shl 2) }
    /** Rows that are all one colour take one bit, the others one bit per pixel. */
    private fun mask(d: Bits, set: Int, clear: Int) { val rows = d.bits(8); for (r in 0 until 8) { val m = if (rows and (0x80 shr r) != 0) 255 else d.bits(8); for (c in 0 until 8) px[r * 8 + c] = if (m and (0x80 shr c) != 0) set else clear } }
    /** The Mac addresses pixels as one long row, so a tile can continue at the start of the next line. */
    private fun copy(from: Int) { for (r in 0 until 8) { val first = from + r * width; if (first < 0) continue; for (c in 0 until 8) { if (first + c >= p.pixels.size) return; px[r * 8 + c] = p.pixels[first + c] } } }

    private fun short(v: Int) = v.toShort().toInt()
    /** Most numbers are the difference to the tile before, which is still in [y], [cb] and [cr]. */
    private fun block(d: Bits, coarse: Int, fine: Int, index: Int, coded: Int) {
        if (d.bit()) {
            if (coded < 0) { y.fill(0); cb.fill(0); cr.fill(0); return }
            precision[index] = precision[coded]; light.copyInto(light, index * 64, coded * 64, coded * 64 + 64); colored[index] = colored[coded]; red[index] = red[coded]; blue[index] = blue[coded]; return
        }
        val keepsColor = d.bit(); val precise = if (d.bit()) fine else coarse
        if (!keepsColor) { cb[0] = short(short(cb[0] / 2 - number(d)) * 2); cr[0] = short(short(cr[0] / 2 - number(d)) * 2) }
        val average = short(y[0] - number(d)); y.fill(0); y[0] = average
        if (!details(d, precise)) return
        precision[index] = precise.toByte(); for (i in 0 until 64) light[index * 64 + i] = y[ZIGZAG[i]].toByte()
        colored[index] = true; red[index] = cr[0].toByte(); blue[index] = cb[0].toByte()
    }
    /** `false` when the tile is cut short and can't be refined. */
    private fun details(d: Bits, precise: Int): Boolean {
        var at = 1
        while (at < 64) {
            val shift = if (at < precise) (if (precise < 15) 3 else 1) else if (precise < 15) 4 else 3 // The lowest bits are left for the refinement.
            if (d.bit()) {
                val early = at < 6; val ones = d.ones(if (early) 33 else 19); if (ones < 0) { if (early) bad(); return false }
                val size = if (early) { if (ones < 4) 2 + 4 * ones + d.bits(2) else 18 + 8 * (ones - 4) + d.bits(3) } else when (ones) { 0 -> 2 + d.bits(1); 1 -> 4 + d.bits(2); else -> 8 * (ones - 1) + d.bits(3) }
                y[ZIGZAG[at]] = short((if (d.bit()) -size else size) shl shift); at++; continue
            }
            when (d.bits(2)) {
                0 -> at++
                2 -> { y[ZIGZAG[at]] = 1 shl shift; at++ }
                3 -> { y[ZIGZAG[at]] = -(1 shl shift); at++ }
                else -> { if (!d.bit()) return true
                    val s = d.bits(2); var run = s + 3; if (s == 3) { var more = 7; while (more == 7 && at + run < 64) { more = d.bits(3); run += more }; if (at + run >= 64) bad() }; at += run }
            }
        }
        return true
    }
    private fun number(b: Bits): Int {
        val ones = b.ones(39); if (ones < 0) bad()
        val size = when (ones) { 0 -> { if (!b.bit()) return 0; 1 }; 1 -> 2 + b.bits(1); 2 -> 4 + b.bits(2); else -> 8 * (ones - 2) + b.bits(3) }
        return if (b.bit()) -size else size
    }

    private fun refine(body: ByteArray, scan: Scan) {
        if (body.size < 3) bad()
        val reds = minOf(body[1].toInt() and 255, 64); val blues = minOf(body[2].toInt() and 255, 64); val b = Bits(body, 3)
        while (true) {
            val index = scan.index; if (index !in 0 until count) bad()
            val command = b.bits(2)
            if (command != 0) {
                scan.read()
                when (command) {
                    1 -> { refinement(b, index, reds, blues); transform() }
                    2 -> { val from = copyTile[index]; if (from >= 0 && updated[from] == updated[index]) copy(copyPixel[index]) }
                    else -> drawCached(if (b.bit()) lastDrawn + 1 else b.bits(16))
                }
                scan.write()
            }
            if (!scan.advance()) break; if (b.isPastEnd) bad()
        }
        for (mark in intArrayOf(0x6D, 0x76, 0x73)) if (b.bits(8) != mark) bad()
    }
    private val fineLight = ByteArray(64)
    /** Reads the bits the full update left out, and the colours as JPEG packs them. */
    private fun refinement(b: Bits, index: Int, reds: Int, blues: Int) {
        if (!colored[index]) bad()
        val precise = precision[index].toInt() and 255; val coarse = precise < 15; val n = b.bits(6) + 1
        fineLight.fill(0); fineLight[0] = light[index * 64]
        for (at in 1 until n) {
            val known = light[index * 64 + at].toInt(); val below = at < precise
            if (known != 0) { val more = b.bits(if (below) (if (coarse) 3 else 1) else if (coarse) 4 else 3); fineLight[at] = (if (known < 0) known - more else known + more).toByte() }
            else if (below && !coarse) { if (b.bit()) fineLight[at] = if (b.bit()) -1 else 1 }
            else fineLight[at] = number(b).toByte()
        }
        for (i in 0 until 64) y[ZIGZAG[i]] = fineLight[i].toInt()
        colors(b, cr, red[index].toInt(), reds); colors(b, cb, blue[index].toInt(), blues)
        if (cache.isEmpty()) cache = ByteArray((LAST + 1) * ENTRY)
        lastWritten = if (lastWritten == LAST) 1 else lastWritten + 1; cached = maxOf(cached, lastWritten); val at = lastWritten * ENTRY
        fineLight.copyInto(cache, at); for (i in 0 until 15) cache[at + 64 + i] = cr[ZIGZAG[i]].toByte(); for (i in 0 until 20) cache[at + 79 + i] = cb[ZIGZAG[i]].toByte()
    }
    private fun colors(b: Bits, out: IntArray, average: Int, count: Int) {
        out.fill(0); var first = average
        if (b.bit()) { val negative = if (average == 0) b.bit() else average < 0; first = (if (negative) average - 1 else average + 1).toByte().toInt() }
        out[0] = first; var at = 0
        while (at < count) {
            val symbol = huffman(b); val run = symbol shr 4; val length = symbol and 15
            if (length == 0) { if (run != 15) break; at += 15 } else { at += run; val v = b.bits(length); out[ZIGZAG[at + 1]] = if (v < 1 shl (length - 1)) v + 1 - (1 shl length) else v }
            at++
        }
    }
    /** Leaves the pixels alone if there is no such tile. */
    private fun drawCached(number: Int) {
        if (number !in 1..cached) return
        val at = number * ENTRY; oldB.fill(0); oldR.fill(0); for (i in 0 until 64) oldY[ZIGZAG[i]] = cache[at + i].toInt()
        for (i in 0 until 15) oldR[ZIGZAG[i]] = cache[at + 64 + i].toInt(); for (i in 0 until 20) oldB[ZIGZAG[i]] = cache[at + 79 + i].toInt()
        transform(oldY, oldB, oldR); lastDrawn = number
    }
    // Not [y], [cb] and [cr]: the next tile of a full update still counts from those.
    private val oldY = IntArray(64); private val oldB = IntArray(64); private val oldR = IntArray(64)

    // What JPEG does after unpacking: dequantizing, the inverse cosine transform and the colour conversion.
    private val ys = IntArray(64); private val bs = IntArray(64); private val rs = IntArray(64)
    private fun transform(y: IntArray = this.y, cb: IntArray = this.cb, cr: IntArray = this.cr) {
        samples(y, lightFactors, ys); samples(cb, colorFactors, bs); samples(cr, colorFactors, rs)
        for (i in 0 until 64) px[i] = rgb(ys[i], bs[i], rs[i])
    }
    private fun samples(from: IntArray, factors: IntArray, v: IntArray) {
        var flat = true; for (i in 1 until 64) if (from[i] != 0) { flat = false; break }
        if (flat) { // Most colour tiles are one colour. Same rounding as the long way.
            val dc = from[0] * factors[0]; v.fill(limited((((dc shl 13) + 1024 shr 11 shl 13) + (1 shl 17) shr 18) + 128)); return
        }
        for (i in 0 until 64) v[i] = from[i] * factors[i]
        for (c in 0 until 8) pass(v, c, 8, 11)
        for (r in 0 until 8) pass(v, r * 8, 1, 18)
        for (i in 0 until 64) v[i] = limited(v[i] + 128)
    }
    /** The integer transform of the JPEG reference library (`jidctint.c`). */
    private fun pass(v: IntArray, o: Int, s: Int, d: Int) {
        val v0 = v[o]; val v1 = v[o + s]; val v2 = v[o + 2 * s]; val v3 = v[o + 3 * s]; val v4 = v[o + 4 * s]; val v5 = v[o + 5 * s]; val v6 = v[o + 6 * s]; val v7 = v[o + 7 * s]; val half = 1 shl (d - 1)
        val even = (v2 + v6) * 4433; val even2 = even - v6 * 15137; val even3 = even + v2 * 6270; val sum = (v0 + v4) shl 13; val difference = (v0 - v4) shl 13
        val a0 = sum + even3 + half; val a3 = sum - even3 + half; val a1 = difference + even2 + half; val a2 = difference - even2 + half
        val z5 = (v7 + v3 + v5 + v1) * 9633; val z1 = (v7 + v1) * -7373; val z2 = (v5 + v3) * -20995; val z3 = (v7 + v3) * -16069 + z5; val z4 = (v5 + v1) * -3196 + z5
        val b0 = v7 * 2446 + z1 + z3; val b1 = v5 * 16819 + z2 + z4; val b2 = v3 * 25172 + z2 + z3; val b3 = v1 * 12299 + z1 + z4
        v[o] = (a0 + b3) shr d; v[o + s] = (a1 + b2) shr d; v[o + 2 * s] = (a2 + b1) shr d; v[o + 3 * s] = (a3 + b0) shr d; v[o + 4 * s] = (a3 - b0) shr d; v[o + 5 * s] = (a2 - b1) shr d; v[o + 6 * s] = (a1 - b2) shr d; v[o + 7 * s] = (a0 - b3) shr d
    }
    private fun limited(v: Int) = if (v < 0) 0 else if (v > 255) 255 else v
    private fun rgb(y: Int, b: Int, r: Int): Int { val cb = b - 128; val cr = r - 128; val h = 1 shl 15
        return BLACK or (limited(y + (cr * 91881 + h shr 16)) shl 16) or (limited(y + (cr * -46802 + cb * -22554 + h shr 16)) shl 8) or limited(y + (cb * 116130 + h shr 16)) }

    /** Reads bits, the highest of each byte first. Past the end it reads zeros. */
    class Bits(private val bytes: ByteArray, private var next: Int) {
        private var window = 0L; private var held = 0
        /** A little past the end is fine, because the last tile can end in the last byte. */
        val isPastEnd get() = next > bytes.size + 500
        fun bits(n: Int): Int { while (held < n) { window = (window shl 8) or (if (next < bytes.size) bytes[next].toLong() and 255 else 0); next++; held += 8 }; held -= n; return (window ushr held).toInt() and ((1 shl n) - 1) }
        fun bit() = bits(1) == 1
        /** The ones before the next zero, or -1 for [limit] or more. */
        fun ones(limit: Int): Int { var n = 0; while (bit()) { n++; if (n == limit) return -1 }; return n }
    }
    private companion object {
        const val WHITE = -1; const val BLACK = 0xFF000000.toInt(); const val LAST = 64_999; const val ENTRY = 99
        /** The rest catches runs that go past the end. */
        val ZIGZAG = intArrayOf(0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5, 12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13, 6, 7, 14, 21, 28, 35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51, 58, 59, 52, 45, 38, 31, 39, 46, 53, 60, 61, 54, 47, 55, 62, 63) + IntArray(16) { 63 }
        /** JPEG's standard code for light details (ITU T.81, table K.5). */
        val COUNTS = intArrayOf(0, 2, 1, 3, 3, 2, 4, 3, 5, 5, 4, 4, 0, 0, 1, 125)
        val SYMBOLS = ("01020300041105122131410613516107227114328191A1082342B1C11552D1F02433627282090A161718191A25262728292A3435363738393A434445464748494A535455565758595A636465666768696A737475767778797A" +
            "838485868788898A92939495969798999AA2A3A4A5A6A7A8A9AAB2B3B4B5B6B7B8B9BAC2C3C4C5C6C7C8C9CAD2D3D4D5D6D7D8D9DAE1E2E3E4E5E6E7E8E9EAF1F2F3F4F5F6F7F8F9FA").chunked(2).map { it.toInt(16) }.toIntArray()
        /** 0, the end of the tile, for a code that doesn't exist. */
        fun huffman(b: Bits): Int { var code = 0; var first = 0; var symbol = 0; for (n in COUNTS) { code = (code shl 1) or b.bits(1); if (code - first < n) return SYMBOLS[symbol + code - first]; symbol += n; first = (first + n) shl 1 }; b.bit(); return 0 }
    }
}
