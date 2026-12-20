package pro.netcraze.stenograf

import android.content.Context
import dev.ffmpegkit_maintained.ytdlp.YtDlp
import dev.ffmpegkit_maintained.ytdlp.YtDlpRequest
import org.json.JSONObject
import java.io.File

data class VideoChoice(val label: String, val formatId: String, val ext: String, val height: Int)
data class AudioChoice(val label: String, val formatId: String, val ext: String, val abr: Int = 0)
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
        baseRequest(url) // проверка схемы
        val began = android.os.SystemClock.elapsedRealtime()
        // Библиотечный execute() умеет только скачивать, поэтому метаданные берём напрямую
        // через встроенный Python/yt-dlp с download=false: без загрузки файла и без записи на диск.
        val jsonText = try {
            val py = com.chaquo.python.Python.getInstance()
            val ytDlp = py.getModule("yt_dlp")
            val opts = mapOf(
                "quiet" to true, "no_warnings" to true, "noplaylist" to true,
                "skip_download" to true, "socket_timeout" to 20, "extract_flat" to false,
            )
            // Chaquopy оборачивает Java Map, а yt-dlp вызывает opts.get(key, default),
            // поэтому нужен настоящий Python dict.
            val pyDict = py.getModule("builtins").callAttr("dict")
            try {
                for ((k, v) in opts) pyDict.callAttr("__setitem__", k, v)
                val ydl = ytDlp.callAttr("YoutubeDL", pyDict)
                try {
                    val info = ydl.callAttr("extract_info", url.trim(), false)
                    try {
                        val sanitized = ydl.callAttr("sanitize_info", info)
                        try {
                            py.getModule("json").callAttr("dumps", sanitized).toJava(String::class.java)
                        } finally { runCatching { sanitized.close() } }
                    } finally { runCatching { info.close() } }
                } finally { runCatching { ydl.close() } }
            } finally { runCatching { pyDict.close() } }
        } catch (e: java.util.concurrent.CancellationException) {
            throw e
        } catch (e: Throwable) {
            val raw = e.message ?: ""
            val human = if (raw.contains("ERROR:", true) || raw.contains("Unsupported URL", true) || raw.contains("Video unavailable", true)) humanError(raw) else humanError(raw.ifBlank { "probe failed" })
            val safe = raw.replace(Regex("https?://\\S+"), "[url]").replace('\n', ' ').take(220)
            AppLog.event(ctx, "E", "link_probe_failed", "type=${e.javaClass.simpleName} error=${human.take(80)} detail=$safe elapsedMs=${android.os.SystemClock.elapsedRealtime() - began}")
            throw MediaException(human)
        }
        if (cancelled()) throw java.util.concurrent.CancellationException("Отменено")
        val start = jsonText.indexOf('{')
        if (start < 0) throw MediaException("Сайт не вернул информацию о видео")
        val json = runCatching { JSONObject(jsonText.substring(start)) }.getOrElse { throw MediaException("Не удалось разобрать ответ сайта") }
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
            val audioCandidates = ArrayList<Pair<AudioChoice, Int>>()
            for (i in 0 until formats.length()) {
                val f = formats.optJSONObject(i) ?: continue
                val id = f.optString("format_id")
                if (id.isBlank()) continue
                val ext = f.optString("ext", "mp4")
                val proto = f.optString("protocol", "https")
                if (proto.contains("m3u8") || proto.contains("dash") || proto.contains("rtmp")) continue
                val v = f.optString("vcodec", "none")
                val a = f.optString("acodec", "none")
                val h = f.optInt("height", 0)
                val size = f.optLong("filesize", 0).let { if (it > 0) it else f.optLong("filesize_approx", 0) }
                val isAudioOnly = (a != "none" && a.isNotBlank()) && (v == "none" || v.isBlank())
                val isCombined = (a != "none" && a.isNotBlank()) && (v != "none" && v.isNotBlank()) ||
                    (v == "none" && a == "none" && h in 144..2160 && id.startsWith("url"))
                if (isCombined && h in 144..2160) {
                    val label = "${h}p · $ext" + if (size > 0) " · ${Storage.formatBytes(size)}" else ""
                    val choice = VideoChoice(label, id, ext, h)
                    val prev = bestVideoByHeight[h]
                    val rank = if (ext == "mp4") 1 else 0
                    if (prev == null || rank > (if (prev.first.ext == "mp4") 1 else 0)) bestVideoByHeight[h] = choice to size
                } else if (isAudioOnly) {
                    val abr = f.optInt("abr", 0)
                    val label = (if (abr > 0) "$abr кбит/с · " else "") + ext + if (size > 0) " · ${Storage.formatBytes(size)}" else ""
                    audioCandidates += AudioChoice(label, id, ext, abr) to abr
                }
            }
            video += bestVideoByHeight.entries.sortedByDescending { it.key }.take(6).map { it.value.first }
            // Лучшее аудио первым: по битрейту, при равенстве предпочитаем m4a.
            audio += audioCandidates
                .sortedWith(compareByDescending<Pair<AudioChoice, Int>> { it.second }.thenByDescending { if (it.first.ext == "m4a") 1 else 0 })
                .map { it.first }
                .distinctBy { "${it.ext}:${it.abr / 32}" }
                .take(4)
        }
        if (audio.isEmpty()) audio += AudioChoice("Лучшее аудио", "bestaudio/best", "m4a")
        AppLog.event(ctx, "I", "link_probe", "extractor=${extractor.take(24)} durationMs=$durationMs video=${video.size} audio=${audio.size}")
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
        if (!response.isSuccess) {
            val human = humanError(response.errorOutput + "\n" + response.output)
            AppLog.event(ctx, "E", "link_download_failed", "error=${human.take(80)} elapsedMs=${android.os.SystemClock.elapsedRealtime() - began}")
            throw MediaException(human)
        }
        val file = outDir.listFiles()?.firstOrNull { it.isFile && it.length() > 0 }
            ?: throw MediaException("Сайт не отдал файл для скачивания")
        AppLog.event(ctx, "I", "link_downloaded", "bytes=${file.length()} ext=${file.extension} elapsedMs=${android.os.SystemClock.elapsedRealtime() - began}")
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
            r.contains("timed out") || r.contains("timeout") || r.contains("network") || r.contains("unable to download webpage") || r.contains("getaddrinfo") || r.contains("connection") || r.contains("failed to resolve") || r.contains("resolve") || r.contains("name or service") ->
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
