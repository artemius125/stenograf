package pro.netcraze.stenograf

import android.content.Context
import android.util.Log
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Технический лог приложения: только события, тайминги, размеры и коды ошибок.
 * Текст расшифровок, аудио, полные URL и имена файлов сюда не попадают.
 */
object AppLog {
    private const val MAX_BYTES = 512 * 1024L
    private const val KEEP_FILES = 3
    private val stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())

    private fun file(ctx: Context) = File(Storage.logsDir(ctx), "app.log")

    @Synchronized
    fun event(ctx: Context, level: String, event: String, details: String = "") {
        try {
            val dir = Storage.logsDir(ctx)
            if (!dir.isDirectory) dir.mkdirs()
            val file = file(ctx)
            if (file.isFile && file.length() >= MAX_BYTES) rotate(ctx)
            val clean = details.replace('\n', ' ').replace('\r', ' ').take(600)
            val line = "${stamp.format(Instant.now())} $level $event${if (clean.isBlank()) "" else " " + clean}\n"
            file.appendText(line, Charsets.UTF_8)
            if (level == "E") Log.e("Stenograf", "$event $clean") else Log.i("Stenograf", "$event $clean")
        } catch (e: Exception) {
            Log.w("Stenograf", "log write failed: ${e.javaClass.simpleName}")
        }
    }

    private fun rotate(ctx: Context) {
        val dir = Storage.logsDir(ctx)
        val oldest = File(dir, "app.${KEEP_FILES - 1}.log")
        if (oldest.exists()) oldest.delete()
        for (i in KEEP_FILES - 2 downTo 1) {
            val from = File(dir, "app.$i.log")
            if (from.exists()) from.renameTo(File(dir, "app.${i + 1}.log"))
        }
        file(ctx).renameTo(File(dir, "app.1.log"))
    }

    @Synchronized
    fun read(ctx: Context): String {
        val dir = Storage.logsDir(ctx)
        val names = listOf("app.${KEEP_FILES - 1}.log", "app.2.log", "app.1.log", "app.log")
        val sb = StringBuilder()
        for (name in names) {
            val file = File(dir, name)
            if (!file.isFile) continue
            runCatching { sb.append(file.readText(Charsets.UTF_8)) }
        }
        return sb.toString()
    }

    @Synchronized
    fun clear(ctx: Context) {
        val dir = Storage.logsDir(ctx)
        dir.listFiles()?.forEach { if (it.isFile && it.name.startsWith("app")) it.delete() }
    }

    fun size(ctx: Context): Long = Storage.dirSize(Storage.logsDir(ctx))
}
