package pro.netcraze.stenograf

import android.content.Context
import dev.ffmpegkit_maintained.ytdlp.YtDlp
import dev.ffmpegkit_maintained.ytdlp.YtDlpRequest
import org.json.JSONObject
import java.io.File

data class VideoChoice(val label: String, val formatId: String, val ext: String, val height: Int)
data class AudioChoice(val label: String, val formatId: String, val ext: String)
data class LinkInfo(
    val url: String,
    val title: String,
    val uploader: String,
    val durationMs: Long,
    val extractor: String,
    val video: List<VideoChoice>,
    val audio: List<AudioChoice>,
)

object YtDlpManager {
    @Volatile private var initialized = false

    @Synchronized
    private fun ensureInit(ctx: Context) {
        if (!initialized) {
            YtDlp.init(ctx.applicationContext)
            initialized = true
        }
    }

    private fun baseRequest(url: String): YtDlpRequest =
        YtDlpRequest(url.trim().also {
            require(it.startsWith("http://") || it.startsWith("https://")) { "Нужна ссылка http:// или https://" }
        })

    fun probe(ctx: Context, url: String, cancelled: () -> Boolean = { false }): LinkInfo {
        ensureInit(ctx)
        if (cancelled()) throw java.util.concurrent.CancellationException("Отменено")
        val request = baseRequest(url)
            .addOption("--dump-single-json")
            .addOption("--no-playlist")
            .addOption("--skip-download")
            .addOption("--no-warnings")
            .addOption("--socket-timeout", "20")
        val response = runCatching { YtDlp.execute(request, null) }
            .getOrElse { e -> throw MediaException(humanError(e.message ?: "")) }
        if (cancelled()) throw java.util.concurrent.CancellationException("Отменено")
        if (!response.isSuccess) throw MediaException(humanError(response.errorOutput + "\n" + response.output))
        val text = response.output.trim()
        val start = text.indexOf('{')
        if (start < 0) throw MediaException("Сайт не вернул информацию о видео")
        val json = runCatching { JSONObject(text.substring(start)) }.getOrElse { throw MediaException("Не удалось разобрать ответ сайта") }
        if (json.optString("_type") == "playlist" || (json.has("entries") && !json.has("formats"))) {
            throw MediaException("Ссылка ведёт на плейлист. Нужна ссылка на одно видео.")
        }
        val title = json.optString("title").ifBlank { "Видео" }.take(160)
        val uploader = json.optString("uploader").ifBlank { json.optString("channel").ifBlank { json.optString("extractor_key") } }.take(120)
        val durationMs = (json.optDouble("duration", 0.0) * 1000).toLong().coerceAtLeast(0)
        val extractor = json.optString("extractor_key").ifBlank { json.optString("extractor") }
        val formats = json.optJSONArray("formats")
        val video = ArrayList<VideoChoice>()
        val audio = ArrayList<AudioChoice>()
        if (formats != null) {
            val bestVideoByHeight = HashMap<Int, Pair<VideoChoice, Long>>()
            val bestAudioByKey = LinkedHashMap<String, Pair<AudioChoice, Long>>()
            for (i in 0 until formats.length()) {
                val f = formats.optJSONObject(i) ?: continue
                val id = f.optString("format_id")
                if (id.isBlank()) continue
                val ext = f.optString("ext", "mp4")
                val proto = f.optString("protocol", "https")
                if (proto.contains("m3u8") || proto.contains("dash") || proto.contains("rtmp")) continue
                val v = f.optString("vcodec", "none")
                val a = f.optString("acodec", "none")
                val size = f.optLong("filesize", 0).let { if (it > 0) it else f.optLong("filesize_approx", 0) }
                val isVideo = v != "none" && v.isNotBlank()
                val isAudio = a != "none" && a.isNotBlank()
                if (isVideo && isAudio) {
                    val h = f.optInt("height", 0)
                    if (h in 144..2160) {
                        val label = "${h}p · $ext" + if (size > 0) " · ${Storage.formatBytes(size)}" else ""
                        val choice = VideoChoice(label, id, ext, h)
                        val prev = bestVideoByHeight[h]
                        val rank = if (ext == "mp4") 1 else 0
                        if (prev == null || rank > (if (prev.first.ext == "mp4") 1 else 0)) bestVideoByHeight[h] = choice to size
                    }
                } else if (isAudio && !isVideo) {
                    val abr = f.optInt("abr", 0)
                    val key = "${ext}:${if (abr > 0) abr / 32 else 0}"
                    val label = (if (abr > 0) "${abr} кбит/с · " else "") + ext + if (size > 0) " · ${Storage.formatBytes(size)}" else ""
                    val choice = AudioChoice(label, id, ext)
                    val prev = bestAudioByKey[key]
                    if (prev == null || size > prev.second) bestAudioByKey[key] = choice to size
                }
            }
            video += bestVideoByHeight.entries.sortedByDescending { it.key }.take(6).map { it.value.first }
            audio += bestAudioByKey.values.sortedByDescending { it.second }.take(4).map { it.first }
        }
        if (audio.isEmpty()) audio += AudioChoice("Лучшее аудио", "bestaudio/best", "m4a")
        return LinkInfo(url.trim(), title, uploader, durationMs, extractor, video, audio)
    }

