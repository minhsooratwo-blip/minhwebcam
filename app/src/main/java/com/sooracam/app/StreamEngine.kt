package com.sooracam.app

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class LiveStats(var w: Int = 0, var h: Int = 0, var fps: Int = 0, var kbps: Int = 0, var latencyMs: Int = 0, var quality: Int = 70, var warning: String = "")

/** Listens for ONE authenticated Windows receiver. No server, no relay: Windows connects straight to this phone. */
class StreamEngine(private val onStatus: (String) -> Unit, private val onStats: (LiveStats) -> Unit) {
    val port = 45454
    @Volatile var token = newToken(); @Volatile var tokenExpiry = System.currentTimeMillis() + TOKEN_TTL_MS
    @Volatile var micMuted = false; @Volatile var micGain = 1.0f
    @Volatile var videoOn = true; @Volatile var audioOn = true
    @Volatile var maxMbps = 4; @Volatile var targetFps = 30
    private val running = AtomicBoolean(false)
    @Volatile private var chan: SecureChannel? = null
    private var server: ServerSocket? = null
    private var audioThread: Thread? = null
    private val stats = LiveStats()
    private val frameCount = AtomicInteger(); private val byteCount = AtomicInteger()
    private var lastFrameNs = 0L; private var failedAttempts = 0

    companion object {
        const val TOKEN_TTL_MS = 5 * 60 * 1000L
        private const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
        fun newToken(): String { val r = SecureRandom(); return (1..8).map { ALPHABET[r.nextInt(ALPHABET.length)] }.joinToString("").chunked(4).joinToString("-") }
        private fun epochMicros() = System.currentTimeMillis() * 1000
    }

