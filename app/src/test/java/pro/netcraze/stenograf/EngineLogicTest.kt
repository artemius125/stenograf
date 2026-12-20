package pro.netcraze.stenograf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pro.netcraze.stenograf.engine.AsrSegment
import pro.netcraze.stenograf.engine.BatchTranscriber
import pro.netcraze.stenograf.engine.SpeechSegmenter
import pro.netcraze.stenograf.engine.TimedWord

class EngineLogicTest {
    @Test fun vadSegmentsRespectHysteresisAndPadding() {
        // 2 c речи, пауза 1 c (склеивается), ещё 1 c речи, затем 2 c тишины.
        val probs = FloatArray(150) { i ->
            when {
                i in 5..54 -> 0.9f
                i in 55..66 -> 0.1f   // 480 мс: меньше порога склейки 700 мс
                i in 67..104 -> 0.8f
                else -> 0.05f
            }
        }
        val segs = SpeechSegmenter.segments(probs, 6000)
        assertEquals(1, segs.size)
        assertEquals(0, segs[0].startSample)
        assertEquals(105 * 640L + 200L * 16L, segs[0].endSample)
    }

    @Test fun vadSplitsLongSpeechAtLongestPause() {
        val probs = FloatArray(1000) { 0.9f }
        for (i in 400..411) probs[i] = 0.05f // 480 мс паузы на 16-й секунде
        val segs = SpeechSegmenter.segments(probs, 40_000)
        assertTrue(segs.size >= 2)
        assertTrue(segs.all { it.endSample > it.startSample })
        assertTrue(segs[0].endSample < segs.last().endSample)
        assertTrue(segs[1].startSample == segs[0].endSample)
    }

    @Test fun vadKeepsShortSilenceInsidePhrase() {
        val probs = FloatArray(100) { 0.9f }
        for (i in 40..44) probs[i] = 0.2f
        val segs = SpeechSegmenter.segments(probs, 4000)
        assertEquals(1, segs.size)
    }

    @Test fun paragraphsAndSrtFromWords() {
        val words = listOf(
            TimedWord("Первое", 0.0, 0.3), TimedWord("длинное", 0.4, 0.8), TimedWord("предложение", 0.9, 1.5), TimedWord("для", 1.6, 1.8), TimedWord("проверки", 1.9, 2.3), TimedWord("абзаца", 2.4, 2.8), TimedWord("завершено.", 2.9, 3.5),
            TimedWord("Второе", 3.6, 3.9), TimedWord("предложение", 4.0, 4.5), TimedWord("тоже", 4.6, 4.9), TimedWord("добавляет", 5.0, 5.4), TimedWord("слов.", 5.5, 5.8),
            TimedWord("Это", 8.0, 8.2), TimedWord("второй", 8.3, 8.6), TimedWord("абзац.", 8.7, 9.1),
        )
        val paragraphs = BatchTranscriber.formatParagraphs(words)
        assertTrue(paragraphs.contains("\n\n"))
        val segs = BatchTranscriber.segmentsFromWords(words)!!
        assertTrue(segs.isNotEmpty())
        val srt = BatchTranscriber.toSrt(listOf(AsrSegment(1000, 2500, "Проверка")))
        assertTrue(srt.contains("00:00:01,000 --> 00:00:02,500"))
        assertTrue(srt.contains("Проверка"))
    }

    @Test fun guardAcceptsFormattingAndRejectsRewriting() {
        val original = "Сегодня мы обсудили ремонт кухни, сроки и бюджет. Мастер приедет в пятницу утром."
        val formatted = "## Ремонт кухни\n\nСегодня мы обсудили ремонт кухни, сроки и бюджет.\n\n- Мастер приедет в пятницу утром."
        assertTrue(LlmFormatter.guard(original, formatted).ok)
        assertFalse(LlmFormatter.guard(original, "Кухня.").ok)
        assertFalse(LlmFormatter.guard(original, "Мы обсудили погоду и отпуск.").ok)
    }

    @Test fun guardToleratesFillerRemoval() {
        val original = "Э-э, ну вот, короче, мы решили поехать в Казань в июле. Билеты купим заранее."
        val formatted = "Мы решили поехать в Казань в июле.\n\nБилеты купим заранее."
        assertTrue(LlmFormatter.guard(original, formatted).ok)
    }

    @Test fun chunksStayWithinLimitAndKeepAllText() {
        val text = (1..80).joinToString(" ") { "Предложение номер $it содержит достаточно слов для проверки разбиения." }
        val chunks = LlmFormatter.chunkText(text, 300)
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.length <= 300 })
        assertEquals(text.replace(Regex("\\s+"), " "), chunks.joinToString(" ").replace(Regex("\\s+"), " "))
    }

    @Test fun cleanOutputStripsCodeFence() {
        assertEquals("# Заголовок\n\nТекст", LlmFormatter.cleanOutput("```markdown\n# Заголовок\n\nТекст\n```"))
    }

    @Test fun publicUniqueNameAvoidsCollisions() {
        assertEquals("Запись.md", PublicFiles.uniqueName("Запись", "md", emptySet()))
        assertEquals("Запись (2).md", PublicFiles.uniqueName("Запись", "md", setOf("Запись.md")))
    }
}
