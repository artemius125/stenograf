package pro.netcraze.stenograf

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object AudioExtractor {
    data class Extracted(val pcmBytes: Long, val elapsedMs: Long)

    /**
     * Декодирует аудиодорожку любого поддерживаемого ffmpeg файла в PCM 16 кГц моно s16le.
     * Для content:// используется штатный SAF-доступ FFmpegKit без копирования исходника.
     */
    fun extractPcm(
        ctx: Context,
        input: String,
        outFile: File,
        cancelled: () -> Boolean,
        onProgress: (processedMs: Long) -> Unit = {},
    ): Extracted {
        val began = android.os.SystemClock.elapsedRealtime()
        outFile.parentFile?.mkdirs()
        if (outFile.exists()) outFile.delete()
        val args = arrayOf(
            "-y", "-hide_banner", "-nostdin", "-loglevel", "error",
            "-i", input,
            "-vn", "-map", "0:a:0",
            "-ac", "1", "-ar", "16000", "-acodec", "pcm_s16le", "-f", "s16le",
            outFile.absolutePath
        )
        val latch = CountDownLatch(1)
        val sessionRef = java.util.concurrent.atomic.AtomicReference<FFmpegSession?>(null)
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        var returnCode: ReturnCode? = null
        try {
            sessionRef.set(FFmpegKit.executeWithArgumentsAsync(args, { done ->
                returnCode = done.returnCode
                finished.set(true)
                latch.countDown()
            }))
            while (!latch.await(200, TimeUnit.MILLISECONDS)) {
                if (cancelled()) {
                    val active = sessionRef.get()
                    runCatching { active?.cancel() }
                    runCatching { FFmpegKit.cancel(active?.sessionId ?: 0) }
                    latch.await(10, TimeUnit.SECONDS)
                    throw CancellationException("Отменено")
                }
            }
            val s = sessionRef.get()
            if (cancelled() || ReturnCode.isCancel(returnCode)) throw CancellationException("Отменено")
            if (!ReturnCode.isSuccess(returnCode) || !outFile.isFile || outFile.length() < 2) {
                val raw = runCatching { s?.output.orEmpty() }.getOrElse { "" }
                if (BuildConfig.DEBUG) android.util.Log.w("StenografMedia", "ffmpeg: ${raw.replace(Regex("/[^\\s:]+"), "[path]").take(200)}")
                throw MediaException(humanError(raw))
            }
            return Extracted(outFile.length(), android.os.SystemClock.elapsedRealtime() - began)
        } finally {
            val session = sessionRef.get()
            if (session != null && !finished.get()) runCatching { session.cancel() }
            if (cancelled() || ReturnCode.isCancel(returnCode)) runCatching { outFile.delete() }
            runCatching { FFmpegKitConfig.clearSessions() }
        }
    }

    private fun humanError(raw: String): String {
        val r = raw.lowercase()
        return when {
            r.contains("matches no streams") || r.contains("does not contain any stream") || r.contains("stream map") ->
                "В файле не найден аудиопоток"
            r.contains("invalid data found") || r.contains("moov atom not found") || r.contains("could not find codec") ->
                "Не удалось прочитать файл: формат повреждён или не поддерживается"
            r.contains("permission denied") || r.contains("operation not permitted") -> "Нет доступа к файлу"
            r.contains("no space left") -> "Недостаточно свободного места для обработки"
            r.contains("no such file") -> "Файл не найден или недоступен"
            r.isBlank() -> "FFmpeg не смог извлечь аудио"
            else -> "FFmpeg не смог извлечь аудио"
        }
    }
}

class MediaException(message: String) : Exception(message)

object PublicFiles {
    private fun safeName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\r\\n\\t]"), " ").replace(Regex("\\s+"), " ").trim().trim('.').take(90).ifBlank { "Стенограф" }

    fun uniqueName(base: String, ext: String, existing: Set<String>): String {
        val stem = safeName(base)
        val candidate = "$stem.$ext"
        if (candidate !in existing) return candidate
        var i = 2
        while (true) {
            val next = "$stem ($i).$ext"
            if (next !in existing) return next
            i++
        }
    }

    /** Сохраняет файл в «Загрузки/Стенограф» (MediaStore на Android 10+, app-specific на старых). */
    fun saveToDownloads(ctx: Context, file: File, displayName: String, mime: String): String {
        val safe = safeName(displayName.substringBeforeLast('.', displayName)).let { stem ->
            val ext = displayName.substringAfterLast('.', "")
            if (ext.isBlank()) stem else "$stem.${safeName(ext)}"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = ctx.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safe)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Stenograf")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw MediaException("Не удалось создать файл в «Загрузках»")
            try {
                resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out, 1 shl 16) } }
                    ?: throw MediaException("Не удалось открыть файл в «Загрузках»")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                return "Загрузки/Stenograf/$safe"
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                if (e is MediaException) throw e
                throw MediaException("Не удалось сохранить файл: ${e.message ?: "ошибка ввода-вывода"}")
            }
        }
        val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "Stenograf").apply { mkdirs() }
        val dest = File(dir, safe)
        file.copyTo(dest, overwrite = true)
        return dest.absolutePath
    }
}
