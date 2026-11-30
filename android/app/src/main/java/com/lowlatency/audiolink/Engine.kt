package com.lowlatency.audiolink

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import android.os.SystemClock
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

const val PORT = 51515

object Presets {
    val qualityNames = arrayOf(
        "Muy baja · 8 kHz mono",
        "Baja · 16 kHz mono",
        "Media · 24 kHz estéreo",
        "Alta · 44.1 kHz estéreo",
        "Máxima · 48 kHz estéreo (menor delay)"
    )
    val rates = intArrayOf(8000, 16000, 24000, 44100, 48000)
    val channels = intArrayOf(1, 1, 2, 2, 2)

    val latencyNames = arrayOf(
        "Mínima · 5 ms (puede cortarse)",
        "Baja · 10 ms",
        "Estable · 20 ms"
    )
    val packetMs = intArrayOf(5, 10, 20)
    val prefill = intArrayOf(2, 2, 3)
}

/** Recibe PCM por UDP y lo reproduce con el menor buffer posible. */
class Engine(
    private val host: String,
    private val rate: Int,
    private val ch: Int,
    private val packetMs: Int,
    private val prefill: Int,
    private val onStatus: (String) -> Unit
) {
    @Volatile private var stopped = false
    @Volatile private var lastAudioAt = 0L
    @Volatile private var lastReplyAt = 0L
    @Volatile private var underruns = 0
    private val queue = ArrayBlockingQueue<ByteArray>(prefill + 3)
    private var socket: DatagramSocket? = null

    fun start() {
        Thread({ rxLoop() }, "al-rx").start()
        Thread({ playLoop() }, "al-play").start()
    }

    fun stop() {
        stopped = true
    }

    private fun rxLoop() {
        var addr: InetAddress? = null
        var s: DatagramSocket? = null
        try {
            addr = InetAddress.getByName(host)
            s = DatagramSocket()
            socket = s
            s.soTimeout = 200
            try { s.receiveBufferSize = 65536 } catch (_: Exception) {}

            val hello = "HELLO {\"rate\":$rate,\"ch\":$ch,\"ms\":$packetMs}".toByteArray()
            val startedAt = SystemClock.elapsedRealtime()
            var nextHello = 0L
            var nextStat = startedAt + 1000
            var lastSeq = 0
            var first = true
            var count = 0
            var dropped = 0
            val buf = ByteArray(4096)
            val pkt = DatagramPacket(buf, buf.size)

            while (!stopped) {
                var now = SystemClock.elapsedRealtime()
                if (now >= nextHello) {
                    s.send(DatagramPacket(hello, hello.size, addr, PORT))
                    nextHello = now + 1000
                }
                var got = false
                try {
                    pkt.length = buf.size
                    s.receive(pkt)
                    got = true
                } catch (_: SocketTimeoutException) {
                }
                now = SystemClock.elapsedRealtime()

                if (got) {
                    val len = pkt.length
                    if (len > 5 && buf[0] == 1.toByte()) {
                        val seq = ((buf[1].toInt() and 255) shl 24) or
                                ((buf[2].toInt() and 255) shl 16) or
                                ((buf[3].toInt() and 255) shl 8) or
                                (buf[4].toInt() and 255)
                        val diff = seq - lastSeq
                        if (!first && diff <= 0 && diff > -1000) {
                            dropped++ // paquete tardío o duplicado
                        } else {
                            first = false
                            lastSeq = seq
                            val data = buf.copyOfRange(5, len)
                            if (!queue.offer(data)) {
                                queue.poll() // descarta el más viejo: así el delay no crece
                                queue.offer(data)
                                dropped++
                            }
                            lastAudioAt = now
                            count++
                        }
                    } else if (len >= 2 && buf[0] == 'O'.code.toByte()) {
                        lastReplyAt = now
                    }
                }

                if (now >= nextStat) {
                    nextStat = now + 1000
                    val msg = when {
                        lastReplyAt == 0L && now - startedAt > 3000 ->
                            "Sin respuesta de la PC. Revisa la IP, que AudioLink PC esté abierto y el firewall."
                        lastReplyAt == 0L -> "Conectando..."
                        now - lastAudioAt < 1500 ->
                            "Reproduciendo · $count paq/s · descartados: $dropped · cortes: $underruns"
                        else -> "Conectado, pero no llega audio (reproduce algo en la PC)"
                    }
                    count = 0
                    onStatus(msg)
                }
            }
            val bye = "BYE".toByteArray()
            try { s.send(DatagramPacket(bye, bye.size, addr, PORT)) } catch (_: Exception) {}
        } catch (e: Exception) {
            onStatus("Error: ${e.message}")
        } finally {
            stopped = true
            try { s?.close() } catch (_: Exception) {}
        }
    }

    private fun playLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        var track: AudioTrack? = null
        try {
            val chMask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
            val minBuf = AudioTrack.getMinBufferSize(rate, chMask, AudioFormat.ENCODING_PCM_16BIT)
            val pktBytes = rate * packetMs / 1000 * ch * 2
            val bufSize = maxOf(minBuf, pktBytes * 2)

            val builder = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(chMask)
                        .build()
                )
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
            if (Build.VERSION.SDK_INT >= 26) {
                builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }
            track = builder.build()
            track.play()

            var primed = false
            while (!stopped) {
                if (!primed) {
                    if (queue.size >= prefill) primed = true else { Thread.sleep(1); continue }
                }
                val p = queue.poll(20, TimeUnit.MILLISECONDS)
                if (p == null) {
                    primed = false
                    underruns++
                    continue
                }
                if (track.write(p, 0, p.size) < 0) break
            }
        } catch (e: Exception) {
            onStatus("Error de audio: ${e.message}")
        } finally {
            stopped = true
            try { track?.stop() } catch (_: Exception) {}
            try { track?.release() } catch (_: Exception) {}
        }
    }
}
