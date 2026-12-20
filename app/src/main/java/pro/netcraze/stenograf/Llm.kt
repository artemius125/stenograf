package pro.netcraze.stenograf

import android.content.Context
import android.net.Uri
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

object LlmModel {
    const val FILE_NAME = "gemma-4-E2B-it.litertlm"
    const val EXPECTED_BYTES = 2_481_831_936L
    const val DOWNLOAD_URL = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm"
    const val MODEL_ID = "Gemma 4 E2B IT (LiteRT-LM, QAT mobile)"

    fun file(ctx: Context) = File(Storage.llmDir(ctx), FILE_NAME)
    fun isInstalled(ctx: Context): Boolean = file(ctx).let { it.isFile && it.length() == EXPECTED_BYTES }

    fun importFromUri(ctx: Context, uri: Uri, onProgress: (Int) -> Unit, cancelled: () -> Boolean) {
        val dir = Storage.llmDir(ctx).apply { mkdirs() }
        val tmp = File(dir, ".import.part")
        try {
            val input = ctx.contentResolver.openInputStream(uri) ?: throw MediaException("Не удалось открыть выбранный файл")
            input.use { src ->
                tmp.outputStream().buffered(1 shl 20).use { dst ->
                    val buf = ByteArray(1 shl 20)
                    var total = 0L
                    while (true) {
                        if (cancelled()) throw CancellationException("Отменено")
                        val n = src.read(buf)
                        if (n < 0) break
                        dst.write(buf, 0, n); total += n
                        val p = ((total * 100) / EXPECTED_BYTES).toInt().coerceIn(0, 99)
                        onProgress(p)
                    }
                }
            }
            if (tmp.length() != EXPECTED_BYTES) throw MediaException("Файл модели неполный или не та версия (ожидается 2.48 ГБ)")
            val dest = file(ctx)
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) { tmp.copyTo(dest, overwrite = true); tmp.delete() }
            onProgress(100)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    fun download(ctx: Context, onProgress: (Long, Long) -> Unit, cancelled: () -> Boolean) {
        val dir = Storage.llmDir(ctx).apply { mkdirs() }
        val tmp = File(dir, ".download.part")
        var existing = if (tmp.isFile) tmp.length() else 0L
        if (existing > EXPECTED_BYTES) { tmp.delete(); existing = 0L }
        var url = java.net.URL(DOWNLOAD_URL)
        var conn: java.net.HttpURLConnection? = null
        var redirects = 0
        while (true) {
            val c = (url.openConnection() as java.net.HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000; readTimeout = 30_000
                setRequestProperty("User-Agent", "Stenograf/0.1")
                if (existing > 0) setRequestProperty("Range", "bytes=$existing-")
            }
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location") ?: error("Редирект без адреса")
                c.disconnect()
                if (++redirects > 8) error("Слишком много перенаправлений")
                url = java.net.URL(java.net.URI(url.toString()).resolve(loc).toString())
                continue
            }
            if (code == 416) { existing = 0L; c.disconnect(); tmp.delete(); continue }
            if (code == 200) { existing = 0L }
            else if (code != 206) { c.disconnect(); throw MediaException("Сервер модели ответил ошибкой $code") }
            conn = c
            break
        }
        val c = conn ?: error("Нет соединения")
        try {
            c.inputStream.use { src ->
                java.io.FileOutputStream(tmp, existing > 0).use { dst ->
                    val buf = ByteArray(1 shl 20)
                    var total = existing
                    onProgress(total, EXPECTED_BYTES)
                    while (true) {
                        if (cancelled()) throw CancellationException("Отменено")
                        val n = src.read(buf)
                        if (n < 0) break
                        dst.write(buf, 0, n); total += n
                        onProgress(total, EXPECTED_BYTES)
                    }
                }
            }
        } finally { c.disconnect() }
        if (tmp.length() != EXPECTED_BYTES) throw MediaException("Модель скачалась не полностью")
        val dest = file(ctx)
        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) { tmp.copyTo(dest, overwrite = true); tmp.delete() }
    }

    fun delete(ctx: Context) {
        val dir = Storage.llmDir(ctx)
        dir.listFiles()?.forEach { it.delete() }
        dir.delete()
        Storage.deleteRecursively(File(ctx.cacheDir, "llm"))
    }
}

