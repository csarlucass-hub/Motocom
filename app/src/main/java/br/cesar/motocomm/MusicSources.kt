package br.cesar.motocomm

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.net.Uri
import android.provider.OpenableColumns
import java.io.IOException
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.math.floor
import kotlin.math.max

/**
 * Fontes de música do NatyCom.
 * Toda música sai em blocos de 20 ms, mono, 16 kHz (320 amostras), o mesmo formato da voz.
 */
interface MusicSource {
    fun start()
    fun stop()
    fun togglePause() {}
    fun next() {}
    fun previous() {}
}

/** Marca o tempo de 20 em 20 ms para a música sair no ritmo certo. */
class Pacer {
    private var next = System.nanoTime()

    fun reset() {
        next = System.nanoTime()
    }

    fun waitNext() {
        next += 20_000_000L
        val wait = next - System.nanoTime()
        if (wait > 0) {
            try { Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt()) } catch (_: InterruptedException) {}
        } else if (wait < -200_000_000L) {
            next = System.nanoTime() // atrasou demais (celular ocupado): recomeça a contagem
        }
    }
}

/** Converte qualquer áudio (estéreo, 44,1/48 kHz...) em mono 16 kHz, cortado em blocos de 20 ms. */
class Resampler(private val outRate: Int = 16000) {
    private val frameSize = outRate / 50
    private val frame = ShortArray(frameSize)
    private var fill = 0
    private var pos = 0.0
    private var last = 0f

    fun reset() {
        fill = 0
        pos = 0.0
        last = 0f
    }

    fun push(interleaved: ShortArray, channels: Int, inRate: Int, emit: (ShortArray) -> Unit) {
        val ch = max(1, channels)
        val n = interleaved.size / ch
        if (n == 0 || inRate <= 0) return
        val mono = FloatArray(n) { i ->
            var s = 0f
            for (c in 0 until ch) s += interleaved[i * ch + c]
            s / ch
        }
        val step = inRate.toDouble() / outRate
        // pos = posição no áudio de entrada; -1 representa a última amostra do bloco anterior
        while (pos < n - 1) {
            val i = floor(pos).toInt()
            val f = (pos - i).toFloat()
            val a = if (i < 0) last else mono[i]
            val b = mono[i + 1]
            frame[fill++] = (a + (b - a) * f).toInt().coerceIn(-32767, 32767).toShort()
            if (fill == frameSize) {
                emit(frame.copyOf())
                fill = 0
            }
            pos += step
        }
        pos -= n
        last = mono[n - 1]
    }
}

