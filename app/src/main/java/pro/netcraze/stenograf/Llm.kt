@file:OptIn(com.google.ai.edge.litertlm.ExperimentalApi::class)
package pro.netcraze.stenograf

import android.content.Context
import android.net.Uri
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

data class LlmModelDef(
    val key: String,
    val title: String,
    val fileName: String,
    val expectedBytes: Long,
    val downloadUrl: String,
    val modelId: String,
    val sizeLabel: String,
    val chunkMaxChars: Int,
    val maxOutputTokens: Int,
)

object LlmModel {
    val GEMMA = LlmModelDef(
        key = "gemma4e2b",
        title = "Gemma 4 E2B",
        fileName = "gemma-4-E2B-it.litertlm",
        expectedBytes = 2_481_831_936L,
        downloadUrl = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm",
        modelId = "Gemma 4 E2B IT (LiteRT-LM, QAT mobile)",
        sizeLabel = "2.48 ГБ",
        chunkMaxChars = 3600,
        maxOutputTokens = 3072,
    )
    val ALL = listOf(GEMMA)

    const val FILE_NAME = "gemma-4-E2B-it.litertlm"
    const val EXPECTED_BYTES = 2_481_831_936L
    const val MODEL_ID = "Gemma 4 E2B IT (LiteRT-LM, QAT mobile)"

    fun active(ctx: Context): LlmModelDef = GEMMA

    fun file(ctx: Context): File = file(ctx, active(ctx))
    fun file(ctx: Context, def: LlmModelDef): File = File(Storage.llmDir(ctx), def.fileName)
    fun isInstalled(ctx: Context): Boolean = isInstalled(ctx, active(ctx))
    fun isInstalled(ctx: Context, def: LlmModelDef): Boolean = file(ctx, def).let { it.isFile && it.length() == def.expectedBytes }
    fun partialFile(ctx: Context, def: LlmModelDef): File = File(Storage.llmDir(ctx), ".${def.fileName}.download.part")
    fun importPartialFile(ctx: Context, def: LlmModelDef): File = File(Storage.llmDir(ctx), ".${def.fileName}.import.part")
    fun partialBytes(ctx: Context, def: LlmModelDef): Long = partialFile(ctx, def).takeIf { it.isFile }?.length() ?: 0L
    fun cacheDir(ctx: Context) = File(ctx.cacheDir, "llm")
    fun clearCache(ctx: Context) { Storage.deleteRecursively(cacheDir(ctx)) }

    /** Удаляет тяжёлый кэш весов (~750 МБ), оставляя небольшие кэши скомпилированных GPU-программ. */
    fun clearWeightCaches(ctx: Context) {
        val dir = cacheDir(ctx)
        dir.listFiles()?.forEach { f ->
            if (f.isFile && (f.name.contains("weight_cache") || f.name.contains("xnnpack_cache"))) f.delete()
        }
        if (dir.isDirectory && dir.listFiles().isNullOrEmpty()) dir.delete()
    }