data class LlmInstallState(
    val kind: String? = null,       // download | import
    val label: String = "",
    val done: Long = 0,
    val total: Long = 0,
    val running: Boolean = false,
    val error: String? = null,
    val finishedSerial: Long = 0,
)

/**
 * Загрузка/импорт Gemma живут в application-scope координаторе, а не в композиции экрана:
 * уход из настроек не отменяет и не дублирует загрузку, прогресс виден при возврате.
 */
object LlmInstaller {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cancelFlag = AtomicBoolean(false)
    private val _state = MutableStateFlow(LlmInstallState())
    val state: StateFlow<LlmInstallState> = _state
    private val lock = Any()
    private var serial = 0L

    fun startDownload(ctx: Context) {
        val app = ctx.applicationContext
        synchronized(lock) {
            if (_state.value.running) return
            cancelFlag.set(false)
            _state.value = LlmInstallState("download", "Скачивание Gemma 4 E2B", 0, LlmModel.EXPECTED_BYTES, true)
            scope.launch {
                val err = runCatching {
                    LlmModel.download(app, { done, total ->
                        val cur = _state.value
                        if (cur.kind == "download" && cur.running) _state.value = cur.copy(done = done, total = total)
                    }, { cancelFlag.get() })
                }.exceptionOrNull()?.let { if (it is CancellationException) "Скачивание отменено" else (it.message ?: "Не удалось скачать модель") }
                val ok = err == null && LlmModel.isInstalled(app)
                synchronized(lock) {
                    _state.value = _state.value.copy(
                        running = false, label = if (ok) "Gemma 4 E2B установлена" else "Скачивание",
                        error = if (ok) null else err ?: "Модель не установлена", finishedSerial = ++serial,
                    )
                }
                if (ok) { AppLog.event(app, "I", "llm_downloaded"); Processor.bump() }
            }
        }
    }

    fun startImport(ctx: Context, uri: Uri) {
        val app = ctx.applicationContext
        synchronized(lock) {
            if (_state.value.running) return
            cancelFlag.set(false)
            _state.value = LlmInstallState("import", "Импорт Gemma 4 E2B", 0, LlmModel.EXPECTED_BYTES, true)
            scope.launch {
                val err = runCatching {
                    LlmModel.importFromUri(app, uri, { p ->
                        val cur = _state.value
                        if (cur.kind == "import" && cur.running) _state.value = cur.copy(done = p.toLong() * LlmModel.EXPECTED_BYTES / 100, total = LlmModel.EXPECTED_BYTES)
                    }, { cancelFlag.get() })
                }.exceptionOrNull()?.let { if (it is CancellationException) "Импорт отменён" else (it.message ?: "Не удалось импортировать модель") }
                val ok = err == null && LlmModel.isInstalled(app)
                synchronized(lock) {
                    _state.value = _state.value.copy(
                        running = false, label = if (ok) "Gemma 4 E2B установлена" else "Импорт",
                        error = if (ok) null else err ?: "Модель не установлена", finishedSerial = ++serial,
                    )
                }
                if (ok) { AppLog.event(app, "I", "llm_imported"); Processor.bump() }
            }
        }
    }

    fun cancel() { cancelFlag.set(true) }

    fun clearNotice() {
        synchronized(lock) { if (!_state.value.running) _state.value = LlmInstallState() }
    }
}

data class LlmProgress(
    val stage: String,
    val chunkIndex: Int,
    val chunks: Int,
    val generatedChars: Int,
    val elapsedMs: Long,
    val tokensPerSec: Double,
    val approxOutputTokens: Int,
    val detail: String = "",
)

data class LlmResult(
    val text: String,
    val metrics: JSONObject,
)

class LlmGuardException(message: String) : Exception(message)