/** Modo 1: toca arquivos de música do celular (MP3, M4A, etc.) escolhidos pelo usuário. */
class FileMusicSource(
    private val context: Context,
    private val uris: List<Uri>,
    private val deliver: (ShortArray) -> Unit,
    private val onStatus: (String) -> Unit
) : MusicSource {

    @Volatile private var stopped = false
    @Volatile private var paused = false
    @Volatile private var skip = 0 // 1 = próxima, -1 = anterior
    private var index = 0
    private var worker: Thread? = null

    override fun start() {
        worker = thread(name = "musica-arquivos") { runPlaylist() }
    }

    override fun stop() {
        stopped = true
        worker?.interrupt()
    }

    override fun togglePause() {
        paused = !paused
        onStatus((if (paused) "⏸ " else "▶ ") + nameOf(uris.getOrNull(index)))
    }

    override fun next() { skip = 1 }
    override fun previous() { skip = -1 }

    private fun runPlaylist() {
        val pacer = Pacer()
        while (!stopped && uris.isNotEmpty()) {
            val uri = uris[index]
            onStatus("▶ " + nameOf(uri))
            try {
                playOne(uri, pacer)
            } catch (e: Exception) {
                if (stopped) break
                onStatus("Não consegui tocar " + nameOf(uri))
                try { Thread.sleep(1500) } catch (_: InterruptedException) {}
            }
            if (stopped) break
            val s = skip
            skip = 0
            index = if (s == -1) (index - 1 + uris.size) % uris.size else (index + 1) % uris.size
        }
    }

    private fun playOne(uri: Uri, pacer: Pacer) {
        val extractor = MediaExtractor()
        extractor.setDataSource(context, uri, null)
        var trackIndex = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                trackIndex = i
                format = f
                break
            }
        }
        if (trackIndex < 0 || format == null) {
            extractor.release()
            throw IOException("arquivo sem áudio")
        }
        extractor.selectTrack(trackIndex)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: throw IOException("formato desconhecido")
        var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()
        val resampler = Resampler()
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        pacer.reset()

        val emit: (ShortArray) -> Unit = { block ->
            while (paused && !stopped && skip == 0) {
                try { Thread.sleep(50) } catch (_: InterruptedException) {}
                pacer.reset()
            }
            if (!stopped && skip == 0) {
                pacer.waitNext()
                deliver(block)
            }
        }

        try {
            while (!outputDone && !stopped && skip == 0) {
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val buffer = codec.getInputBuffer(inIndex)
                        val size = if (buffer != null) extractor.readSampleData(buffer, 0) else -1
                        if (size < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIndex = codec.dequeueOutputBuffer(info, 10_000)
                if (outIndex >= 0) {
                    if (info.size > 0) {
                        val out = codec.getOutputBuffer(outIndex)
                        if (out != null) {
                            out.position(info.offset)
                            out.limit(info.offset + info.size)
                            val shorts = out.order(ByteOrder.nativeOrder()).asShortBuffer()
                            val pcm = ShortArray(shorts.remaining())
                            shorts.get(pcm)
                            resampler.push(pcm, channels, rate, emit)
                        }
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = codec.outputFormat
                    rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                }
            }
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            extractor.release()
        }
    }

    private fun nameOf(uri: Uri?): String {
        if (uri == null) return ""
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val name = c.getString(0)
                    if (!name.isNullOrBlank()) return name.substringBeforeLast('.')
                }
            }
        } catch (_: Exception) {}
        return "música"
    }
}

/**
 * Modo 2: compartilha o som que está tocando no celular (Spotify, YouTube Music, rádio...).
 * Precisa de Android 10+ e da autorização de captura que o Android pede toda vez.
 * Alguns apps bloqueiam a captura: aí chega silêncio.
 */
@SuppressLint("MissingPermission", "NewApi")
class CaptureMusicSource(
    private val projection: MediaProjection,
    private val deliver: (ShortArray) -> Unit,
    private val onStatus: (String) -> Unit
) : MusicSource {

    @Volatile private var stopped = false
    @Volatile private var paused = false
    private var worker: Thread? = null

    override fun start() {
        worker = thread(name = "musica-captura") { run() }
    }

    override fun stop() {
        stopped = true
        worker?.interrupt()
    }

    override fun togglePause() {
        paused = !paused
        onStatus(if (paused) "⏸ Som do celular pausado" else "🎵 Compartilhando o som do celular")
    }

    private fun run() {
        var rec: AudioRecord? = null
        try {
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            rec = AudioRecord.Builder()
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(16000)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(max(minBuf, 320 * 2 * 8))
                .setAudioPlaybackCaptureConfig(config)
                .build()
            rec.startRecording()
            onStatus("🎵 Compartilhando o som do celular")
            val block = ShortArray(320)
            while (!stopped) {
                var got = 0
                while (got < block.size && !stopped) {
                    val n = rec.read(block, got, block.size - got)
                    if (n <= 0) break
                    got += n
                }
                if (got == block.size && !paused) deliver(block.copyOf())
            }
        } catch (e: Exception) {
            if (!stopped) onStatus("Não deu para capturar o som do celular")
        } finally {
            try { rec?.stop() } catch (_: Exception) {}
            rec?.release()
            try { projection.stop() } catch (_: Exception) {}
        }
    }
}