    fun importFromUri(ctx: Context, uri: Uri, def: LlmModelDef = active(ctx), onProgress: (Int) -> Unit, cancelled: () -> Boolean) {
        val dir = Storage.llmDir(ctx).apply { mkdirs() }
        val tmp = importPartialFile(ctx, def)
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
                        val p = ((total * 100) / def.expectedBytes).toInt().coerceIn(0, 99)
                        onProgress(p)
                    }
                }
            }
            if (tmp.length() != def.expectedBytes) throw MediaException("Файл модели неполный или не та версия (ожидается ${def.sizeLabel})")
            val dest = file(ctx, def)
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) { tmp.copyTo(dest, overwrite = true); tmp.delete() }
            onProgress(100)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    fun download(ctx: Context, def: LlmModelDef = active(ctx), onProgress: (Long, Long) -> Unit, cancelled: () -> Boolean) {
        val dir = Storage.llmDir(ctx).apply { mkdirs() }
        val tmp = partialFile(ctx, def)
        var existing = if (tmp.isFile) tmp.length() else 0L
        if (existing == def.expectedBytes) {
            // Файл уже докачан полностью, но процесс могли убить до переименования.
            val dest = file(ctx, def)
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) { tmp.copyTo(dest, overwrite = true); tmp.delete() }
            return
        }
        if (existing > def.expectedBytes) { tmp.delete(); existing = 0L }
        var url = java.net.URL(def.downloadUrl)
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
                    onProgress(total, def.expectedBytes)
                    while (true) {
                        if (cancelled()) throw CancellationException("Отменено")
                        val n = src.read(buf)
                        if (n < 0) break
                        dst.write(buf, 0, n); total += n
                        onProgress(total, def.expectedBytes)
                    }
                }
            }
        } finally { c.disconnect() }
        if (tmp.length() != def.expectedBytes) throw MediaException("Модель скачалась не полностью")
        val dest = file(ctx, def)
        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) { tmp.copyTo(dest, overwrite = true); tmp.delete() }
    }

    fun delete(ctx: Context, def: LlmModelDef = active(ctx)) {
        file(ctx, def).delete()
        partialFile(ctx, def).delete()
        importPartialFile(ctx, def).delete()
        clearCache(ctx)
    }

    fun deleteAll(ctx: Context) {
        val dir = Storage.llmDir(ctx)
        dir.listFiles()?.forEach { it.delete() }
        dir.delete()
        clearCache(ctx)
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
        val def = LlmModel.active(app)
        synchronized(lock) {
            if (_state.value.running) return
            cancelFlag.set(false)
            _state.value = LlmInstallState("download", "Скачивание ${def.title}", 0, def.expectedBytes, true)
            scope.launch {
                val err = runCatching {
                    LlmModel.download(app, def, { done, total ->
                        val cur = _state.value
                        if (cur.kind == "download" && cur.running) _state.value = cur.copy(done = done, total = total)
                    }, { cancelFlag.get() })
                }.exceptionOrNull()?.let { if (it is CancellationException) "Скачивание отменено" else (it.message ?: "Не удалось скачать модель") }
                val ok = err == null && LlmModel.isInstalled(app, def)
                synchronized(lock) {
                    _state.value = _state.value.copy(
                        running = false, label = if (ok) "${def.title} установлена" else "Скачивание",
                        error = if (ok) null else err ?: "Модель не установлена", finishedSerial = ++serial,
                    )
                }
                if (ok) { AppLog.event(app, "I", "llm_downloaded", "model=${def.key}"); Processor.bump() }
            }
        }
    }

    fun startImport(ctx: Context, uri: Uri) {
        val app = ctx.applicationContext
        val def = LlmModel.active(app)
        synchronized(lock) {
            if (_state.value.running) return
            cancelFlag.set(false)
            _state.value = LlmInstallState("import", "Импорт ${def.title}", 0, def.expectedBytes, true)
            scope.launch {
                val err = runCatching {
                    LlmModel.importFromUri(app, uri, def, { p ->
                        val cur = _state.value
                        if (cur.kind == "import" && cur.running) _state.value = cur.copy(done = p.toLong() * def.expectedBytes / 100, total = def.expectedBytes)
                    }, { cancelFlag.get() })
                }.exceptionOrNull()?.let { if (it is CancellationException) "Импорт отменён" else (it.message ?: "Не удалось импортировать модель") }
                val ok = err == null && LlmModel.isInstalled(app, def)
                synchronized(lock) {
                    _state.value = _state.value.copy(
                        running = false, label = if (ok) "${def.title} установлена" else "Импорт",
                        error = if (ok) null else err ?: "Модель не установлена", finishedSerial = ++serial,
                    )
                }
                if (ok) { AppLog.event(app, "I", "llm_imported", "model=${def.key}"); Processor.bump() }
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
    val liveText: String = "",
    val exactSpeed: Boolean = false,
)

data class LlmResult(
    val text: String,
    val metrics: JSONObject,
)

class LlmGuardException(message: String) : Exception(message)

/** Локальное оформление текста Gemma 4 E2B через LiteRT-LM. Оригинал не изменяется. */
object LlmFormatter {
    const val PROMPT_VERSION = 8
    const val CHUNK_MAX_CHARS = 3600
    const val MAX_OUTPUT_TOKENS = 3072

    const val SYSTEM_PROMPT = """Ты — редактор автоматической расшифровки устной речи. В ней много ошибок распознавания, оборванных фраз и лишних слов. Восстанови связную правильную речь и оформи её в Markdown, сохранив смысл, факты, числа и порядок изложения.

Тебе разрешено и нужно менять слова и формы слов:
- исправляй искажённые слова и обороты по смыслу и звучанию: «над» → «нот», «много нат» → «много нот», «все а» → «все», «фа дьес ре» → «фа-диез, ре», «скрипичный клеч» → «скрипичный ключ», «бимолем» → «бемоль», «чат жпти» → «ChatGPT»;
- согласуй падежи, числа и предлоги, восстанавливай окончания и порядок слов: «с диез и бемоль» → «с диезом и бемолем», «железобетонный запомнили» → «железобетонно запомнили»;
- строй из обрывков нормальные полные предложения литературным русским языком; если фраза распознана криво, но смысл понятен, переформулируй её связно, а не копируй ошибки; совсем неразборчивый обрывок можно опустить, но не выдумывай факты.

При этом:
1. Сохрани все факты, числа, имена, термины, примеры и последовательность. Не сокращай содержание до краткого пересказа и не добавляй факты, которых не было в тексте.
2. Убери слова-паразиты, оговорки, заикания и повторы: «угу», «ага», «э-э», «эм», «ну», «вот», «как бы», «короче», «типа», «значит», повторы одинаковых слов и пар («окей, окей» → «окей»; «загрузка, загрузка» → «загрузка»). Смысловые «да», «нет», «можно», «нельзя», числа и названия нот сохраняй.
3. Расставь знаки препинания и заглавные буквы, разбей на абзацы. Если в тексте 2–3 темы, добавь короткие заголовки ##; не придумывай заголовков для обрывков и продолжений.
4. Пиши обычными абзацами; списки — только для настоящих перечислений из 3+ однотипных пунктов.
5. Верни только Markdown: без пояснений, без общего заголовка # и без обёртки ```.

Пример: «Э-э, ну вот, короче, мы решили поехать в Казань, да, угу, в июле.» → «Мы решили поехать в Казань в июле.»"""

    private const val RETRY_INSTRUCTION = """В прошлой попытке ты слишком сильно сократил текст или потерял числа/содержательные факты. Сейчас перепиши аккуратно: сохрани все предложения, факты и числа, убери только явные слова-паразиты и повторы, исправляй ошибки распознавания, но не выбрасывай содержание. Длина результата должна быть не меньше 75% исходного фрагмента."""

    private val fillerWords = setOf(
        "ээ", "эм", "мм", "ну", "вот", "как", "бы", "короче", "просто", "вообще", "значит",
        "типа", "вроде", "это", "самое", "так", "сказать", "понимаешь", "слушай"
    )

    fun chunkText(text: String, maxChars: Int = CHUNK_MAX_CHARS): List<String> {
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

    private val unitWords = mapOf(
        "ноль" to 0, "два" to 2, "две" to 2, "три" to 3, "четыре" to 4, "пять" to 5,
        "шесть" to 6, "семь" to 7, "восемь" to 8, "девять" to 9,
    )
    private val teenWords = mapOf(
        "десять" to 10, "одиннадцать" to 11, "двенадцать" to 12, "тринадцать" to 13,
        "четырнадцать" to 14, "пятнадцать" to 15, "шестнадцать" to 16, "семнадцать" to 17,
        "восемнадцать" to 18, "девятнадцать" to 19,
    )
    private val tensWords = mapOf(
        "двадцать" to 20, "тридцать" to 30, "сорок" to 40, "пятьдесят" to 50,
        "шестьдесят" to 60, "семьдесят" to 70, "восемьдесят" to 80, "девяносто" to 90,
    )
    private val hundredWords = mapOf(
        "сто" to 100, "двести" to 200, "триста" to 300, "четыреста" to 400,
        "пятьсот" to 500, "шестьсот" to 600, "семьсот" to 700, "восемьсот" to 800, "девятьсот" to 900,
    )
    private val ordinalWords = buildMap {
        fun add(value: String, vararg forms: String) { forms.forEach { put(it, value) } }
        add("1", "первый", "первого", "первому", "первом", "первая", "первой", "первое")
        add("2", "второй", "второго", "второму", "втором", "вторая", "второе")
        add("3", "третий", "третьего", "третьему", "третьем", "третья", "третьей", "третье")
        add("4", "четвертый", "четвертого", "четвертом", "четвертая", "четвертое", "четвёртый", "четвёртого", "четвёртом", "четвёртая")
        add("5", "пятый", "пятого", "пятом", "пятая", "пятое")
        add("6", "шестой", "шестого", "шестом", "шестая", "шестое")
        add("7", "седьмой", "седьмого", "седьмом", "седьмая", "седьмое")
        add("8", "восьмой", "восьмого", "восьмом", "восьмая", "восьмое")
        add("9", "девятый", "девятого", "девятом", "девятая", "девятое")
        add("10", "десятый", "десятого", "десятом", "десятая", "десятое")
    }

    /** Числа в цифрах и словами (включая составные «двадцать пять»): guard не считает потерю числа, если «4» записано как «четыре». */
    fun numericValues(text: String, standaloneOne: Boolean = false): Set<String> {
        val out = HashSet<String>()
        Regex("\\d+").findAll(text).forEach { out += it.value }
        val lower = text.lowercase().replace('ё', 'е')
        var current = 0
        var hasCurrent = false
        fun flush() {
            if (hasCurrent) { out += current.toString(); current = 0; hasCurrent = false }
        }
        val oneWords = setOf("один", "одна", "одно")
        var previousEnd = -1
        for (m in Regex("[а-я]+").findAll(lower)) {
            val w = m.value
            // Дефис/слеш/тире между числами означает диапазон или перечисление («четыре-пять» = 4 и 5), а не составное число.
            if (previousEnd >= 0 && lower.substring(previousEnd, m.range.first).any { it == '-' || it == '–' || it == '—' || it == '/' }) flush()
            previousEnd = m.range.last + 1
            val ordinal = ordinalWords[w]
            if (ordinal != null) {
                // «Двадцать первый» — составное порядковое: 20 + 1 = 21.
                if (hasCurrent) current += ordinal.toInt() else out += ordinal
                flush()
                continue
            }
            if (w in oneWords) {
                // В исходнике «один» может быть местоимением и не проверяется; в ответе одиночное «один» — это число 1.
                if (hasCurrent) current += 1
                else if (standaloneOne) { flush(); out += "1" }
                continue
            }
            val value = hundredWords[w] ?: tensWords[w] ?: teenWords[w] ?: unitWords[w]
            if (value != null) {
                // Порядок слов в русском числительном: сотни, десятки/тинейджеры, единицы.
                if (hasCurrent && (hundredWords.containsKey(w) || (value >= 10 && (current % 100) != 0))) flush()
                current += value
                hasCurrent = true
            } else {
                flush()
            }
        }
        flush()
        return out
    }

    fun numbers(text: String): Set<String> = numericValues(text)

    data class GuardResult(val ok: Boolean, val recall: Double, val lengthRatio: Double, val reason: String = "")

    /** Проверяет, что модель оформила, а не переписала текст: сохраняются содержательные слова и числа. */
    fun guard(original: String, output: String): GuardResult {
        val src = words(original)
        val dst = words(output)
        if (dst.isEmpty()) return GuardResult(false, 0.0, 0.0, "Модель вернула пустой текст")
        val contentWords = src.filter { it.length >= 4 && it !in fillerWords }
        val lengthRatio = dst.size.toDouble() / src.size.coerceAtLeast(1)
        val dump = numericValues(output, standaloneOne = true)
        val missingNumbers = numericValues(original).count { it !in dump }
        if (contentWords.isEmpty()) {
            val ok = missingNumbers == 0 && lengthRatio in 0.6..1.8
            val reason = when {
                missingNumbers > 0 -> "Модель потеряла числа из исходного текста ($missingNumbers)"
                lengthRatio !in 0.6..1.8 -> "Сильно изменилась длина текста"
                else -> ""
            }
            return GuardResult(ok, 1.0, lengthRatio, reason)
        }
        val dstSet = dst.toSet()
        val kept = contentWords.count { it in dstSet }
        val recall = kept.toDouble() / contentWords.size
        // Модели разрешено менять слова при исправлении ошибок распознавания, поэтому требуем
        // сохранения чисел и разумной длины, а совпадение слов используем как мягкую проверку от пересказа.
        return when {
            missingNumbers > 0 -> GuardResult(false, recall, lengthRatio, "Модель потеряла числа из исходного текста ($missingNumbers)")
            recall < 0.50 -> GuardResult(false, recall, lengthRatio, "Модель слишком сильно переписала или сократила текст (сохранено ${(recall * 100).toInt()}% слов)")
            lengthRatio < 0.60 -> GuardResult(false, recall, lengthRatio, "Результат слишком короткий: модель сократила текст")
            lengthRatio > 1.8 -> GuardResult(false, recall, lengthRatio, "Результат слишком длинный: модель добавила лишнее")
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

    /** Аккуратная детерминированная доводка после модели: убирает оставшиеся «угу/ага» и повторы слов. */
    fun postClean(text: String): String {
        var s = text.replace("\r\n", "\n")
        // Междометия-паразиты отдельными словами (не трогаем «мм» как единицу измерения и слова внутри других слов).
        s = s.replace(Regex("(?iu)(?<![\\p{L}])(?:угу|ага|э-э|ээ|эм|э)(?![\\p{L}])[,.!…]*\\s*"), " ")
        // Частые частицы-паразиты, которые модель часто оставляет: «ну», «вот». «Типа» не трогаем — это может быть родительный падеж от «тип».
        s = s.replace(Regex("(?iu)(?<![\\p{L}])(?:ну|вот)(?![\\p{L}])[,.!…]*\\s*"), " ")
        // «Так», «значит», «короче», «вообще» в начале реплики с запятой/точкой или после запятой как связка-паразит.
        s = s.replace(Regex("(?imu)(^|[.!?…]\\s+)(?:так|значит|короче|вообще)[,.!…]+\\s+"), "$1")
        s = s.replace(Regex("(?iu),\\s*(?:так|значит|короче|вообще),\\s*"), ", ")
        // Повторы одинаковых слов и коротких пар: «загрузка, загрузка», «в самом, в самом» → один раз.
        s = s.replace(Regex("(?iu)(?<![\\p{L}\\p{N}])([\\p{L}-]{2,})(?:[,;:]?\\s+\\1(?![\\p{L}\\p{N}]))+"), "$1")
        s = s.replace(Regex("(?iu)(?<![\\p{L}\\p{N}])([\\p{L}-]+\\s+[\\p{L}-]+)(?:[,;:]?\\s+\\1(?![\\p{L}\\p{N}]))+"), "$1")
        s = s.replace(Regex("[ \\t]+"), " ")
        s = s.replace(Regex("\\s+([,.!?;:])"), "$1")
        s = s.replace(Regex("([,;:])\\s*([.!?…])"), "$2")
        s = s.replace(Regex("\\.{2,}"), ".")
        s = s.replace(Regex("(?m)^[\\s,.;:!?…—–-]+$"), "")
        s = s.replace(Regex("\\n{3,}"), "\n\n")
        s = s.lines().joinToString("\n") { it.trim() }.trim()
        s = s.replace(Regex("(?im)(^|[.!?…]\\s+)([а-яё])")) { m -> m.groupValues[1] + m.groupValues[2].uppercase() }
        return s
    }

    private fun atomicWrite(file: File, text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, ".${file.name}.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun sha256(text: String): String {
        val d = java.security.MessageDigest.getInstance("SHA-256")
        return d.digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun aiDir(ctx: Context, transcriptId: String) = File(Storage.transcriptDir(ctx, transcriptId), "ai")
    private fun chunkFile(dir: File, index: Int) = File(dir, "chunk-%04d.md".format(index + 1))

    private fun meaningfulTitle(title: String): String? {
        val t = title.trim()
        if (t.isBlank()) return null
        if (t.length > 100) return null
        if (Regex("^[\\d_\\-., ]+$").matches(t)) return null
        return t
    }

    private fun previousTail(previous: String?): String {
        val clean = previous?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        if (clean.length <= 180) return clean
        val cut = clean.takeLast(180)
        val space = cut.indexOf(' ')
        return if (space in 0..cut.length / 3) cut.substring(space + 1) else cut
    }

    private fun userPrompt(index: Int, total: Int, chunk: String, outputs: List<String>, title: String): String = buildString {
        append("Фрагмент ${index + 1} из $total сырой расшифровки.")
        meaningfulTitle(title)?.let { append("\nНазвание записи: $it.") }
        if (index > 0) {
            val tail = previousTail(outputs.lastOrNull())
            if (tail.isNotBlank()) append("\nЭто продолжение предыдущего фрагмента. Не повторяй его содержание и не добавляй заголовок, если тема не сменилась. Конец предыдущего фрагмента: «…$tail»")
        }
        append("\nОтредактируй этот фрагмент: исправь ошибки распознавания и построй связные предложения, сохранив все факты и смысл. Верни только Markdown.\n\n")
        append(chunk)
    }

    data class ChunkGen(
        val text: String,
        val elapsedMs: Long,
        val firstTokenMs: Long,
        val finishReason: String,
        val prefillTokens: Int,
        val decodeTokens: Int,
        val prefillTokPerSec: Double,
        val decodeTokPerSec: Double,
    )

    private fun createEngine(ctx: Context, def: LlmModelDef, backend: String, threads: Int, mtp: Boolean): Engine {
        ExperimentalFlags.enableBenchmark = true
        ExperimentalFlags.enableSpeculativeDecoding = mtp
        val config = EngineConfig(
            modelPath = LlmModel.file(ctx, def).absolutePath,
            backend = if (backend == "gpu") Backend.GPU() else Backend.CPU(threads, threads),
            cacheDir = LlmModel.cacheDir(ctx).apply { mkdirs() }.absolutePath,
        )
        val engine = Engine(config)
        try {
            engine.initialize()
            return engine
        } catch (e: Throwable) {
            runCatching { engine.close() }
            throw e
        }
    }

    fun format(
        ctx: Context,
        transcriptId: String,
        originalText: String,
        title: String,
        onProgress: (LlmProgress) -> Unit,
        onChunkSaved: (done: Int, total: Int, combined: String) -> Unit,
        cancelled: () -> Boolean,
    ): LlmResult {
        val modelDef = LlmModel.active(ctx)
        if (!LlmModel.isInstalled(ctx, modelDef)) throw MediaException("Модель ${modelDef.title} не установлена")
        val chunkMax = modelDef.chunkMaxChars
        val chunks = chunkText(originalText, chunkMax)
        if (chunks.isEmpty()) throw MediaException("Пустой текст для оформления")
        val sourceHash = sha256(originalText)
        val dir = aiDir(ctx, transcriptId).apply { mkdirs() }
        val stateFile = File(dir, "state.json")

        var outputs = ArrayList<String>()
        var resumed = false
        val previousState = runCatching { JSONObject(stateFile.readText(Charsets.UTF_8)) }.getOrNull()
        val matches = previousState != null &&
            previousState.optString("sourceHash") == sourceHash &&
            previousState.optInt("promptVersion") == PROMPT_VERSION &&
            previousState.optInt("chunkMax") == chunkMax &&
            previousState.optString("model") == modelDef.modelId &&
            previousState.optInt("chunks") == chunks.size
        if (matches) {
            val done = previousState!!.optInt("done", 0).coerceIn(0, chunks.size)
            for (i in 0 until done) {
                val f = chunkFile(dir, i)
                val text = if (f.isFile) f.readText(Charsets.UTF_8) else break
                if (text.isBlank()) break
                outputs += text
            }
            resumed = outputs.isNotEmpty()
        }
        if (!matches) {
            // Несовместимое состояние (другая версия промпта/модели): начинаем новый прогон,
            // но не стираем видимый пользователю partial до первого нового сохранённого фрагмента.
            Storage.deleteRecursively(dir)
            dir.mkdirs()
            outputs = ArrayList()
            resumed = false
        } else if (previousState != null && outputs.size < previousState.optInt("done", 0)) {
            // Часть файлов фрагментов отсутствует/повреждена: продолжаем с последнего целого, не теряя всё.
            outputs = ArrayList(outputs)
            resumed = outputs.isNotEmpty()
        }
        fun writeState(done: Int, fallbacks: Int, extra: JSONObject? = null) {
            val st = JSONObject().apply {
                put("sourceHash", sourceHash); put("promptVersion", PROMPT_VERSION)
                put("chunkMax", chunkMax); put("model", modelDef.modelId)
                put("chunks", chunks.size); put("done", done)
                put("fallbacks", fallbacks); put("updatedAt", System.currentTimeMillis())
                if (extra != null) put("metrics", extra)
            }
            runCatching { atomicWrite(stateFile, st.toString(1)) }
        }
        fun combined(): String = outputs.joinToString("\n\n").trim()
        if (resumed) {
            writeState(outputs.size, previousState?.optInt("fallbacks", 0) ?: 0, previousState?.optJSONObject("metrics"))
            onChunkSaved(outputs.size, chunks.size, combined())
            AppLog.event(ctx, "I", "llm_resumed", "from=${outputs.size + 1} chunks=${chunks.size} chars=${combined().length}")
        } else if (outputs.isEmpty()) {
            writeState(0, 0)
        }

        val began = android.os.SystemClock.elapsedRealtime()
        var totalChars = combined().length
        var totalDecodeTokens = 0
        var totalApproxTokens = 0
        var totalDecodeMs = 0L
        var totalPrefillTokens = 0
        var fallbackCount = previousState?.takeIf { matches }?.optInt("fallbacks", 0) ?: 0
        val perChunk = JSONArray()
        if (resumed && matches && previousState!!.optJSONObject("metrics")?.optJSONArray("perChunk") != null) {
            // Восстановим уже накопленные метрики фрагментов для итоговой телеметрии.
            runCatching {
                val arr = previousState.optJSONObject("metrics")!!.optJSONArray("perChunk")!!
                for (i in 0 until arr.length()) {
                    if (i >= outputs.size) break
                    val o = arr.getJSONObject(i)
                    perChunk.put(o)
                    totalDecodeTokens += o.optInt("outputTokens")
                    totalApproxTokens += o.optInt("outputTokensApprox")
                    totalPrefillTokens += o.optInt("prefillTokens")
                    totalDecodeMs += (o.optLong("elapsedMs") - o.optLong("firstTokenMs")).coerceAtLeast(1)
                }
            }
        }

        fun emitProgress(
            stage: String, index: Int, detail: String, live: String,
            elapsedMs: Long = android.os.SystemClock.elapsedRealtime() - began,
            tps: Double = 0.0, approxTokens: Int = totalApproxTokens, exact: Boolean = false,
        ) {
            onProgress(LlmProgress(
                stage = stage, chunkIndex = index, chunks = chunks.size,
                generatedChars = live.length, elapsedMs = elapsedMs, tokensPerSec = tps,
                approxOutputTokens = approxTokens, detail = detail, liveText = live, exactSpeed = exact,
            ))
        }

        // Все фрагменты уже готовы (например, процесс завершился после сохранения последнего фрагмента).
        if (outputs.size >= chunks.size) {
            val combined = combined()
            val check = guard(originalText, combined)
            if (!check.ok) {
                AppLog.event(ctx, "W", "llm_guard_rejected", "reason=${check.reason} recall=${"%.2f".format(check.recall)} lengthRatio=${"%.2f".format(check.lengthRatio)}")
                throw LlmGuardException("${check.reason}. Результат не сохранён, оригинал не изменён.")
            }
            val avgRealTps = if (totalDecodeTokens > 0 && totalDecodeMs > 0) totalDecodeTokens * 1000.0 / totalDecodeMs else 0.0
            val metrics = JSONObject().apply {
                put("model", modelDef.modelId); put("backend", "resumed")
                put("chunks", chunks.size); put("charsIn", originalText.length); put("charsOut", combined.length)
                put("outputTokens", totalDecodeTokens); put("outputTokensApprox", totalApproxTokens)
                put("prefillTokens", totalPrefillTokens); put("elapsedMs", 0)
                put("avgTokensPerSec", avgRealTps); put("decodeTokensPerSecTypical", avgRealTps)
                put("guardRecall", check.recall); put("guardLengthRatio", check.lengthRatio)
                put("guardFallbacks", fallbackCount); put("perChunk", perChunk)
            }
            if (avgRealTps > 0) AppPrefs.recordLlmSpeed(ctx, avgRealTps)
            AppLog.event(ctx, "I", "llm_formatted", "model=${modelDef.key} chunks=${chunks.size} charsIn=${originalText.length} charsOut=${combined.length} elapsedMs=0 resumed=true avgTokPerSec=${"%.1f".format(avgRealTps)} recall=${"%.2f".format(check.recall)}")
            return LlmResult(combined, metrics)
        }

        val llmThreads = AppPrefs.llmThreads(ctx)
        val mtp = AppPrefs.llmMtp(ctx) && modelDef.key == LlmModel.GEMMA.key
        val backendPref = AppPrefs.llmBackend(ctx)
        val gpuSig = "${android.os.Build.MODEL}/${android.os.Build.VERSION.SDK_INT}/${modelDef.fileName}"
        val candidates = when (backendPref) {
            "cpu" -> listOf("cpu")
            "gpu" -> listOf("gpu", "cpu")
            else -> {
                val gpuFailed = AppPrefs.prefs(ctx).getString("llm_gpu_failed_sig", null) == gpuSig
                if (gpuFailed) listOf("cpu") else listOf("gpu", "cpu")
            }
        }
        val engineBegan = android.os.SystemClock.elapsedRealtime()
        emitProgress(if (resumed) "Продолжение оформления" else "Загрузка Gemma 4 E2B", outputs.size + 1, "Подготовка модели", combined())
        var engine: Engine? = null
        var backendUsed = ""
        var lastBackendError = ""
        for (candidate in candidates) {
            if (cancelled()) throw CancellationException("Отменено")
            try {
                engine = createEngine(ctx, modelDef, candidate, llmThreads, mtp)
                backendUsed = candidate
                break
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                lastBackendError = e.message ?: e.javaClass.simpleName
                AppLog.event(ctx, "W", "llm_backend_failed", "backend=$candidate mtp=$mtp type=${e.javaClass.simpleName}")
                if (candidate == "gpu" && backendPref != "cpu") {
                    AppPrefs.prefs(ctx).edit().putString("llm_gpu_failed_sig", gpuSig).apply()
                }
            }
        }
        val activeEngine = engine ?: throw MediaException("Не удалось запустить модель Gemma. Проверьте, что файл модели не повреждён, и повторите.")
        val loadMs = android.os.SystemClock.elapsedRealtime() - engineBegan
        AppLog.event(ctx, "I", "llm_loaded", "loadMs=$loadMs model=${modelDef.key} chunks=${chunks.size} backend=$backendUsed threads=$llmThreads mtp=$mtp resumedFrom=${outputs.size + 1}")

        fun generate(systemPrompt: String, prompt: String, temperature: Double, topK: Int, topP: Double, index: Int): ChunkGen {
            val chunkBegan = android.os.SystemClock.elapsedRealtime()
            var firstTokenMs = -1L
            val out = StringBuilder()
            var lastFinish = ""
            var lastEmit = 0L
            val conversation = activeEngine.createConversation(
                ConversationConfig(
                    systemInstruction = Contents.of(systemPrompt),
                    samplerConfig = SamplerConfig(topK = topK, topP = topP, temperature = temperature, seed = 42),
                    maxOutputToken = modelDef.maxOutputTokens,
                    thinkingConfig = ThinkingConfig(enableThinking = false),
                )
            )
            var bi: com.google.ai.edge.litertlm.BenchmarkInfo? = null
            try {
                emitProgress("Обработка фрагмента ${index + 1}/${chunks.size}", index + 1, "Ожидание первого токена", combined())
                try {
                    runBlocking {
                        conversation.sendMessageAsync(prompt).collect { msg: Message ->
                            if (cancelled()) throw CancellationException("Отменено")
                            msg.finishReason?.takeIf { it.isNotBlank() }?.let { lastFinish = it }
                            val piece = msg.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
                            if (piece.isNotEmpty()) {
                                if (firstTokenMs < 0) firstTokenMs = android.os.SystemClock.elapsedRealtime() - chunkBegan
                                out.append(piece)
                                val now = android.os.SystemClock.elapsedRealtime()
                                if (out.length % 12 == 0 || now - lastEmit >= 350) {
                                    lastEmit = now
                                    val live = if (outputs.isEmpty()) cleanOutput(out.toString())
                                    else (outputs.joinToString("\n\n") + "\n\n" + cleanOutput(out.toString())).trim()
                                    val approx = (out.length / 3.5).toInt()
                                    val tps = if (firstTokenMs >= 0) approx * 1000.0 / (now - chunkBegan - firstTokenMs).coerceAtLeast(1) else 0.0
                                    emitProgress(
                                        "Генерация ${index + 1}/${chunks.size}", index + 1,
                                        "Фрагмент: ${out.length} символов · первый токен ${if (firstTokenMs >= 0) firstTokenMs else 0} мс",
                                        live, android.os.SystemClock.elapsedRealtime() - began, tps,
                                        totalApproxTokens + approx,
                                    )
                                }
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    runCatching { conversation.cancelProcess() }
                    throw e
                }
                bi = runCatching { conversation.getBenchmarkInfo() }.getOrNull()
            } finally {
                runCatching { conversation.close() }
            }
            val chunkMs = android.os.SystemClock.elapsedRealtime() - chunkBegan
            val prefillTok = bi?.lastPrefillTokenCount ?: 0
            val decodeTok = bi?.lastDecodeTokenCount ?: 0
            val prefillTps = bi?.lastPrefillTokensPerSecond ?: 0.0
            val decodeTps = bi?.lastDecodeTokensPerSecond ?: 0.0
            val ttft = bi?.timeToFirstTokenInSecond?.let { (it * 1000).toLong() }?.takeIf { it > 0 } ?: firstTokenMs.coerceAtLeast(0)
            return ChunkGen(
                text = out.toString(), elapsedMs = chunkMs, firstTokenMs = ttft, finishReason = lastFinish,
                prefillTokens = prefillTok, decodeTokens = decodeTok, prefillTokPerSec = prefillTps, decodeTokPerSec = decodeTps,
            )
        }

        try {
            val debugChunkLimit = if (BuildConfig.DEBUG) AppPrefs.llmChunkLimit(ctx) else 0
            for ((index, chunk) in chunks.withIndex()) {
                if (index < outputs.size) continue
                if (debugChunkLimit > 0 && index >= debugChunkLimit) {
                    AppLog.event(ctx, "I", "llm_test_limit", "done=${outputs.size} limit=$debugChunkLimit chunks=${chunks.size}")
                    throw CancellationException("Тестовый лимит фрагментов")
                }
                if (cancelled()) throw CancellationException("Отменено")
                val prompt = userPrompt(index, chunks.size, chunk, outputs, title)
                val chunkBegan = android.os.SystemClock.elapsedRealtime()
                var gen = generate(SYSTEM_PROMPT, prompt, temperature = 0.1, topK = 10, topP = 0.95, index = index)
                var cleaned = postClean(cleanOutput(gen.text))
                var check = if (cleaned.isBlank()) LlmFormatter.GuardResult(false, 0.0, 0.0, "Gemma вернула пустой ответ") else guard(chunk, cleaned)
                var fallback = false
                if (!check.ok) {
                    AppLog.event(ctx, "W", "llm_chunk_guard_rejected", "index=${index + 1}/${chunks.size} reason=${check.reason.take(60)} recall=${"%.2f".format(check.recall)} lengthRatio=${"%.2f".format(check.lengthRatio)}")
                    emitProgress("Повтор фрагмента ${index + 1}/${chunks.size}", index + 1, "Проверка не прошла — повторяю аккуратнее", combined())
                    val retryBegan = android.os.SystemClock.elapsedRealtime()
                    val retry = generate(SYSTEM_PROMPT + "\n\n" + RETRY_INSTRUCTION, prompt, temperature = 0.0, topK = 1, topP = 1.0, index = index)
                    val retryCleaned = postClean(cleanOutput(retry.text))
                    val retryCheck = if (retryCleaned.isBlank()) LlmFormatter.GuardResult(false, 0.0, 0.0, "Gemma вернула пустой ответ") else guard(chunk, retryCleaned)
                    if (retryCheck.ok) {
                        gen = retry; cleaned = retryCleaned; check = retryCheck
                    } else {
                        fallback = true
                        fallbackCount++
                        cleaned = chunk.trim()
                        check = guard(chunk, cleaned)
                        if (cleaned.isBlank() || (words(cleaned).isNotEmpty() && !check.ok)) throw MediaException("Не удалось оформить фрагмент ${index + 1} без потери текста")
                        AppLog.event(ctx, "W", "llm_chunk_fallback", "index=${index + 1}/${chunks.size} reason=${retryCheck.reason.take(60)} retryMs=${android.os.SystemClock.elapsedRealtime() - retryBegan}")
                    }
                }
                outputs += cleaned
                val combinedNow = combined()
                if (!Storage.transcriptDir(ctx, transcriptId).isDirectory) {
                    throw CancellationException("Расшифровка удалена")
                }
                atomicWrite(chunkFile(dir, index), cleaned)
                val realTokens = if (gen.decodeTokens > 0) gen.decodeTokens else (cleaned.length / 3.5).toInt()
                val approxTokens = (cleaned.length / 3.5).toInt()
                totalDecodeTokens += realTokens
                totalApproxTokens += approxTokens
                totalChars = combinedNow.length
                if (gen.decodeTokPerSec > 0) {
                    val decodeMs = (gen.elapsedMs - gen.firstTokenMs).coerceAtLeast(1)
                    totalDecodeMs += decodeMs
                }
                if (gen.prefillTokens > 0) totalPrefillTokens += gen.prefillTokens
                perChunk.put(JSONObject().apply {
                    put("index", index + 1); put("charsIn", chunk.length); put("charsOut", cleaned.length)
                    put("outputTokens", gen.decodeTokens); put("outputTokensApprox", approxTokens)
                    put("firstTokenMs", gen.firstTokenMs); put("elapsedMs", gen.elapsedMs)
                    put("tokensPerSec", gen.decodeTokPerSec); put("prefillTokensPerSec", gen.prefillTokPerSec)
                    put("prefillTokens", gen.prefillTokens); put("finishReason", gen.finishReason)
                    put("fallback", fallback); put("guardRecall", check.recall); put("guardLengthRatio", check.lengthRatio)
                })
                val partialMetrics = JSONObject().apply {
                    put("outputTokens", totalDecodeTokens); put("outputTokensApprox", totalApproxTokens)
                    put("perChunk", perChunk)
                }
                writeState(outputs.size, fallbackCount, partialMetrics)
                onChunkSaved(outputs.size, chunks.size, combinedNow)
                val chunkMs = android.os.SystemClock.elapsedRealtime() - chunkBegan
                val chunkTps = if (gen.decodeTokPerSec > 0) gen.decodeTokPerSec else approxTokens * 1000.0 / (chunkMs - gen.firstTokenMs).coerceAtLeast(1)
                AppLog.event(
                    ctx, "I", "llm_chunk_done",
                    "index=${index + 1}/${chunks.size} charsIn=${chunk.length} charsOut=${cleaned.length} firstTokenMs=${gen.firstTokenMs} " +
                        "decodeTps=${"%.1f".format(gen.decodeTokPerSec)} chunkMs=$chunkMs recall=${"%.2f".format(check.recall)} " +
                        "ratio=${"%.2f".format(check.lengthRatio)} fallback=$fallback finish=${gen.finishReason.take(24)}"
                )
                emitProgress(
                    "Готово ${index + 1}/${chunks.size}", index + 1,
                    "Фрагмент $chunkMs мс · ${"%.1f".format(chunkTps)} ток/с" + if (fallback) " · оставлен исходный текст" else "",
                    combinedNow, android.os.SystemClock.elapsedRealtime() - began, chunkTps,
                    totalApproxTokens, exact = gen.decodeTokPerSec > 0,
                )
            }
        } finally {
            runCatching { activeEngine.close() }
            runCatching { LlmModel.clearWeightCaches(ctx) }
        }

        val elapsed = android.os.SystemClock.elapsedRealtime() - began
        val combined = combined()
        val check = guard(originalText, combined)
        if (!check.ok) {
            AppLog.event(ctx, "W", "llm_guard_rejected", "reason=${check.reason} recall=${"%.2f".format(check.recall)} lengthRatio=${"%.2f".format(check.lengthRatio)}")
            throw LlmGuardException("${check.reason}. Результат не сохранён, оригинал не изменён.")
        }
        val avgRealTps = if (totalDecodeTokens > 0 && totalDecodeMs > 0) totalDecodeTokens * 1000.0 / totalDecodeMs else totalApproxTokens * 1000.0 / elapsed.coerceAtLeast(1)
        val metrics = JSONObject().apply {
            put("model", modelDef.modelId)
            put("backend", "${backendUsed.uppercase()} · $llmThreads потоков" + if (mtp) " · MTP" else "")
            put("chunks", chunks.size)
            put("charsIn", originalText.length)
            put("charsOut", combined.length)
            put("outputTokens", totalDecodeTokens)
            put("outputTokensApprox", totalApproxTokens)
            put("prefillTokens", totalPrefillTokens)
            put("elapsedMs", elapsed)
            put("avgTokensPerSec", avgRealTps)
            put("decodeTokensPerSecTypical", avgRealTps)
            put("guardRecall", check.recall)
            put("guardLengthRatio", check.lengthRatio)
            put("guardFallbacks", fallbackCount)
            put("promptVersion", PROMPT_VERSION)
            put("resumedFrom", if (resumed) outputs.size + 1 else 1)
            put("perChunk", perChunk)
        }
        AppLog.event(
            ctx, "I", "llm_formatted",
            "model=${modelDef.key} chunks=${chunks.size} charsIn=${originalText.length} charsOut=${combined.length} elapsedMs=$elapsed " +
                "backend=$backendUsed threads=$llmThreads mtp=$mtp avgTokPerSec=${"%.1f".format(avgRealTps)} " +
                "fallbacks=$fallbackCount recall=${"%.2f".format(check.recall)}"
        )
        AppPrefs.recordLlmSpeed(ctx, avgRealTps)
        return LlmResult(combined, metrics)
    }
}