    fun regenerateToken() { token = newToken(); tokenExpiry = System.currentTimeMillis() + TOKEN_TTL_MS; failedAttempts = 0 }
    val tokenValid get() = System.currentTimeMillis() < tokenExpiry
    val connected get() = chan != null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        if (!tokenValid) regenerateToken()
        Thread { acceptLoop() }.apply { isDaemon = true; start() }
        Thread { statsLoop() }.apply { isDaemon = true; start() }
        onStatus("Waiting for Windows to connect on port $port")
    }

    fun stop() {
        running.set(false); chan?.close(); chan = null
        try { server?.close() } catch (_: Exception) {}
        onStatus("Stopped")
    }

    private fun acceptLoop() {
        // Auto-recovery: if the listening socket fails (Wi-Fi change, etc.) it is re-created until stopped.
        while (running.get()) {
            try { server = ServerSocket().apply { reuseAddress = true; bind(java.net.InetSocketAddress(port)) } }
            catch (e: Exception) { onStatus("Cannot listen on $port (${e.message}) - retrying"); try { Thread.sleep(2000) } catch (_: Exception) {}; continue }
            while (running.get()) {
                val s: Socket = try { server!!.accept() } catch (_: Exception) { break }
                if (chan != null) { s.close(); continue }       // single session only
                if (failedAttempts >= 5) { s.close(); onStatus("Too many failed pairings - tap New pairing token"); continue }
                s.tcpNoDelay = true; s.soTimeout = 8000
                Thread { session(s) }.apply { isDaemon = true; start() }
            }
            try { server?.close() } catch (_: Exception) {}
            if (running.get()) { onStatus("Listener restarted"); try { Thread.sleep(1000) } catch (_: Exception) {} }
        }
    }

    fun sendInfo(kv: String) { try { chan?.send(MsgType.INFO, epochMicros(), kv.toByteArray()) } catch (_: Exception) {} }

    private fun session(s: Socket) {
        val ch = try { SecureChannel.accept(s, token) { tokenValid } } catch (e: Exception) { s.close(); null }
        if (ch == null) { failedAttempts++; onStatus(if (!tokenValid) "Rejected: token expired" else "Rejected: wrong token"); return }
        s.soTimeout = 7000; chan = ch; failedAttempts = 0
        onStatus("Receiver connected (encrypted)")
        startAudio()
        try {
            while (running.get()) {
                val (type, ts, p) = ch.receive()
                when (type) {
                    MsgType.PING -> ch.send(MsgType.PONG, epochMicros(), p)
                    MsgType.PONG -> { var sent = 0L; for (i in 0 until 8) sent = (sent shl 8) or (p[i].toLong() and 0xff); stats.latencyMs = ((epochMicros() - sent) / 2000).toInt() }
                    MsgType.CONTROL -> applyControl(String(p, Charsets.UTF_8))
                }
            }
        } catch (_: Exception) { }
        chan = null; ch.close(); stopAudio()
        if (running.get()) onStatus("Receiver disconnected - waiting for reconnect")
    }

    private fun applyControl(kv: String) {
        kv.split(';').forEach {
            val (k, v) = it.split('=').let { a -> a[0] to a.getOrElse(1) { "" } }
            when (k) {
                "video" -> videoOn = v == "1"
                "audio" -> audioOn = v == "1"
                "fps" -> targetFps = v.toIntOrNull() ?: 30
                "mbps" -> maxMbps = v.toIntOrNull() ?: 4
            }
        }
    }

    /** Called from CameraX ImageAnalysis for each frame. Frames are only encoded while a receiver is authenticated. */
    fun onCameraFrame(img: ImageProxy) {
        try {
            val ch = chan ?: return
            if (!videoOn) return
            val now = System.nanoTime()
            if (now - lastFrameNs < 1_000_000_000L / targetFps - 2_000_000L) return
            lastFrameNs = now
            val jpeg = toJpeg(img, stats.quality)
            val w = img.width; val h = img.height
            val rot = img.imageInfo.rotationDegrees
            val (ow, oh) = if (rot == 90 || rot == 270) h to w else w to h
            val payload = ByteArray(4 + jpeg.size)
            payload[0] = (ow shr 8).toByte(); payload[1] = ow.toByte(); payload[2] = (oh shr 8).toByte(); payload[3] = oh.toByte()
            jpeg.copyInto(payload, 4)
            val t0 = System.nanoTime()
            ch.send(MsgType.VIDEO, epochMicros(), payload)
            val sendMs = (System.nanoTime() - t0) / 1_000_000
            frameCount.incrementAndGet(); byteCount.addAndGet(payload.size); stats.w = ow; stats.h = oh
            adapt(sendMs)
        } catch (_: Exception) { } finally { img.close() }
    }

    /** Adaptive bitrate: lower JPEG quality when sends are slow or throughput is above the cap. */
    private fun adapt(sendMs: Long) {
        val capKbps = maxMbps * 1000
        if (sendMs > 40 || stats.kbps > capKbps) stats.quality = (stats.quality - 5).coerceAtLeast(30)
        else if (sendMs < 15 && stats.kbps < capKbps * 0.7) stats.quality = (stats.quality + 2).coerceAtMost(90)
        stats.warning = when {
            stats.quality <= 35 -> "Network too slow: quality reduced to the minimum"
            stats.fps in 1 until (targetFps * 0.7).toInt() -> "Cannot sustain ${targetFps} FPS (getting ${stats.fps})"
            else -> ""
        }
    }

    // NOTE: JPEG via YuvImage runs on the CPU (hardware JPEG is not exposed to apps). H.264 MediaCodec is the planned upgrade.
    private fun toJpeg(img: ImageProxy, q: Int): ByteArray {
        val y = img.planes[0]; val u = img.planes[1]; val v = img.planes[2]
        val w = img.width; val h = img.height
        val nv21 = ByteArray(w * h * 3 / 2)
        var pos = 0
        for (row in 0 until h) { y.buffer.position(row * y.rowStride); y.buffer.get(nv21, pos, w); pos += w }
        for (row in 0 until h / 2) for (col in 0 until w / 2) {
            val ui = row * u.rowStride + col * u.pixelStride; val vi = row * v.rowStride + col * v.pixelStride
            nv21[pos++] = v.buffer.get(vi); nv21[pos++] = u.buffer.get(ui)
        }
        val bos = ByteArrayOutputStream(w * h / 6)
        YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), q, bos)
        return bos.toByteArray()   // activity is locked to landscape so sensor rotation is 0; portrait streaming is a known limitation
    }

    private fun startAudio() {
        if (audioThread != null) return
        audioThread = Thread {
            val rate = 48000
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = try { AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 4096)) } catch (e: SecurityException) { return@Thread }
            val buf = ByteArray(rate / 100 * 2 * 2)   // 20 ms
            rec.startRecording()
            try {
                while (running.get() && chan != null) {
                    val n = rec.read(buf, 0, buf.size); if (n <= 0) continue
                    val ch = chan ?: break
                    if (!audioOn) continue
                    val pcm = buf.copyOf(n)
                    if (micMuted) pcm.fill(0) else if (micGain != 1.0f) applyGain(pcm)
                    val p = ByteArray(5 + n); p[0] = (rate shr 24).toByte(); p[1] = (rate shr 16).toByte(); p[2] = (rate shr 8).toByte(); p[3] = rate.toByte(); p[4] = 1
                    pcm.copyInto(p, 5)
                    ch.send(MsgType.AUDIO, epochMicros(), p)   // same wall-clock timestamp base as video => A/V sync on the receiver
                }
            } catch (_: Exception) { } finally { rec.stop(); rec.release() }
        }.apply { isDaemon = true; start() }
    }
    private fun stopAudio() { audioThread = null }
    private fun applyGain(b: ByteArray) {
        var i = 0
        while (i + 1 < b.size) { val s = ((b[i + 1].toInt() shl 8) or (b[i].toInt() and 0xff)).toShort().toInt(); val g = (s * micGain).toInt().coerceIn(-32768, 32767); b[i] = g.toByte(); b[i + 1] = (g shr 8).toByte(); i += 2 }
    }

    private fun statsLoop() {
        var lastBytes = 0
        while (running.get()) {
            Thread.sleep(1000)
            stats.fps = frameCount.getAndSet(0); val b = byteCount.getAndSet(0); stats.kbps = b * 8 / 1000
            chan?.let { try { it.send(MsgType.PING, epochMicros(), ByteArray(8).also { a -> val t = epochMicros(); for (i in 0 until 8) a[i] = (t shr (56 - 8 * i)).toByte() }) } catch (_: Exception) {} }
            onStats(stats.copy())
            if (chan == null && !tokenValid) onStatus("Pairing token expired - tap New token")
        }
    }
}
