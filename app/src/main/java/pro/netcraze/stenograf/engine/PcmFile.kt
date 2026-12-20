package pro.netcraze.stenograf.engine

import java.io.File
import java.io.RandomAccessFile
import kotlin.math.ceil

/** Потоковый доступ к временному PCM 16 кГц моно signed 16-bit little-endian. */
class PcmFile(val file: File) : AutoCloseable {
    val totalSamples: Long
    private val raf: RandomAccessFile

    init {
        require(file.isFile) { "Нет PCM-файла: ${file.name}" }
        totalSamples = file.length() / 2
        raf = RandomAccessFile(file, "r")
    }

    val durationMs: Long get() = totalSamples * 1000L / Mel.SR

    fun readFloat(startSample: Long, count: Int): FloatArray {
        val out = FloatArray(count)
        if (count <= 0 || startSample >= totalSamples) return out
        val available = minOf(count.toLong(), totalSamples - startSample).toInt()
        raf.seek(startSample * 2)
        val bytes = ByteArray(available * 2)
        var read = 0
        while (read < bytes.size) {
            val n = raf.read(bytes, read, bytes.size - read)
            if (n < 0) break
            read += n
        }
        val n = read / 2
        for (i in 0 until n) {
            val lo = bytes[i * 2].toInt() and 0xff
            val hi = bytes[i * 2 + 1].toInt()
            out[i] = ((hi shl 8) or lo).toShort() / 32768f
        }
        return out
    }

    override fun close() = raf.close()
}

/** GigaAM VAD (ONNX, MIT): окна по 10 с, вероятность речи каждые 40 мс. */
class GigaamVad(modelPath: String, threads: Int = 2) : AutoCloseable {
    private val env = ai.onnxruntime.OrtEnvironment.getEnvironment().also { it.setTelemetry(false) }
    private val session: ai.onnxruntime.OrtSession

    init {
        session = ai.onnxruntime.OrtSession.SessionOptions().use { opts ->
            opts.setIntraOpNumThreads(threads.coerceAtLeast(1))
            opts.setInterOpNumThreads(1)
            opts.setCPUArenaAllocator(false)
            env.createSession(modelPath, opts)
        }
    }

    data class Scan(val probabilities: FloatArray, val windows: Int, val inferenceMs: Long)

    fun scan(pcm: PcmFile, cancelled: () -> Boolean = { false }): Scan {
        val began = android.os.SystemClock.elapsedRealtime()
        val windowSamples = 160_160
        val stepSamples = 160_000
        val frameSamples = 640
        val framesTotal = ((pcm.totalSamples + frameSamples - 1) / frameSamples).toInt()
        val out = FloatArray(framesTotal)
        val mel = Mel()
        var start = 0L
        var windows = 0
        while (start < pcm.totalSamples) {
            if (cancelled()) throw java.util.concurrent.CancellationException("Отменено")
            val remaining = minOf(windowSamples.toLong(), pcm.totalSamples - start).toInt()
            val window = FloatArray(windowSamples)
            val samples = pcm.readFloat(start, remaining)
            samples.copyInto(window, 0, 0, samples.size)
            mel.reset()
            mel.push(window, remaining)
            val frames = minOf(mel.count, 1000)
            if (frames == 0) break
            val features = mel.features(0, frames)
            val logits: FloatArray
            ai.onnxruntime.OnnxTensor.createTensor(
                env, java.nio.FloatBuffer.wrap(features), longArrayOf(1, Mel.N_MELS.toLong(), frames.toLong())
            ).use { ft ->
                ai.onnxruntime.OnnxTensor.createTensor(
                    env, java.nio.LongBuffer.wrap(longArrayOf(frames.toLong())), longArrayOf(1)
                ).use { lt ->
                    session.run(mapOf("features" to ft, "lengths" to lt)).use { res ->
                        @Suppress("UNCHECKED_CAST")
                        logits = (res[0].value as Array<FloatArray>)[0]
                    }
                }
            }
            val validByAudio = ceil(remaining / frameSamples.toDouble()).toInt()
            val validByModel = (frames + 3) / 4
            val valid = minOf(logits.size, minOf(validByAudio, validByModel))
            val base = (start / frameSamples).toInt()
            for (i in 0 until valid) {
                val x = logits[i]
                val p = if (x >= 0f) 1f / (1f + kotlin.math.exp(-x)) else {
                    val e = kotlin.math.exp(x); e / (1f + e)
                }
                if (base + i < out.size) out[base + i] = p
            }
            start += stepSamples
            windows++
        }
        return Scan(out, windows, android.os.SystemClock.elapsedRealtime() - began)
    }

    override fun close() = session.close()
}

data class SpeechSegment(val startSample: Long, val endSample: Long) {
    val startMs: Long get() = startSample * 1000L / Mel.SR
    val endMs: Long get() = endSample * 1000L / Mel.SR
    val durationMs: Long get() = endMs - startMs
}

