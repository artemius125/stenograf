package pro.netcraze.stenograf

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import pro.netcraze.stenograf.engine.BatchTranscriber
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class ExportKind(val label: String, val ext: String, val mime: String) {
    TEXT_MD("Текст · Markdown", "md", "text/markdown"),
    ORIGINAL_MD("Оригинал · Markdown", "md", "text/markdown"),
    TEXT_TXT("Текст · TXT", "txt", "text/plain"),
    ORIGINAL_TXT("Оригинал · TXT", "txt", "text/plain"),
    SRT("Таймкоды · SRT", "srt", "application/x-subrip"),
}

data class ExportContent(val fileName: String, val mime: String, val text: String)

object Exporter {
    private val dateFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneId.systemDefault())

    /** Читаемый оригинал GigaAM: те же слова, разбитые на абзацы по паузам. */
    fun displayOriginal(t: Transcript): String = t.formattedText.ifBlank { t.originalText }

    /** Обработанный текст, если он есть; иначе оригинал с абзацами. */
    fun displayBody(t: Transcript): String = t.aiText?.takeIf { it.isNotBlank() } ?: displayOriginal(t)

    fun markdownToPlain(md: String): String {
        var s = md.replace("\r\n", "\n")
        s = s.replace(Regex("(?m)^\\s{0,3}#{1,6}\\s*"), "")
        s = s.replace(Regex("```[a-zA-Z0-9_-]*\\n?"), "")
        s = s.replace(Regex("`([^`]*)`"), "$1")
        s = s.replace(Regex("\\*\\*([^*\\n]+)\\*\\*"), "$1")
        s = s.replace(Regex("__([^_\\n]+)__"), "$1")
        s = s.replace(Regex("(?<![\\w*])\\*([^*\\n]+)\\*"), "$1")
        s = s.replace(Regex("(?<![\\w_])_([^_\\n]+)_"), "$1")
        s = s.replace(Regex("(?m)^\\s*[-*+]\\s+"), "• ")
        s = s.replace(Regex("\\n{3,}"), "\n\n")
        return s.trim()
    }

    fun build(t: Transcript, kind: ExportKind): ExportContent {
        val base = "${dateFmt.format(Instant.ofEpochMilli(t.createdAt))}_${sanitize(t.title)}"
        val display = displayBody(t).trim()
        val original = displayOriginal(t).trim()
        val body = when (kind) {
            ExportKind.TEXT_MD -> if (display.startsWith("# ")) "$display\n" else "# ${t.title}\n\n$display\n"
            ExportKind.ORIGINAL_MD -> original + "\n"
            ExportKind.TEXT_TXT -> (if (!t.aiText.isNullOrBlank()) markdownToPlain(display) else display) + "\n"
            ExportKind.ORIGINAL_TXT -> original + "\n"
            ExportKind.SRT -> BatchTranscriber.toSrt(t.segments)
        }
        val suffix = when (kind) {
            ExportKind.ORIGINAL_MD, ExportKind.ORIGINAL_TXT -> "_оригинал"
            ExportKind.SRT -> "_таймкоды"
            else -> ""
        }
        return ExportContent("$base$suffix.${kind.ext}", kind.mime, body)
    }

    private fun sanitize(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\r\\n\\t]"), " ").replace(Regex("\\s+"), " ").trim().trim('.').take(60).ifBlank { "расшифровка" }

    /** Кладёт файл в cache/share и возвращает FileProvider-URI для системного «Поделиться». */
    fun shareIntent(ctx: Context, content: ExportContent): Intent {
        val dir = Storage.shareDir(ctx).apply { mkdirs() }
        val safe = content.fileName.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val file = File(dir, safe)
        // Пишем новый файл, затем оставляем только три последних (включая текущий),
        // не удаляя только что созданный файл, который ещё может читать получатель.
        file.writeText(content.text, Charsets.UTF_8)
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(3)?.filter { it != file }?.forEach { it.delete() }
        val uri: Uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file)
        return Intent(Intent.ACTION_SEND).apply {
            type = content.mime
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, safe)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun writeToUri(ctx: Context, uri: Uri, content: ExportContent): Boolean = runCatching {
        ctx.contentResolver.openOutputStream(uri, "wt")?.use { it.write(content.text.toByteArray(Charsets.UTF_8)) } ?: return false
        true
    }.getOrDefault(false)

    fun locale() = Locale.forLanguageTag("ru")
}