/** Локальное оформление текста Gemma 4 E2B через LiteRT-LM. Оригинал не изменяется. */
object LlmFormatter {
    const val SYSTEM_PROMPT = """Ты — редактор расшифровок речи. Оформи текст для чтения в Markdown.
Разрешено: делить на абзацы, добавлять короткие заголовки (##), списки, выделять смысловые акценты, аккуратно убирать слова-паразиты и повторы (э-э, ну вот, как бы, короче, повторы одинаковых слов).
Запрещено: пересказывать, сокращать смысл, менять или добавлять факты, имена, числа, даты, термины, выбрасывать содержательные фрагменты.
Верни только готовый оформленный текст без пояснений и без обёртки ```."""

    private val fillerWords = setOf(
        "ээ", "эм", "мм", "ну", "вот", "как", "бы", "короче", "просто", "вообще", "значит",
        "типа", "вроде", "это", "самое", "так", "сказать", "понимаешь", "слушай"
    )

    fun chunkText(text: String, maxChars: Int = 3200): List<String> {
        val clean = text.trim()
        if (clean.isEmpty()) return emptyList()
        if (clean.length <= maxChars) return listOf(clean)
        val units = ArrayList<String>()
        for (para in clean.split(Regex("\\n\\s*\\n"))) {
            if (para.length <= maxChars) { units += para; continue }
            val sentences = Regex("(?<=[.!?…])\\s+").split(para).filter { it.isNotBlank() }
            var current = StringBuilder()
            for (s in sentences) {
                if (s.length > maxChars) {
                    if (current.isNotEmpty()) { units += current.toString(); current = StringBuilder() }
                    var rest = s
                    while (rest.length > maxChars) {
                        var cut = rest.lastIndexOf(' ', maxChars)
                        if (cut < maxChars / 2) cut = maxChars
                        units += rest.substring(0, cut).trim(); rest = rest.substring(cut).trim()
                    }
                    if (rest.isNotEmpty()) current.append(rest)
                    continue
                }
                if (current.length + s.length + 1 > maxChars && current.isNotEmpty()) {
                    units += current.toString(); current = StringBuilder()
                }
                if (current.isNotEmpty()) current.append(' ')
                current.append(s)
            }
            if (current.isNotEmpty()) units += current.toString()
        }
        val chunks = ArrayList<String>()
        var current = StringBuilder()
        for (u in units) {
            if (current.length + u.length + 2 > maxChars && current.isNotEmpty()) {
                chunks += current.toString(); current = StringBuilder()
            }
            if (current.isNotEmpty()) current.append("\n\n")
            current.append(u)
        }
        if (current.isNotEmpty()) chunks += current.toString()
        return chunks
    }

    fun words(text: String): List<String> =
        Regex("[a-zа-яё0-9]+").findAll(text.lowercase().replace('ё', 'е')).map { it.value }.toList()

    data class GuardResult(val ok: Boolean, val recall: Double, val lengthRatio: Double, val reason: String = "")

    /** Проверяет, что модель оформила, а не переписала текст: сохраняются содержательные слова. */
    fun guard(original: String, output: String): GuardResult {
        val src = words(original)
        val dst = words(output)
        if (dst.isEmpty()) return GuardResult(false, 0.0, 0.0, "Модель вернула пустой текст")
        val contentWords = src.filter { it.length >= 4 && it !in fillerWords }
        if (contentWords.isEmpty()) {
            val ratio = dst.size.toDouble() / src.size.coerceAtLeast(1)
            return GuardResult(ratio in 0.6..1.8, 1.0, ratio, if (ratio !in 0.6..1.8) "Сильно изменилась длина текста" else "")
        }
        val dstSet = dst.toSet()
        val kept = contentWords.count { it in dstSet }
        val recall = kept.toDouble() / contentWords.size
        val lengthRatio = dst.size.toDouble() / src.size.coerceAtLeast(1)
        return when {
            recall < 0.78 -> GuardResult(false, recall, lengthRatio, "Модель потеряла часть содержательных слов (сохранено ${(recall * 100).toInt()}%)")
            lengthRatio < 0.55 -> GuardResult(false, recall, lengthRatio, "Результат слишком короткий: модель сократила текст")
            lengthRatio > 2.0 -> GuardResult(false, recall, lengthRatio, "Результат слишком длинный: модель добавила лишнее")
            else -> GuardResult(true, recall, lengthRatio)
        }
    }

