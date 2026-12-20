package pro.netcraze.stenograf.engine

import java.util.concurrent.CancellationException

enum class SegmentationMode { WINDOWS_22S, VAD }

data class AsrSegment(val startMs: Long, val endMs: Long, val text: String)

data class AsrOutcome(
    val mode: SegmentationMode,
    val text: String,
    val words: List<TimedWord>,
    val segments: List<AsrSegment>,
    val durationMs: Long,
    val asrMs: Long,
    val vadMs: Long,
    val threadCount: Int,
    val speechMs: Long,
    val windowCount: Int,
)

/**
 * Пакетное распознавание подготовленного PCM-файла.
 * WINDOWS_22S — проверенный LongDictation (22 с, 4 слова перекрытия, без VAD).
 * VAD — GigaAM VAD + фрагменты до 30 с с таймкодами.
 */
class BatchTranscriber(
    private val recognizer: Recognizer,
    private val vad: GigaamVad?,
    private val threads: Int,
) : AutoCloseable {

    fun transcribe(
        pcm: PcmFile,
        mode: SegmentationMode,
        cancelled: () -> Boolean = { false },
        progress: (processedMs: Long, totalMs: Long, stage: String) -> Unit = { _, _, _ -> },
    ): AsrOutcome {
        val began = android.os.SystemClock.elapsedRealtime()
        val durationMs = pcm.durationMs
        return when (mode) {
            SegmentationMode.WINDOWS_22S -> transcribeWindows(pcm, durationMs, began, cancelled, progress)
            SegmentationMode.VAD -> transcribeVad(pcm, durationMs, began, cancelled, progress)
        }
    }

    private fun transcribeWindows(
        pcm: PcmFile, durationMs: Long, began: Long, cancelled: () -> Boolean,
        progress: (Long, Long, String) -> Unit,
    ): AsrOutcome {
        val buffer = DictationBuffer()
        val long = LongDictation()
        val mel = Mel()
        var readSamples = 0L
        var lastProgressMs = -1L
        var windows = 0
        fun report(force: Boolean = false) {
            val ms = (buffer.offset * 1000L / Mel.SR).coerceAtMost(durationMs)
            if (force || ms - lastProgressMs >= 1000 || ms >= durationMs) {
                if (ms >= lastProgressMs || force) { lastProgressMs = ms; progress(ms, durationMs, "Распознавание") }
            }
        }
        fun decode() {
            if (cancelled()) throw CancellationException("Отменено")
            val window = buffer.window()
            mel.reset()
            mel.push(window, window.size)
            val words = if (mel.count == 0) emptyList() else recognizer.words(mel.features(0, mel.count), mel.count)
            long.append(words, buffer.offset / Mel.SR.toDouble(), window.size / Mel.SR.toDouble())
            buffer.advance(words, window.size)
            windows++
            report()
        }
        while (readSamples < pcm.totalSamples) {
            if (cancelled()) throw CancellationException("Отменено")
            val chunk = pcm.readFloat(readSamples, Mel.SR)
            readSamples += chunk.size
            buffer.push(chunk)
            if (buffer.ready) decode()
        }
        if (buffer.hasFinal) decode()
        report(true)
        val words = long.timedWords()
        val segments = segmentsFromWords(words) ?: emptyList()
        val elapsed = android.os.SystemClock.elapsedRealtime() - began
        return AsrOutcome(
            mode = SegmentationMode.WINDOWS_22S,
            text = joinWords(words),
            words = words,
            segments = segments,
            durationMs = durationMs,
            asrMs = elapsed,
            vadMs = 0,
            threadCount = threads,
            speechMs = durationMs,
            windowCount = windows,
        )
    }

    private fun transcribeVad(
        pcm: PcmFile, durationMs: Long, began: Long, cancelled: () -> Boolean,
        progress: (Long, Long, String) -> Unit,
    ): AsrOutcome {
        if (vad == null) error("Модель GigaAM VAD не установлена")
        progress(0, durationMs, "Поиск речи")
        val scan = vad.scan(pcm, cancelled)
        val speech = SpeechSegmenter.segments(scan.probabilities, durationMs)
        progress(0, durationMs, "Распознавание")
        val words = ArrayList<TimedWord>()
        val segments = ArrayList<AsrSegment>()
        val mel = Mel()
        val speechMs = speech.sumOf { it.durationMs }
        for ((index, seg) in speech.withIndex()) {
            if (cancelled()) throw CancellationException("Отменено")
            val length = (seg.endSample - seg.startSample).toInt()
            val samples = pcm.readFloat(seg.startSample, length)
            mel.reset()
            mel.push(samples, samples.size)
            val relative = if (mel.count == 0) emptyList() else recognizer.words(mel.features(0, mel.count), mel.count)
            val offset = seg.startSample / Mel.SR.toDouble()
            val absolute = relative.map { it.copy(start = it.start + offset, end = it.end + offset) }
            words.addAll(absolute)
            val segText = joinWords(absolute)
            if (segText.isNotBlank()) {
                segments += AsrSegment(seg.startMs, seg.endMs, segText)
            }
            val processed = speech.take(index + 1).sumOf { it.durationMs }
            progress(minOf(processed, durationMs), durationMs, "Распознавание ${index + 1}/${speech.size}")
        }
        progress(durationMs, durationMs, "Распознавание")
        val elapsed = android.os.SystemClock.elapsedRealtime() - began
        return AsrOutcome(
            mode = SegmentationMode.VAD,
            text = segments.joinToString(" ") { it.text }.trim(),
            words = words,
            segments = segments,
            durationMs = durationMs,
            asrMs = elapsed,
            vadMs = scan.inferenceMs,
            threadCount = threads,
            speechMs = speechMs,
            windowCount = speech.size,
        )
    }

    override fun close() {
        vad?.close()
    }

    companion object {
        fun joinWords(words: List<TimedWord>): String =
            words.joinToString(" ") { it.text }.replace(Regex("\\s+"), " ").trim()

        /** Для режима без VAD: группируем по концам предложений и длинным паузам. */
        fun segmentsFromWords(words: List<TimedWord>): List<AsrSegment>? {
            if (words.isEmpty()) return null
            val out = ArrayList<AsrSegment>()
            var start = words.first().start
            var text = StringBuilder()
            for ((i, w) in words.withIndex()) {
                if (text.isNotEmpty()) text.append(' ')
                text.append(w.text)
                val last = w.text.trimEnd('"', '»', ')')
                val endSentence = last.endsWith('.') || last.endsWith('!') || last.endsWith('?')
                val next = words.getOrNull(i + 1)
                val gap = if (next != null) next.start - w.end else 0.0
                val dur = w.end - start
                if (next == null || (endSentence && (gap >= 0.6 || dur >= 8.0)) || gap >= 1.8 || dur >= 22.0) {
                    out += AsrSegment((start * 1000).toLong().coerceAtLeast(0), (w.end * 1000).toLong(), text.toString().trim())
                    if (next != null) { start = next.start; text = StringBuilder() }
                }
            }
            return out
        }

        /** Детерминированные абзацы без LLM: по паузам, длине и границам предложений. */
        fun formatParagraphs(words: List<TimedWord>): String {
            if (words.isEmpty()) return ""
            val paragraphs = ArrayList<String>()
            var current = StringBuilder()
            var start = words.first().start
            var sentences = 0
            for ((i, w) in words.withIndex()) {
                if (current.isNotEmpty()) current.append(' ')
                current.append(w.text)
                val last = w.text.trimEnd('"', '»', ')')
                if (last.endsWith('.') || last.endsWith('!') || last.endsWith('?')) sentences++
                val next = words.getOrNull(i + 1) ?: continue
                val gap = next.start - w.end
                val dur = w.end - start
                val pauseBreak = gap >= 1.4 && current.length >= 80
                val longBreak = dur >= 24.0 || current.length >= 420
                val sentenceBreak = sentences >= 4 && gap >= 0.35
                if (pauseBreak || longBreak || sentenceBreak) {
                    paragraphs += current.toString().trim()
                    current = StringBuilder(); start = next.start; sentences = 0
                }
            }
            if (current.isNotEmpty()) paragraphs += current.toString().trim()
            return paragraphs.joinToString("\n\n")
        }

        fun toSrt(segments: List<AsrSegment>): String {
            fun ts(ms: Long): String {
                val h = ms / 3_600_000; val m = (ms / 60_000) % 60; val s = (ms / 1000) % 60
                return "%02d:%02d:%02d,%03d".format(h, m, s, ms % 1000)
            }
            return segments.mapIndexed { index, seg ->
                "${index + 1}\n${ts(seg.startMs)} --> ${ts(seg.endMs)}\n${seg.text}\n"
            }.joinToString("\n")
        }
    }
}
