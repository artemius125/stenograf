package pro.netcraze.stenograf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pro.netcraze.stenograf.engine.SpeechSegmenter
import pro.netcraze.stenograf.engine.TimedWord
import java.io.File

class StorageLogicTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun formatBytesAndDuration() {
        assertEquals("512 Б", Storage.formatBytes(512))
        assertTrue(Storage.formatBytes(2L * 1024 * 1024).contains("МБ"))
        assertEquals("2.48 ГБ", Storage.formatBytes(2_481_831_936L))
        assertEquals("0:00", Storage.formatDuration(0))
        assertEquals("1:01", Storage.formatDuration(61_000))
        assertEquals("1:01:01", Storage.formatDuration(3_661_000))
    }

    @Test fun dirSizeCountsNestedFilesAndDeleteRemovesAll() {
        val dir = tmp.newFolder("x")
        File(dir, "a").writeBytes(ByteArray(10))
        File(dir, "sub").mkdirs()
        File(dir, "sub/b").writeBytes(ByteArray(20))
        assertEquals(30L, Storage.dirSize(dir))
        assertTrue(Storage.deleteRecursively(dir))
        assertEquals(0L, Storage.dirSize(dir))
        assertTrue(Storage.deleteRecursively(dir))
    }

    @Test fun vadSplitProducesContiguousCoverage() {
        val probs = FloatArray(1500) { 0.9f }
        // Две короткие паузы: длинный фрагмент > 30 с должен разрезаться по паузе.
        for (i in 300..311) probs[i] = 0.05f
        for (i in 700..711) probs[i] = 0.05f
        val segs = SpeechSegmenter.segments(probs, 60_000)
        assertTrue(segs.size >= 2)
        for (i in 1 until segs.size) assertEquals(segs[i - 1].endSample, segs[i].startSample)
    }
}
