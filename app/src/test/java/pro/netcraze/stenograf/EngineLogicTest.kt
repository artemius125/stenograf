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

    @Test fun guardRejectsLostNumbers() {
        val original = "Мастер приедет в пятницу в 14:30 и привезёт 3 листа."
        val formatted = "Мастер приедет в пятницу и привезёт несколько листов."
        assertFalse(LlmFormatter.guard(original, formatted).ok)
    }

    @Test fun guardAcceptsNumbersWrittenAsWords() {
        val original = "Выделите 4-5 нот, не больше."
        val formatted = "Выделите четыре-пять нот, не больше."
        assertTrue(LlmFormatter.guard(original, formatted).ok)
    }

    @Test fun guardRejectsHeavyCompression() {
        val original = "Первое предложение содержит важные подробности о ремонте кухни и сроках. Второе предложение добавляет сведения о бюджете и материалах. Третье предложение рассказывает про мастеров и доставку."
        val formatted = "Ремонт кухни: сроки и бюджет."
        assertFalse(LlmFormatter.guard(original, formatted).ok)
    }

    @Test fun guardAllowsCorrectingRecognizedWords() {
        val original = "Много нат запомнили, фа дьес ре и скрипичный клеч. Все а поняли."
        val formatted = "Много нот запомнили: фа-диез, ре и скрипичный ключ. Все поняли."
        assertTrue(LlmFormatter.guard(original, formatted).ok)
    }

    @Test fun markdownToPlainStripsFormatting() {
        val md = "## Заголовок\n\n**Жирный** текст и *курсив*, список:\n\n- первый\n- второй"
        val plain = Exporter.markdownToPlain(md)
        assertFalse(plain.contains("#"))
        assertFalse(plain.contains("**"))
        assertTrue(plain.contains("Жирный текст и курсив"))
        assertTrue(plain.contains("• первый"))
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

    @Test fun postCleanRemovesInterjectionsAndRepeats() {
        val cleaned = LlmFormatter.postClean("Угу. Ну вот загрузка, загрузка. Окей, окей, да. Ага, понял. Это в самом, в самом низу.")
        assertFalse(cleaned.contains("Угу", ignoreCase = true))
        assertFalse(cleaned.contains("Ага", ignoreCase = true))
        assertFalse(cleaned.contains("Ну ", ignoreCase = true))
        assertFalse(cleaned.contains("вот загрузка", ignoreCase = true))
        assertFalse(cleaned.contains("загрузка, загрузка"))
        assertTrue(cleaned.contains("Загрузка"))
        assertTrue(cleaned.contains("Окей, да"))
        assertTrue(cleaned.contains("в самом низу"))
    }

    @Test fun postCleanKeepsMeaningfulWords() {
        val text = "Деталь 5 мм, два типа данных. Так работает насос."
        val cleaned = LlmFormatter.postClean(text)
        assertTrue(cleaned.contains("5 мм"))
        assertTrue(cleaned.contains("два типа данных"))
        assertTrue(cleaned.contains("Так работает насос"))
    }

    @Test fun guardAcceptsCompoundNumbersWrittenAsWords() {
        val original = "Осталось 25 рублей и 21 день."
        val formatted = "Осталось двадцать пять рублей и двадцать один день."
        assertTrue(LlmFormatter.guard(original, formatted).ok)
    }

    @Test fun guardRejectsLostNumberInShortNumericText() {
        val original = "2 3 5"
        assertFalse(LlmFormatter.guard(original, "2 3").ok)
    }

    @Test fun guardIgnoresPronounOne() {
        val original = "Один человек пришёл и принёс документы."
        val formatted = "Человек пришёл и принёс документы."
        assertTrue(LlmFormatter.guard(original, formatted).ok)
    }

    @Test fun guardAcceptsSingleOneAsWordInOutput() {
        val original = "Остался 1 вопрос по расписанию."
        val formatted = "Остался один вопрос по расписанию."
        assertTrue(LlmFormatter.guard(original, formatted).ok)
    }

    @Test fun guardAcceptsCompoundOrdinal() {
        val original = "Остался 21 билет на концерт."
        val formatted = "Остался двадцать первый билет на концерт."
        assertTrue(LlmFormatter.guard(original, formatted).ok)
    }

    @Test fun publicUniqueNameAvoidsCollisions() {
        assertEquals("Запись.md", PublicFiles.uniqueName("Запись", "md", emptySet()))
        assertEquals("Запись (2).md", PublicFiles.uniqueName("Запись", "md", setOf("Запись.md")))
    }
}
