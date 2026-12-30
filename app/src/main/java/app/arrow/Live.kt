package app.arrow

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue

/** One picture of the video. [data] starts at [at], in the form Android's decoders take. */
class LivePicture(val monitor: Int, val key: Boolean, val hevc: Boolean, val width: Int, val height: Int, val number: Int, val data: ByteArray, val at: Int)

/** The messages between Arrow and its small program on a computer. The other half is in setup.sh and windows-sound.cs. */
object LiveWire {
    const val VIDEO = 1; const val SOUND = 2; const val PROBLEM = 9
    private const val HEAD = 15; private const val MOST = 16 shl 20
    /** The place of the monitor is in the Mac's own measure, counted from the top left of the main one. */
    fun show(id: Int, m: Monitor, limit: Int) = byteArrayOf(1, id.toByte()) + u32(m.x) + u32(m.y) + u32(limit)
    fun arrived(number: Int) = byteArrayOf(2) + u32(number)
    val KEY = byteArrayOf(3)
    fun read(input: DataInputStream): Pair<Int, ByteArray> {
        val kind = input.readUnsignedByte(); val length = input.readInt()
        if (length !in 0..MOST) throw IOException("Arrow’s program on the computer sent something unreadable.")
        return kind to ByteArray(length).also { input.readFully(it) }
    }
    fun picture(b: ByteArray): LivePicture {
        if (b.size <= HEAD) throw IOException("An empty picture")
        val n = ByteBuffer.wrap(b); val width = n.getInt(3); val height = n.getInt(7)
        if (width !in 16..8192 || height !in 16..8192) throw IOException("An impossible picture")
        return LivePicture(b[0].toInt() and 255, b[1].toInt() and 1 != 0, b[2].toInt() == 1, width, height, n.getInt(11), b, HEAD)
    }
}

/** A Mac's screen as [video], with its sound. From Windows only the sound. Clicks, keys and the clipboard keep going through screen sharing. */
class Live(private val tunnel: Tunnel, val video: Boolean) {
    private val lock = Any(); private var decoder: Decoder? = null; private var surface: Surface? = null
    private val sounds = LinkedBlockingQueue<ByteArray>()
    @Volatile var muted = false
    @Volatile private var wanted = 0

    private fun write(bytes: ByteArray) = synchronized(tunnel) { tunnel.output.write(bytes); tunnel.output.flush() }
    /** Returns the number its pictures carry. */
    fun show(monitor: Monitor): Int { wanted = (wanted + 1) and 255; write(LiveWire.show(wanted, monitor, 2560)); return wanted }
    /** The old surface is not used any more once this returns. */
    fun showOn(new: Surface?) { synchronized(lock) { decoder?.close(); decoder = null; surface = new } }
    fun askKey() = write(LiveWire.KEY)
    fun close() { tunnel.close(); showOn(null) }

    /** Reads until the Mac hangs up. [shown] is told whenever a picture is really on the screen. */
    fun run(shown: (Int) -> Unit) {
        val input = DataInputStream(BufferedInputStream(tunnel.input, 256 shl 10))
        val speaker = Thread({ speak() }, "live-sound").apply { isDaemon = true; start() }
        // The program on Windows stops by itself when it hears nothing for 15 seconds.
        val sign = if (video) null else Thread({ try { while (true) { write(byteArrayOf(0)); Thread.sleep(4_000) } } catch (_: InterruptedException) {} catch (_: IOException) {} }, "live-sign").apply { isDaemon = true; start() }
        try { while (true) {
            val (kind, body) = LiveWire.read(input)
            when (kind) {
                LiveWire.VIDEO -> { val p = LiveWire.picture(body); write(LiveWire.arrived(p.number)); if (p.monitor == wanted) decode(p, shown) }
                // Sound that comes too late to be played on time is left out.
                LiveWire.SOUND -> if (!muted) { if (sounds.size > 10) sounds.clear(); sounds.add(body) }
                LiveWire.PROBLEM -> throw ScreenProblem(String(body.copyOf(minOf(body.size, 300))))
            }
        } } finally { speaker.interrupt(); sign?.interrupt(); showOn(null) }
    }

    private fun decode(p: LivePicture, shown: (Int) -> Unit) { synchronized(lock) {
        val on = surface ?: return
        if (p.key && decoder?.fits(p) != true) { decoder?.close(); decoder = null; decoder = Decoder(p, on, shown) }
        val d = decoder; if (d == null) return // Until the next picture that stands on its own.
        if (!d.take(p)) { d.close(); decoder = null; askKey() }
    } }

    private class Decoder(private val first: LivePicture, surface: Surface, private val shown: (Int) -> Unit) {
        private val codec = MediaCodec.createDecoderByType(type(first)); @Volatile private var open = true
        private val thread: Thread
        init {
            try {
                codec.configure(MediaFormat.createVideoFormat(type(first), first.width, first.height).apply {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1); setInteger(MediaFormat.KEY_PRIORITY, 0); setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 shl 20)
                }, surface, null, 0)
                codec.start()
            } catch (e: Exception) { codec.release(); throw IOException("This phone can’t play the video.", e) }
            thread = Thread({ show() }, "live-picture").apply { priority = Thread.MAX_PRIORITY; start() }
        }
        private fun type(p: LivePicture) = if (p.hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        fun fits(p: LivePicture) = p.monitor == first.monitor && p.hevc == first.hevc && p.width == first.width && p.height == first.height
        fun take(p: LivePicture): Boolean = try {
            val i = codec.dequeueInputBuffer(200_000); val room = if (i >= 0) codec.getInputBuffer(i) else null; val length = p.data.size - p.at
            if (room == null || room.capacity() < length) false
            else { room.clear(); room.put(p.data, p.at, length); codec.queueInputBuffer(i, 0, length, System.nanoTime() / 1000, 0); true }
        } catch (_: IllegalStateException) { false }
        /** Shows each picture at once. When several are ready, only the newest. */
        private fun show() { val info = MediaCodec.BufferInfo()
            try { while (open) {
                var newest = codec.dequeueOutputBuffer(info, 20_000); if (newest < 0) continue
                while (true) { val next = codec.dequeueOutputBuffer(info, 0); if (next < 0) break; codec.releaseOutputBuffer(newest, false); newest = next }
                codec.releaseOutputBuffer(newest, true); shown(first.monitor)
            } } catch (_: IllegalStateException) {} // Closed, or broken. Then the next picture isn't taken either.
        }
        fun close() { open = false; thread.join(500); runCatching { codec.stop() }; codec.release() }
    }

    private fun speak() {
        val format = AudioFormat.Builder().setSampleRate(48_000).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
        val track = try { AudioTrack.Builder().setAudioFormat(format).setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
            .setBufferSizeInBytes(maxOf(48_000 * 4 / 12, AudioTrack.getMinBufferSize(48_000, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT))).build() } catch (e: Exception) { Log.w("ArrowLive", "No sound: ${e.javaClass.simpleName}"); return }
        try { track.play(); while (true) { val b = sounds.take(); if (track.write(b, 0, b.size) < 0) return } } catch (_: InterruptedException) {} finally { track.release() }
    }
}