/**
 * Нарезка по правилам GigaAM long-form: порог начала 0.5, конца 0.35, склейка пауз
 * до 700 мс, запас 200 мс, фрагмент до 30 с с разрезом по самой длинной паузе
 * (или минимуму вероятности речи, если пауз нет).
 */
object SpeechSegmenter {
    const val FRAME_MS = 40.0
    const val START_THRESHOLD = 0.5f
    const val END_THRESHOLD = 0.35f
    const val MERGE_PAUSE_MS = 700.0
    const val PAD_MS = 200.0
    const val MAX_SEGMENT_MS = 30_000.0
    const val MIN_SPEECH_MS = 200.0

    fun segments(probabilities: FloatArray, durationMs: Long): List<SpeechSegment> {
        if (probabilities.isEmpty() || durationMs <= 0) return emptyList()
        val raw = ArrayList<Pair<Double, Double>>()
        var start = -1
        var silence = -1
        for (i in probabilities.indices) {
            val p = probabilities[i]
            if (start >= 0) {
                if (p < END_THRESHOLD) {
                    if (silence < 0) silence = i
                    if ((i - silence) * FRAME_MS >= MERGE_PAUSE_MS) {
                        raw += (start * FRAME_MS) to (silence * FRAME_MS)
                        start = -1; silence = -1
                    }
                } else {
                    silence = -1
                }
            } else if (p >= START_THRESHOLD) {
                start = i
            }
        }
        if (start >= 0) raw += (start * FRAME_MS) to (if (silence >= 0) silence * FRAME_MS else durationMs.toDouble())

        val result = ArrayList<SpeechSegment>()
        val duration = durationMs.toDouble()
        for ((rawStart, rawEnd) in raw) {
            if (rawEnd - rawStart < MIN_SPEECH_MS) continue
            val pieces = ArrayList<Pair<Double, Double>>()
            splitLong(rawStart, rawEnd, probabilities, durationMs, pieces)
            for ((index, piece) in pieces.withIndex()) {
                val s = if (index == 0) maxOf(0.0, piece.first - PAD_MS) else piece.first
                val e = if (index == pieces.lastIndex) minOf(duration, piece.second + PAD_MS) else piece.second
                val ss = (s / 1000.0 * Mel.SR).toLong().coerceIn(0L, durationMs * 16L)
                val ee = (e / 1000.0 * Mel.SR).toLong().coerceIn(ss, durationMs * 16L)
                if (ee > ss) result += SpeechSegment(ss, ee)
            }
        }
        return result
    }

    private fun splitLong(start: Double, end: Double, probs: FloatArray, durationMs: Long, out: MutableList<Pair<Double, Double>>) {
        var s = start
        while (end - s > MAX_SEGMENT_MS) {
            val cut = bestCut(s, minOf(end, s + MAX_SEGMENT_MS), probs, durationMs)
            out += s to cut
            s = cut
        }
        if (end > s) out += s to end
    }

    private fun bestCut(start: Double, limit: Double, probs: FloatArray, durationMs: Long): Double {
        val fromFrame = (start / FRAME_MS).toInt().coerceIn(0, probs.size)
        val toFrame = (limit / FRAME_MS).toInt().coerceIn(fromFrame, probs.size)
        val searchFrom = ((start + 2000.0) / FRAME_MS).toInt().coerceIn(fromFrame, toFrame)
        val searchTo = ((limit - 500.0) / FRAME_MS).toInt().coerceIn(searchFrom, toFrame)
        if (searchTo <= searchFrom) return ((start + limit) / 2.0).coerceIn(start + 1, limit - 1)
        // Самая длинная подходящая пауза.
        var bestRunStart = -1; var bestRunLen = 0; var runStart = -1
        for (i in searchFrom until searchTo) {
            if (probs[i] < END_THRESHOLD) {
                if (runStart < 0) runStart = i
                val len = i - runStart + 1
                if (len > bestRunLen) { bestRunLen = len; bestRunStart = runStart }
            } else runStart = -1
        }
        if (bestRunStart >= 0 && bestRunLen * FRAME_MS >= 80.0) {
            return ((bestRunStart + bestRunLen / 2.0) * FRAME_MS).coerceIn(start + 1, limit - 1)
        }
        // Паузы нет — минимум сглаженной вероятности речи.
        val smooth = 12
        var bestFrame = (searchFrom + searchTo) / 2
        var bestAverage = Double.MAX_VALUE
        for (i in searchFrom until searchTo) {
            var sum = 0.0; var count = 0
            for (j in maxOf(0, i - smooth)..minOf(probs.size - 1, i + smooth)) { sum += probs[j]; count++ }
            val average = sum / count
            if (average < bestAverage) { bestAverage = average; bestFrame = i }
        }
        return (bestFrame * FRAME_MS).coerceIn(start + 1, limit - 1)
    }
}