    fun cleanOutput(raw: String): String {
        var s = raw.trim()
        if (s.startsWith("```")) {
            s = s.removePrefix("```markdown").removePrefix("```md").removePrefix("```")
            val end = s.lastIndexOf("```")
            if (end >= 0) s = s.substring(0, end)
            s = s.trim()
        }
        return s.replace(Regex("\\n{3,}"), "\n\n").trim()
    }

    fun format(
        ctx: Context,
        originalText: String,
        title: String,
        onProgress: (LlmProgress) -> Unit,
        cancelled: () -> Boolean,
    ): LlmResult {
        val model = LlmModel.file(ctx)
        if (!LlmModel.isInstalled(ctx)) throw MediaException("Модель Gemma 4 E2B не установлена")
        val chunks = chunkText(originalText)
        if (chunks.isEmpty()) throw MediaException("Пустой текст для оформления")
        val began = android.os.SystemClock.elapsedRealtime()
        val engineBegan = android.os.SystemClock.elapsedRealtime()
        onProgress(LlmProgress("Загрузка Gemma 4 E2B", 0, chunks.size, 0, 0, 0.0, 0))
        val llmThreads = AppPrefs.llmThreads(ctx)
        val config = EngineConfig(
            modelPath = model.absolutePath,
            backend = Backend.CPU(llmThreads, llmThreads),
            cacheDir = File(ctx.cacheDir, "llm").apply { mkdirs() }.absolutePath,
        )
        var engine: Engine? = null
        var outputs = ArrayList<String>()
        var totalChars = 0
        var totalTokensApprox = 0
        var minTokPerSec = Double.MAX_VALUE
        var maxTokPerSec = 0.0
        val perChunk = org.json.JSONArray()
        try {
            if (cancelled()) throw CancellationException("Отменено")
            val created = Engine(config)
            engine = created
            created.initialize()
            if (cancelled()) throw CancellationException("Отменено")
            val loadMs = android.os.SystemClock.elapsedRealtime() - engineBegan
            AppLog.event(ctx, "I", "llm_loaded", "loadMs=$loadMs chunks=${chunks.size}")
            for ((index, chunk) in chunks.withIndex()) {
                if (cancelled()) throw CancellationException("Отменено")
                val chunkBegan = android.os.SystemClock.elapsedRealtime()
                var firstTokenMs = -1L
                val out = StringBuilder()
                val progressEvery = 12
                var lastEmit = 0L
                val conversation = created.createConversation(
                    ConversationConfig(
                        systemInstruction = Contents.of(SYSTEM_PROMPT),
                        samplerConfig = SamplerConfig(topK = 10, topP = 0.95, temperature = 0.15, seed = 42),
                        maxOutputToken = 2048,
                        thinkingConfig = ThinkingConfig(enableThinking = false),
                    )
                )
                try {
                    val prompt = "Заголовок: $title\n\nОформи этот фрагмент расшифровки:\n\n$chunk"
                    onProgress(LlmProgress("Обработка фрагмента ${index + 1}/${chunks.size}", index + 1, chunks.size, totalChars, android.os.SystemClock.elapsedRealtime() - began, 0.0, totalTokensApprox, "Ожидание первого токена"))
                    try {
                        runBlocking {
                            conversation.sendMessageAsync(prompt).collect { msg: Message ->
                                if (cancelled()) throw CancellationException("Отменено")
                                val piece = msg.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
                                if (piece.isNotEmpty()) {
                                    if (firstTokenMs < 0) firstTokenMs = android.os.SystemClock.elapsedRealtime() - chunkBegan
                                    out.append(piece)
                                    totalChars += piece.length
                                    val now = android.os.SystemClock.elapsedRealtime()
                                    if (out.length % progressEvery == 0 || now - lastEmit >= 350) {
                                        lastEmit = now
                                        val elapsed = (now - began).coerceAtLeast(1)
                                        val tokensApprox = (out.length / 3.5).toInt()
                                        val tps = if (firstTokenMs >= 0) tokensApprox * 1000.0 / (now - chunkBegan - firstTokenMs).coerceAtLeast(1) else 0.0
                                        onProgress(LlmProgress("Генерация ${index + 1}/${chunks.size}", index + 1, chunks.size, totalChars, elapsed, tps, totalTokensApprox + tokensApprox, "Фрагмент: ${out.length} символов, первый токен ${if (firstTokenMs >= 0) firstTokenMs else 0} мс"))
                                    }
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        runCatching { conversation.cancelProcess() }
                        throw e
                    }
                } finally {
                    runCatching { conversation.close() }
                }
                if (cancelled()) throw CancellationException("Отменено")
                val chunkMs = android.os.SystemClock.elapsedRealtime() - chunkBegan
                val cleaned = cleanOutput(out.toString())
                if (cleaned.isBlank()) throw MediaException("Gemma вернула пустой ответ")
                val chunkOutTokens = (cleaned.length / 3.5).toInt()
                val decodeMs = (chunkMs - firstTokenMs.coerceAtLeast(0)).coerceAtLeast(1)
                val tps = chunkOutTokens * 1000.0 / decodeMs
                if (firstTokenMs >= 0) { minTokPerSec = minOf(minTokPerSec, tps); maxTokPerSec = maxOf(maxTokPerSec, tps) }
                totalTokensApprox += chunkOutTokens
                outputs.add(cleaned)
                perChunk.put(JSONObject().apply {
                    put("index", index + 1); put("charsIn", chunk.length); put("charsOut", cleaned.length)
                    put("outputTokensApprox", chunkOutTokens); put("firstTokenMs", firstTokenMs)
                    put("elapsedMs", chunkMs); put("tokensPerSec", tps)
                })
                onProgress(LlmProgress("Готово ${index + 1}/${chunks.size}", index + 1, chunks.size, totalChars, android.os.SystemClock.elapsedRealtime() - began, tps, totalTokensApprox, "Фрагмент ${chunkMs} мс, ${"%.1f".format(tps)} ток/с (оценка)"))
            }
        } finally {
            runCatching { engine?.close() }
        }
        val elapsed = android.os.SystemClock.elapsedRealtime() - began
        val combined = outputs.joinToString("\n\n").trim()
        val check = guard(originalText, combined)
        if (!check.ok) {
            AppLog.event(ctx, "W", "llm_guard_rejected", "reason=${check.reason} recall=${"%.2f".format(check.recall)} lengthRatio=${"%.2f".format(check.lengthRatio)}")
            throw LlmGuardException("${check.reason}. Результат не сохранён, оригинал не изменён.")
        }
        val metrics = JSONObject().apply {
            put("model", LlmModel.MODEL_ID)
            put("backend", "CPU · $llmThreads потоков")
            put("chunks", chunks.size)
            put("charsIn", originalText.length)
            put("charsOut", combined.length)
            put("outputTokensApprox", totalTokensApprox)
            put("elapsedMs", elapsed)
            put("avgTokensPerSec", if (elapsed > 0) totalTokensApprox * 1000.0 / elapsed else 0.0)
            put("decodeTokensPerSecTypical", (minTokPerSec.takeIf { it != Double.MAX_VALUE } ?: 0.0))
            put("guardRecall", check.recall)
            put("guardLengthRatio", check.lengthRatio)
            put("perChunk", perChunk)
        }
        AppLog.event(ctx, "I", "llm_formatted", "chunks=${chunks.size} charsIn=${originalText.length} charsOut=${combined.length} elapsedMs=$elapsed avgTokPerSec=${"%.1f".format(metrics.optDouble("avgTokensPerSec", 0.0))} recall=${"%.2f".format(check.recall)}")
        return LlmResult(combined, metrics)
    }
}
