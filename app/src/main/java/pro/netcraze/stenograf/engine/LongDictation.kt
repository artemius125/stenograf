package pro.netcraze.stenograf.engine

/** Audio windows with a four-word replay lead: no silence threshold, VAD, trimming, or endpoint timer. */
object DictationWindows {
    const val SECONDS = 22
    private const val REPLAY_WORDS = 4
    private const val LEAD = 0.12

    /** Replay the last four lexical words, plus 120 ms before their CTC onset.
     * Four words let the next decode hear the phrase that contains the seam
     * instead of starting on its last two words. If the lead-in would fall
     * inside the preceding word, start at that word's end: a new window must
     * never begin in the middle of a word, where CTC can glue its tail to
     * the next word. With no words keep 350 ms. Starting inside a word after
     * the half-window bound is moved to its end. The bound guarantees progress
     * even if a word is followed by a very long pause.
     */
    fun retainFrom(words: List<TimedWord>, duration: Double): Double {
        val spoken = words.filter { w -> w.text.any { it.isLetterOrDigit() } }
        val lower = (duration - SECONDS / 2.0).coerceAtLeast(0.0)
        if (spoken.isEmpty()) return (duration - 0.35).coerceIn(lower, duration)
        val first = maxOf(0, spoken.size - REPLAY_WORDS)
        var start = spoken[first].start - LEAD
        val previous = spoken.getOrNull(first - 1)
        if (previous != null && start < previous.end) start = minOf(previous.end, spoken[first].start)
        start = start.coerceAtLeast(lower)
        // After a long pause the half-window limit can land inside a word.
        // Advance to that word's end rather than cutting it into a new window.
        val spanning = spoken.firstOrNull { start > it.start && start < it.end }
        if (spanning != null) start = spanning.end
        return start.coerceIn(lower, duration)
    }
}

data class TimedWord(val text: String, val start: Double, val end: Double)

/** CTC word times are approximate (40 ms frames), not forced alignment. */
class LongDictation {
    private val words = ArrayList<TimedWord>()
    private var previousEnd = 0.0

    fun append(part: List<TimedWord>, offset: Double, duration: Double = DictationWindows.SECONDS.toDouble()) {
        val overlapEnd = previousEnd
        previousEnd = offset + duration
        if (part.isEmpty()) return
        val incoming = part.map { it.copy(start = it.start + offset, end = it.end + offset) }
        if (words.isEmpty()) { words.addAll(incoming); return }
        val boundary = (offset + overlapEnd) / 2.0
        // Find the same word(s) in the shared audio, with matching times.
        // Timing prevents deleting intentional repetitions elsewhere in the sentence.
        var bestI = -1
        var bestJ = -1
        var bestScore = Double.NEGATIVE_INFINITY
        for (i in words.indices) {
            if (words[i].start < offset - 0.5) continue
            for (j in incoming.indices) {
                if (incoming[j].start > overlapEnd) break
                var count = 0
                while (i + count < words.size && j + count < incoming.size) {
                    val a = words[i + count]; val b = incoming[j + count]
                    val key = key(a.text)
                    if (key.isEmpty() || key != key(b.text) || kotlin.math.abs(a.start - b.start) > 0.8) break
                    count++
                }
                if (count == 0) continue
                if (count == 1 && key(words[i].text).length < 3 &&
                    kotlin.math.abs(words[i].start - incoming[j].start) > 0.4) continue
                val score = count * 10.0 - kotlin.math.abs(incoming[j].start - boundary)
                if (score > bestScore) { bestScore = score; bestI = i; bestJ = j }
            }
        }
        if (bestI >= 0) {
            // Re-decode the complete overlap word in its new context; discard
            // the old window's artificial sentence ending and partial last word.
            val continuation = incoming.drop(bestJ).toMutableList()
            if (bestJ == 0) {
                // The old window saw this word inside its sentence. Preserve
                // that case, including proper names, instead of lowercasing all.
                val original = words[bestI].text.first()
                continuation[0] = continuation[0].copy(text = continuation[0].text.replaceFirstChar {
                    if (original.isLowerCase()) it.lowercase() else it.toString()
                })
            }
            while (words.size > bestI) words.removeAt(words.lastIndex)
            addContinuation(continuation, false)
        } else {
            // No trustworthy lexical anchor: assign words by the centre of the
            // overlap, never concatenate both copies of the shared audio.
            while (words.isNotEmpty() && midpoint(words.last()) >= boundary) words.removeAt(words.lastIndex)
            val first = incoming.indexOfFirst { midpoint(it) >= boundary }
            if (first >= 0) addContinuation(incoming.drop(first), first == 0)
        }
    }

    private fun addContinuation(part: List<TimedWord>, atWindowStart: Boolean) {
        if (part.isEmpty()) return
        val previous = words.lastOrNull()?.text
        val lower = atWindowStart && previous != null && previous.lastOrNull() !in listOf('.', '!', '?')
        words.addAll(if (lower) listOf(part[0].copy(text = part[0].text.replaceFirstChar { it.lowercase() })) + part.drop(1) else part)
    }

    fun text(): String = words.joinToString(" ") { it.text }.trim()

    fun timedWords(): List<TimedWord> = words.toList()

    fun clear() { words.clear(); previousEnd = 0.0 }

    private fun midpoint(w: TimedWord) = (w.start + w.end) / 2
    private fun key(s: String) = s.lowercase().replace('ё', 'е').filter { it.isLetterOrDigit() }
}

/** Small capture packets allow ASR to choose its next boundary after decoding.
 * Recording never waits for recognition and never inspects silence.
 */
class DictationAudio {
    private val pcm = FloatArray(Mel.SR)
    private var count = 0
    var totalSamples = 0L
        private set

    fun push(samples: ShortArray, length: Int, emit: (FloatArray, Double) -> Unit) {
        require(length in 0..samples.size)
        for (i in 0 until length) {
            pcm[count++] = samples[i] / 32768f
            totalSamples++
            if (count == pcm.size) {
                emit(pcm.copyOf(), (totalSamples - count) / Mel.SR.toDouble())
                count = 0
            }
        }
    }

    fun finish(emit: (FloatArray, Double) -> Unit) {
        if (count > 0) emit(pcm.copyOf(count), (totalSamples - count) / Mel.SR.toDouble())
    }
}

/** Recognition-side window with adaptive four-word audio context. */
class DictationBuffer {
    private val pcm = FloatArray(Mel.SR * DictationWindows.SECONDS + Mel.SR)
    var count = 0
        private set
    var offset = 0L
        private set
    private var fresh = 0
    val ready get() = count >= Mel.SR * DictationWindows.SECONDS
    val hasFinal get() = fresh > 0
    fun push(samples: FloatArray) {
        check(count + samples.size <= pcm.size)
        samples.copyInto(pcm, count)
        count += samples.size
        fresh += samples.size
    }
    fun window(): FloatArray = pcm.copyOf(minOf(count, Mel.SR * DictationWindows.SECONDS))
    fun advance(words: List<TimedWord>, length: Int) {
        val cut = (DictationWindows.retainFrom(words, length / Mel.SR.toDouble()) * Mel.SR).toInt()
            .coerceIn(1, length)
        pcm.copyInto(pcm, 0, cut, count)
        count -= cut
        offset += cut
        fresh = (count - (length - cut)).coerceAtLeast(0)
    }
}