    data class DownloadOutcome(val file: File, val formatId: String, val ext: String, val elapsedMs: Long)

    fun download(
        ctx: Context, url: String, formatId: String, outDir: File,
        onProgress: (percent: Int, etaSeconds: Long, line: String) -> Unit,
        cancelled: () -> Boolean = { false },
    ): DownloadOutcome {
        ensureInit(ctx)
        if (outDir.exists()) outDir.listFiles()?.forEach { it.deleteRecursively() }
        if (!outDir.isDirectory && !outDir.mkdirs()) throw MediaException("Не удалось создать временную папку")
        val began = android.os.SystemClock.elapsedRealtime()
        val request = baseRequest(url)
            .setOutputTemplate(File(outDir, "source.%(ext)s").absolutePath)
            .addOption("-f", formatId)
            .addOption("--no-playlist")
            .addOption("--no-warnings")
            .addOption("--newline")
            .addOption("--no-part")
            .addOption("--no-mtime")
            .addOption("--socket-timeout", "25")
            .addOption("--retries", "3")
        if (cancelled()) throw java.util.concurrent.CancellationException("Отменено")
        val response = runCatching {
            YtDlp.execute(request) { percent, eta, line ->
                onProgress(percent.toInt().coerceIn(0, 100), eta.coerceAtLeast(0), line ?: "")
            }
        }.getOrElse { e -> throw MediaException(humanError(e.message ?: "")) }
        if (cancelled()) throw java.util.concurrent.CancellationException("Отменено")
        if (!response.isSuccess) throw MediaException(humanError(response.errorOutput + "\n" + response.output))
        val file = outDir.listFiles()?.firstOrNull { it.isFile && it.length() > 0 }
            ?: throw MediaException("Сайт не отдал файл для скачивания")
        return DownloadOutcome(file, formatId, file.extension, android.os.SystemClock.elapsedRealtime() - began)
    }

    /** Понятное сообщение пользователю без технического шума и без ссылок. */
    fun humanError(raw: String): String {
        val r = raw.lowercase()
        return when {
            r.contains("unsupported url") -> "Этот сайт пока не поддерживается"
            r.contains("private video") -> "Видео приватное — нужен доступ или cookies"
            r.contains("sign in") || r.contains("login") || r.contains("cookies") || r.contains("age") && r.contains("confirm") ->
                "Видео требует входа или подтверждения возраста (cookies)"
            r.contains("video unavailable") || r.contains("not available") || r.contains("removed") || r.contains("deleted") ->
                "Видео недоступно или удалено"
            r.contains("live event") || r.contains("premieres") && r.contains("live") -> "Прямые трансляции пока не поддерживаются"
            r.contains("playlist") -> "Нужна ссылка на одно видео, без плейлиста"
            r.contains("drm") || r.contains("protected") -> "Видео защищено DRM и не может быть скачано"
            r.contains("timed out") || r.contains("timeout") || r.contains("network") || r.contains("unable to download webpage") || r.contains("getaddrinfo") || r.contains("connection") ->
                "Нет связи с сайтом. Проверьте интернет и повторите"
            r.contains("http error 403") || r.contains("forbidden") -> "Сайт отклонил запрос (403). Возможно, нужны cookies"
            r.contains("http error 429") || r.contains("too many requests") -> "Сайт временно ограничил запросы. Повторите позже"
            r.contains("no video formats") || r.contains("requested format") -> "Не найден подходящий формат для скачивания"
            r.contains("impersonate") -> "Сайт требует браузерную подпись запроса и пока не отдаёт файл"
            r.contains("python") && r.contains("init") -> "Не удалось запустить yt-dlp на устройстве"
            else -> "Не удалось получить видео по ссылке"
        }
    }
}
