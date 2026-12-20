package pro.netcraze.stenograf

import android.content.Context
import pro.netcraze.stenograf.engine.Mel
import java.io.File
import java.security.MessageDigest
import java.util.Locale

object Assets {
    const val VAD_ASSET = "gigaam_vad.onnx"
    const val VAD_SHA256 = "d1f2e2626681d7556b4668ef28e8c5b849c845c0be8e792fdf51d2f78d397e0e"
}

object Storage {
    fun modelsDir(ctx: Context) = File(ctx.filesDir, "models")
    fun vadDir(ctx: Context) = File(modelsDir(ctx), "vad")
    fun vadFile(ctx: Context) = File(vadDir(ctx), "vad.onnx")
    fun llmDir(ctx: Context) = File(modelsDir(ctx), "llm")
    fun transcriptsDir(ctx: Context) = File(ctx.filesDir, "transcripts")
    fun transcriptDir(ctx: Context, id: String) = File(transcriptsDir(ctx), id)
    fun logsDir(ctx: Context) = File(ctx.filesDir, "logs")
    fun workDir(ctx: Context) = File(ctx.cacheDir, "work")
    fun jobWorkDir(ctx: Context, jobId: String) = File(workDir(ctx), jobId)
    fun shareDir(ctx: Context) = File(ctx.cacheDir, "share")
    fun dbFile(ctx: Context) = ctx.getDatabasePath("transcripts.db")

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Копирует GigaAM VAD из APK один раз и сверяет SHA-256. */
    @Synchronized
    fun ensureVadInstalled(ctx: Context): File {
        val dest = vadFile(ctx)
        if (dest.isFile && dest.length() == 8_052_755L && sha256(dest) == Assets.VAD_SHA256) return dest
        val dir = vadDir(ctx)
        if (!dir.isDirectory && !dir.mkdirs()) error("Не удалось создать каталог VAD")
        val tmp = File(dir, ".vad-${System.nanoTime()}.tmp")
        try {
            ctx.assets.open(Assets.VAD_ASSET).use { input -> tmp.outputStream().use { input.copyTo(it) } }
            check(sha256(tmp) == Assets.VAD_SHA256) { "Повреждён файл GigaAM VAD" }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            check(sha256(dest) == Assets.VAD_SHA256) { "Не удалось установить GigaAM VAD" }
            return dest
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    /** Подчистка осиротевших временных файлов моделей при запуске (не трогает .download.part для докачки). */
    fun cleanupOrphans(ctx: Context) {
        runCatching {
            val models = modelsDir(ctx)
            models.listFiles()?.filter { it.name.startsWith(".stage-") || it.name.startsWith(".invalid-") }?.forEach { it.deleteRecursively() }
            vadDir(ctx).listFiles()?.filter { it.name.startsWith(".vad-") && it.name.endsWith(".tmp") }?.forEach { it.delete() }
            // Частичная загрузка старой версии: переносим в новый файл, чтобы не терять скачанное.
            val legacy = File(llmDir(ctx), ".download.part")
            val migrated = LlmModel.partialFile(ctx, LlmModel.GEMMA)
            if (legacy.isFile) {
                if (!migrated.exists() && legacy.length() in 1..LlmModel.GEMMA.expectedBytes) {
                    if (!legacy.renameTo(migrated)) legacy.delete()
                } else legacy.delete()
            }
            llmDir(ctx).listFiles()?.filter { it.name == ".import.part" || it.name.endsWith(".import.part") }?.forEach { it.delete() }
            if (LlmModel.ALL.none { LlmModel.isInstalled(ctx, it) }) deleteRecursively(File(ctx.cacheDir, "llm"))
        }
    }

    fun dirSize(dir: File): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        var total = 0L
        dir.walkTopDown().maxDepth(8).forEach { if (it.isFile) total += it.length() }
        return total
    }

    fun deleteRecursively(dir: File): Boolean = if (!dir.exists()) true else dir.deleteRecursively()

    fun formatBytes(bytes: Long): String {
        if (bytes < 1000) return "$bytes Б"
        val kb = bytes / 1000.0
        if (kb < 1000) return "%.1f КБ".format(Locale.ROOT, kb)
        val mb = kb / 1000.0
        if (mb < 1000) return "%.1f МБ".format(Locale.ROOT, mb)
        return "%.2f ГБ".format(Locale.ROOT, mb / 1000.0)
    }

    fun formatDuration(ms: Long): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        val h = totalSec / 3600; val m = (totalSec % 3600) / 60; val s = totalSec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    fun pcmDurationMs(file: File): Long = file.length() / 2 * 1000L / Mel.SR
}
