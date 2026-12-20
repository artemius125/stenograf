package pro.netcraze.stenograf

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import pro.netcraze.stenograf.engine.AsrOutcome
import pro.netcraze.stenograf.engine.BatchTranscriber
import pro.netcraze.stenograf.engine.CpuTuning
import pro.netcraze.stenograf.engine.GigaamVad
import pro.netcraze.stenograf.engine.ModelInstaller
import pro.netcraze.stenograf.engine.PcmFile
import pro.netcraze.stenograf.engine.Recognizer
import pro.netcraze.stenograf.engine.SegmentationMode
import java.io.File
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

data class JobState(
    val jobId: String,
    val title: String,
    val kind: String,              // asr | format
    val stage: String,
    val progress: Float?,          // 0..1 или null (неопределённый)
    val detail: String = "",
    val elapsedMs: Long = 0,
    val tokensPerSec: Double = 0.0,
    val generatedChars: Int = 0,
    val chunkIndex: Int = 0,
    val chunks: Int = 0,
    val status: String = "running", // running | done | error | cancelled
    val message: String? = null,
    val transcriptId: String? = null,
    val liveText: String = "",
    val exactSpeed: Boolean = false,
)

data class JobRequest(
    val jobId: String,
    val kind: String,              // asr | format
    val source: String,            // FILE | LINK | FORMAT
    val action: String,            // TRANSCRIBE | SAVE_VIDEO | SAVE_AUDIO | FORMAT
    val title: String,
    val sourceName: String,
    val uri: String? = null,
    val url: String? = null,
    val formatId: String? = null,
    val formatExt: String? = null,
    val transcriptId: String? = null,
    val restart: Boolean = false,
)

object Processor {
    val state = MutableStateFlow<JobState?>(null)
    val dataVersion = MutableStateFlow(0L)
    private val cancelRequests = java.util.concurrent.ConcurrentHashMap<String, AtomicBoolean>()
    @Volatile private var currentJobId: String? = null
    @Volatile private var lastQueuedJobId: String? = null
    @Volatile var busy: Boolean = false
        private set
    @Volatile var queuedJobs: Int = 0

    /** Отмена конкретной задачи (по умолчанию — активной или только что поставленной в очередь). */
    fun requestCancel(jobId: String? = null) {
        val target = jobId ?: currentJobId ?: (if (busy) lastQueuedJobId else null) ?: return
        cancelRequests.computeIfAbsent(target) { AtomicBoolean(false) }.set(true)
    }

    fun bump() { dataVersion.value = System.currentTimeMillis() }

    fun dismissState() {
        if (!busy && state.value?.status != "running") state.value = null
    }

    /** Очередь службы опустела: снимаем busy и публикуем итоговое состояние. */
    fun onQueueDrained() {
        busy = false
        queuedJobs = 0
        lastQueuedJobId = null
        bump()
    }

    private fun enqueue(req: JobRequest) {
        busy = true
        queuedJobs++
        lastQueuedJobId = req.jobId
        if (state.value?.status != "running") {
            state.value = JobState(
                jobId = req.jobId, title = req.title, kind = req.kind,
                stage = "В очереди", progress = null, status = "running",
                transcriptId = req.transcriptId ?: req.jobId,
            )
        }
    }

    private fun launch(ctx: Context, req: JobRequest) {
        try {
            startService(ctx, req)
        } catch (e: Throwable) {
            busy = false
            queuedJobs = (queuedJobs - 1).coerceAtLeast(0)
            if (req.kind == "asr") TranscriptStore.updateStatus(ctx, req.transcriptId ?: req.jobId, "error", "Не удалось запустить обработку")
            state.value = JobState(
                jobId = req.jobId, title = req.title, kind = req.kind, stage = "Ошибка", progress = null,
                status = "error", message = "Не удалось запустить обработку", transcriptId = req.transcriptId ?: req.jobId,
            )
            AppLog.event(ctx, "E", "job_start_failed", "kind=${req.kind} error=${e.javaClass.simpleName}")
            bump()
        }
    }

    private fun startService(ctx: Context, req: JobRequest) {
        val intent = Intent(ctx, ProcessingService::class.java).apply {
            action = ProcessingService.ACTION_START
            putExtra("jobId", req.jobId); putExtra("kind", req.kind); putExtra("source", req.source)
            putExtra("action", req.action); putExtra("title", req.title); putExtra("sourceName", req.sourceName)
            putExtra("uri", req.uri); putExtra("url", req.url); putExtra("formatId", req.formatId)
            putExtra("formatExt", req.formatExt); putExtra("transcriptId", req.transcriptId)
            putExtra("restart", req.restart)
        }
        ContextCompat.startForegroundService(ctx, intent)
    }

    fun submitFile(ctx: Context, uri: Uri, fallbackName: String = "Аудио") {
        val name = displayName(ctx, uri) ?: fallbackName
        val title = name.substringBeforeLast('.').ifBlank { name }
        val id = UUID.randomUUID().toString()
        TranscriptStore.create(ctx, id, title, "FILE", name, "queued")
        val req = JobRequest(id, "asr", "FILE", "TRANSCRIBE", title, name, uri = uri.toString(), transcriptId = id)
        enqueue(req)
        AppLog.event(ctx, "I", "job_submit", "kind=FILE id=$id")
        launch(ctx, req)
        bump()
    }

    fun submitLink(
        ctx: Context, link: LinkInfo, action: String, formatId: String, formatExt: String,
    ) {
        val id = UUID.randomUUID().toString()
        val sourceName = if (link.uploader.isNotBlank()) "${link.uploader} · ${link.extractor.ifBlank { "ссылка" }}" else link.extractor.ifBlank { "ссылка" }
        TranscriptStore.create(ctx, id, link.title, "LINK", sourceName, "queued")
        val req = JobRequest(
            id, "asr", "LINK", action, link.title, sourceName,
            url = link.url, formatId = formatId, formatExt = formatExt, transcriptId = id
        )
        enqueue(req)
        AppLog.event(ctx, "I", "job_submit", "kind=LINK action=$action id=$id")
        launch(ctx, req)
        bump()
    }

    fun submitFormat(ctx: Context, transcriptId: String, restart: Boolean = false) {
        val t = TranscriptStore.summary(ctx, transcriptId) ?: return
        if (restart) AppLog.event(ctx, "I", "llm_restart_requested")
        val req = JobRequest(
            jobId = "fmt-" + UUID.randomUUID().toString(), kind = "format", source = "FORMAT", action = "FORMAT",
            title = t.title, sourceName = t.sourceName, transcriptId = transcriptId, restart = restart,
        )
        enqueue(req)
        AppLog.event(ctx, "I", "job_submit", "kind=FORMAT id=$transcriptId restart=$restart")
        launch(ctx, req)
        bump()
    }

    private fun displayName(ctx: Context, uri: Uri): String? = runCatching {
        if (uri.scheme == "content") {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } else uri.lastPathSegment
    }.getOrNull()

    private fun availMemMb(ctx: Context): Long {
        val info = ActivityManager.MemoryInfo()
        (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
        return info.availMem / (1024 * 1024)
    }

    private fun update(stateRef: MutableStateFlow<JobState?>, onState: (JobState) -> Unit, next: JobState) {
        stateRef.value = next
        runCatching { onState(next) }
    }

    /** Выполняется в фоновом потоке службы. Все временные файлы удаляются в finally. */
    fun runJob(ctx: Context, req: JobRequest, onState: (JobState) -> Unit) {
        val jobId = req.jobId
        currentJobId = jobId
        val cancelFlag = cancelRequests.computeIfAbsent(jobId) { AtomicBoolean(false) }
        val transcriptId = req.transcriptId ?: jobId
        val workDir = Storage.jobWorkDir(ctx, jobId)
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val availBefore = availMemMb(ctx)
        var resultSaved = false
        fun cancelled() = cancelFlag.get()
        fun emit(stage: String, progress: Float? = null, detail: String = "", status: String = "running", message: String? = null,
                 elapsedMs: Long = android.os.SystemClock.elapsedRealtime() - startedAt, tps: Double = 0.0, chars: Int = 0,
                 chunkIndex: Int = 0, chunks: Int = 0, liveText: String = "", exactSpeed: Boolean = false) {
            update(state, onState, JobState(
                jobId = jobId, title = req.title, kind = req.kind, stage = stage, progress = progress, detail = detail,
                elapsedMs = elapsedMs, tokensPerSec = tps, generatedChars = chars, chunkIndex = chunkIndex, chunks = chunks,
                status = status, message = message, transcriptId = transcriptId, liveText = liveText, exactSpeed = exactSpeed
            ))
        }
        fun formatPartialNote(): String {
            val s = TranscriptStore.summary(ctx, transcriptId) ?: return ""
            return if (s.aiState == "partial" && s.aiDone > 0) " Сохранено фрагментов: ${s.aiDone} из ${s.aiTotal}." else ""
        }
        try {
            if (req.kind == "format") {
                runFormat(ctx, req, transcriptId, workDir, ::cancelled, ::emit, startedAt, jobId)
                resultSaved = true
            } else {
                runAsr(ctx, req, transcriptId, workDir, ::cancelled, ::emit, startedAt, availBefore)
                resultSaved = true
            }
        } catch (e: CancellationException) {
            val id = transcriptId
            if (req.kind == "asr") {
                TranscriptStore.updateStatus(ctx, id, "cancelled")
                AppLog.event(ctx, "I", "job_cancelled", "kind=asr elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
                emit("Отменено", null, "", "cancelled", "Отменено пользователем")
            } else {
                TranscriptStore.updateStatus(ctx, id, "done")
                val s = TranscriptStore.summary(ctx, id)
                val done = if (s?.aiState == "partial") s.aiDone else 0
                val total = if (s?.aiState == "partial") s.aiTotal else 0
                val note = if (done > 0) "Оформление остановлено пользователем." else "Отменено пользователем"
                AppLog.event(ctx, "I", "job_cancelled", "kind=format elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt} doneChunks=$done totalChunks=$total")
                if (done > 0) AppLog.event(ctx, "I", "llm_partial", "done=$done total=$total reason=cancelled")
                emit("Оформление отменено", null, "", "cancelled", note)
            }
        } catch (e: Throwable) {
            val message = when (e) {
                is LlmGuardException -> e.message ?: "Модель слишком сильно изменила текст"
                is MediaException -> e.message ?: "Ошибка обработки"
                else -> humanError(e)
            }
            if (req.kind == "asr") {
                TranscriptStore.updateStatus(ctx, transcriptId, "error", message)
                TranscriptStore.putMetric(ctx, transcriptId, "failedStage", state.value?.stage ?: "")
                AppLog.event(ctx, "E", "job_failed", "kind=asr stage=${state.value?.stage?.take(40)} error=${e.javaClass.simpleName} elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
                emit("Ошибка", null, "", "error", message)
            } else {
                TranscriptStore.updateStatus(ctx, transcriptId, "done")
                val s = TranscriptStore.summary(ctx, transcriptId)
                val done = if (s?.aiState == "partial") s.aiDone else 0
                val total = if (s?.aiState == "partial") s.aiTotal else 0
                if (done > 0) AppLog.event(ctx, "I", "llm_partial", "done=$done total=$total reason=error")
                AppLog.event(ctx, "E", "job_failed", "kind=format stage=${state.value?.stage?.take(40)} error=${e.javaClass.simpleName} elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt} doneChunks=$done totalChunks=$total")
                emit("Ошибка", null, "", "error", message, liveText = state.value?.liveText.orEmpty())
            }
        } finally {
            if (req.kind == "format") {
                runCatching { LlmModel.clearWeightCaches(ctx) }
                // Если расшифровку удалили во время оформления, не оставляем осиротевшие чанки/partial.
                if (runCatching { TranscriptStore.summary(ctx, transcriptId) }.getOrNull() == null) {
                    runCatching { Storage.deleteRecursively(Storage.transcriptDir(ctx, transcriptId)) }
                }
            }
            runCatching { Storage.deleteRecursively(workDir) }
            // Убираем возможные пустые папки заданий, но не трогаем чужие активные каталоги.
            runCatching {
                Storage.workDir(ctx).listFiles()?.filter { it.isDirectory && it.name != jobId && it.listFiles().isNullOrEmpty() }?.forEach { it.delete() }
            }
            currentJobId = null
            cancelRequests.remove(jobId)
            bump()
            if (resultSaved) AppLog.event(ctx, "I", "job_done", "kind=${req.kind} elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt} availMemMb=${availMemMb(ctx)}")
        }
    }

    private fun runAsr(
        ctx: Context, req: JobRequest, transcriptId: String, workDir: File,
        cancelled: () -> Boolean,
        emit: (String, Float?, String, String, String?, Long, Double, Int, Int, Int) -> Unit,
        startedAt: Long, availBefore: Long,
    ) {
        workDir.mkdirs()
        TranscriptStore.updateStatus(ctx, transcriptId, "processing")
        bump()
        val metrics = JSONObject()
        var extractMs = 0L
        var downloadMs = 0L
        var savedTo: String? = null

        emit("Подготовка", null, "", "running", null, 0, 0.0, 0, 0, 0)
        var inputArg: String
        if (req.source == "LINK") {
            val url = req.url ?: error("Нет ссылки")
            val formatId = req.formatId ?: "bestaudio/best"
            emit("Скачивание", 0f, "0%", "running", null, 0, 0.0, 0, 0, 0)
            val began = android.os.SystemClock.elapsedRealtime()
            val outcome = YtDlpManager.download(
                ctx, url, formatId, workDir,
                onProgress = { percent, eta, line ->
                    if (cancelled()) throw CancellationException("Отменено")
                    val detail = when {
                        percent <= 0 && line.isNotBlank() -> line
                        eta > 0 -> "$percent% · осталось ~${Storage.formatDuration(eta * 1000)}"
                        else -> "$percent%"
                    }
                    emit("Скачивание", if (percent > 0) percent / 100f else null, detail, "running", null, android.os.SystemClock.elapsedRealtime() - startedAt, 0.0, 0, 0, 0)
                },
                cancelled = { cancelled() },
            )
            downloadMs = android.os.SystemClock.elapsedRealtime() - began
            metrics.put("linkDownloadMs", downloadMs).put("downloadFormat", formatId).put("downloadExt", outcome.ext)
            inputArg = outcome.file.absolutePath
            if (req.action != "TRANSCRIBE") {
                emit("Сохранение в «Загрузки»", null, "", "running", null, android.os.SystemClock.elapsedRealtime() - startedAt, 0.0, 0, 0, 0)
                val mime = when (outcome.ext.lowercase()) {
                    "mp4", "m4v" -> "video/mp4"; "webm" -> "video/webm"; "mkv" -> "video/x-matroska"
                    "mp3" -> "audio/mpeg"; "m4a" -> "audio/mp4"; "opus", "ogg" -> "audio/ogg"; "wav" -> "audio/wav"
                    else -> "application/octet-stream"
                }
                val ext = outcome.ext.ifBlank { "bin" }
                savedTo = PublicFiles.saveToDownloads(ctx, outcome.file, "${req.title}.$ext", mime)
                metrics.put("savedTo", savedTo)
            }
        } else {
            val rawUri = req.uri ?: error("Нет файла")
            val parsed = Uri.parse(rawUri)
            inputArg = if (parsed.scheme == "content") parsed.toString() else parsed.path ?: rawUri
        }
        if (cancelled()) throw CancellationException("Отменено")
        val pcmFile = File(workDir, "audio.pcm")
        emit("Извлечение звука", null, "", "running", null, android.os.SystemClock.elapsedRealtime() - startedAt, 0.0, 0, 0, 0)
        var extract: AudioExtractor.Extracted
        if (req.source == "LINK") {
            extract = AudioExtractor.extractPcm(ctx, inputArg, pcmFile, cancelled)
        } else {
            val parsed = Uri.parse(inputArg)
            // Копируем исходник в рабочий каталог: FFmpegKit на Android не открывает content:// и /proc/self/fd напрямую,
            // а для file:// путь может быть недоступен из-за scoped storage. Оригинал пользователя не изменяется.
            val ext = req.sourceName.substringAfterLast('.', "").lowercase()
                .takeIf { it.length in 1..8 && it.all { c -> c.isLetterOrDigit() } } ?: "bin"
            val local = File(workDir, "input.$ext")
            if (parsed.scheme == "content") {
                val stream = ctx.contentResolver.openInputStream(parsed) ?: throw MediaException("Не удалось открыть выбранный файл")
                stream.use { src -> local.outputStream().use { dst -> copyWithCancel(src, dst, cancelled) } }
            } else {
                java.io.FileInputStream(inputArg).use { src -> local.outputStream().use { dst -> copyWithCancel(src, dst, cancelled) } }
            }
            if (cancelled()) throw CancellationException("Отменено")
            extract = AudioExtractor.extractPcm(ctx, local.absolutePath, pcmFile, cancelled)
        }
        extractMs = extract.elapsedMs
        metrics.put("extractMs", extractMs).put("pcmBytes", extract.pcmBytes)
        PcmFile(pcmFile).use { pcm ->
            if (pcm.totalSamples <= 0) throw MediaException("В файле нет звука")
            val durationMs = pcm.durationMs
            TranscriptStore.setDuration(ctx, transcriptId, durationMs)
            AppLog.event(ctx, "I", "audio_ready", "durationMs=$durationMs pcmBytes=${extract.pcmBytes} extractMs=$extractMs")
            val installBegan = android.os.SystemClock.elapsedRealtime()
            emit("Подготовка модели", null, "", "running", null, android.os.SystemClock.elapsedRealtime() - startedAt, 0.0, 0, 0, 0)
            ModelInstaller.install(ctx, { p ->
                emit("Установка модели", p, "${(p * 100).toInt()}%", "running", null, android.os.SystemClock.elapsedRealtime() - startedAt, 0.0, 0, 0, 0)
            }, cancelled)
            val installMs = android.os.SystemClock.elapsedRealtime() - installBegan
            var tuneMs = 0L
            if (CpuTuning.selected(ctx) == null) {
                val tuneBegan = android.os.SystemClock.elapsedRealtime()
                CpuTuning.prepare(ctx, cancelled) { status ->
                    emit("Настройка CPU", null, status, "running", null, android.os.SystemClock.elapsedRealtime() - startedAt, 0.0, 0, 0, 0)
                }
                tuneMs = android.os.SystemClock.elapsedRealtime() - tuneBegan
            }
            val threads = CpuTuning.selected(ctx) ?: minOf(4, CpuTuning.cores())
            val mode = AppPrefs.segmentation(ctx)
            if (cancelled()) throw CancellationException("Отменено")
            AppLog.event(ctx, "I", "asr_start", "mode=${mode.name} threads=$threads durationMs=$durationMs")
            emit("Загрузка модели", null, "GigaAM-v4 · $threads потоков", "running", null, android.os.SystemClock.elapsedRealtime() - startedAt, 0.0, 0, 0, 0)
            val recognizer = Recognizer(ModelInstaller.target(ctx).absolutePath, ModelInstaller.vocabulary(ctx), threads, noOpt = true)
            var vad: GigaamVad? = null
            var transcriber: BatchTranscriber? = null
            try {
                if (cancelled()) throw CancellationException("Отменено")
                if (mode == SegmentationMode.VAD) vad = GigaamVad(Storage.ensureVadInstalled(ctx).absolutePath, minOf(2, threads))
                val activeTr = BatchTranscriber(recognizer, vad, threads)
                transcriber = activeTr
                activeTr.use { active ->
                    var lastProgressLogMs = -1L
                    val outcome: AsrOutcome = active.transcribe(pcm, mode, cancelled) { processed, total, stage ->
                        val ratio = if (total > 0) (processed.toFloat() / total).coerceIn(0f, 1f) else 0f
                        val speed = if (processed > 0) processed.toDouble() / (android.os.SystemClock.elapsedRealtime() - startedAt - extractMs - installMs - tuneMs).coerceAtLeast(1) else 0.0
                        val detail = "${Storage.formatDuration(processed)} / ${Storage.formatDuration(total)}" + if (speed > 0) " · ${"%.1f".format(speed)}×" else ""
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (lastProgressLogMs < 0 || now - lastProgressLogMs >= 30_000) {
                            lastProgressLogMs = now
                            AppLog.event(ctx, "I", "asr_progress", "processedMs=$processed totalMs=$total pct=${(ratio * 100).toInt()} speedX=${"%.1f".format(speed)} stage=${stage.take(24)}")
                        }
                        emit(stage, ratio, detail, "running", null, android.os.SystemClock.elapsedRealtime() - startedAt, 0.0, 0, 0, 0)
                    }
                    emit("Сохранение результата", 1f, "", "running", null, android.os.SystemClock.elapsedRealtime() - startedAt, 0.0, 0, 0, 0)
                    val formatted = BatchTranscriber.formatParagraphs(outcome.words)
                    val totalMs = android.os.SystemClock.elapsedRealtime() - startedAt
                    metrics.put("asrModel", "GigaAM-v4 CTC E2E INT8")
                    metrics.put("segmentation", outcome.mode.name)
                    metrics.put("threads", outcome.threadCount)
                    metrics.put("durationMs", outcome.durationMs)
                    metrics.put("asrMs", outcome.asrMs)
                    metrics.put("vadMs", outcome.vadMs)
                    metrics.put("rtf", outcome.asrMs.toDouble() / outcome.durationMs.coerceAtLeast(1))
                    metrics.put("speedX", outcome.durationMs.toDouble() / outcome.asrMs.coerceAtLeast(1))
                    metrics.put("segmentsOrWindows", outcome.windowCount)
                    metrics.put("speechMs", outcome.speechMs)
                    metrics.put("words", outcome.words.size)
                    metrics.put("modelInstallMs", installMs)
                    metrics.put("cpuTuneMs", tuneMs)
                    metrics.put("totalMs", totalMs)
                    metrics.put("availMemBeforeMb", availBefore)
                    metrics.put("availMemAfterMb", availMemMb(ctx))
                    val soc = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) android.os.Build.SOC_MODEL else android.os.Build.HARDWARE
                    metrics.put("processor", soc.ifBlank { android.os.Build.HARDWARE })
                    TranscriptStore.saveResult(
                        ctx, transcriptId, outcome, formatted, req.title,
                        if (req.source == "LINK") req.url else null, metrics
                    )
                    AppLog.event(ctx, "I", "asr_done", "mode=${outcome.mode.name} durationMs=${outcome.durationMs} asrMs=${outcome.asrMs} speedX=${"%.1f".format(metrics.optDouble("speedX", 0.0))} segments=${outcome.windowCount} words=${outcome.words.size} savedToDownloads=${savedTo != null}")
                    emit("Готово", 1f, "Расшифровка сохранена", "done", null, totalMs, 0.0, 0, 0, 0)
                }
            } finally {
                runCatching { transcriber?.close() }
                if (transcriber == null) runCatching { vad?.close() }
                runCatching { recognizer.close() }
            }
        }
    }

    private fun copyWithCancel(src: java.io.InputStream, dst: java.io.OutputStream, cancelled: () -> Boolean) {
        val buf = ByteArray(1 shl 16)
        while (true) {
            if (cancelled()) throw CancellationException("Отменено")
            val n = src.read(buf)
            if (n < 0) break
            dst.write(buf, 0, n)
        }
    }

    private fun runFormat(
        ctx: Context, req: JobRequest, transcriptId: String, workDir: File,
        cancelled: () -> Boolean,
        emit: (String, Float?, String, String, String?, Long, Double, Int, Int, Int, String, Boolean) -> Unit,
        startedAt: Long,
        jobId: String,
    ) {
        val t = TranscriptStore.get(ctx, transcriptId) ?: throw MediaException("Расшифровка не найдена")
        val sourceText = t.formattedText.ifBlank { t.originalText }
        if (sourceText.isBlank()) throw MediaException("В расшифровке нет текста")
        if (req.restart) TranscriptStore.clearAiPartial(ctx, transcriptId)
        TranscriptStore.updateStatus(ctx, transcriptId, "formatting")
        val modelDef = LlmModel.active(ctx)
        AppLog.event(ctx, "I", "llm_start", "model=${modelDef.key} chars=${sourceText.length} chunks=${LlmFormatter.chunkText(sourceText, modelDef.chunkMaxChars).size} promptVersion=${LlmFormatter.PROMPT_VERSION} backend=${AppPrefs.llmBackend(ctx)} mtp=${AppPrefs.llmMtp(ctx) && modelDef.key == LlmModel.GEMMA.key} threads=${AppPrefs.llmThreads(ctx)}")
        bump()
        try {
            val result = LlmFormatter.format(
                ctx = ctx,
                transcriptId = transcriptId,
                originalText = sourceText,
                title = t.title,
                onProgress = { p ->
                    val progress = if (p.chunks > 0) p.chunkIndex.toFloat() / p.chunks else null
                    val detail = buildString {
                        append(p.detail)
                        if (p.tokensPerSec > 0) append(" · ${"%.1f".format(p.tokensPerSec)} ток/с" + if (p.exactSpeed) "" else " (оценка)")
                    }.trim()
                    emit(p.stage, progress, detail, "running", null, p.elapsedMs, p.tokensPerSec, p.generatedChars, p.chunkIndex, p.chunks, p.liveText, p.exactSpeed)
                },
                onChunkSaved = { done, total, combined ->
                    TranscriptStore.saveAiProgress(ctx, transcriptId, done, total, combined)
                    bump()
                },
                cancelled = cancelled,
            )
            val totalChunks = result.metrics.optInt("chunks", 1)
            TranscriptStore.saveAi(ctx, transcriptId, result.text, LlmModel.active(ctx).modelId, done = totalChunks, total = totalChunks)
            TranscriptStore.putMetric(ctx, transcriptId, "ai", result.metrics)
            TranscriptStore.updateStatus(ctx, transcriptId, "done")
            emit("Готово", 1f, "Текст оформлен · оригинал сохранён", "done", null, android.os.SystemClock.elapsedRealtime() - startedAt, result.metrics.optDouble("avgTokensPerSec", 0.0), result.text.length, totalChunks, totalChunks, result.text, true)
        } catch (e: Throwable) {
            TranscriptStore.updateStatus(ctx, transcriptId, "done")
            throw e
        }
    }

    private fun humanError(e: Throwable): String {
        val msg = e.message ?: ""
        val safe = msg.contains("ГБ", true) || msg.contains("свободного места", true) || msg.contains("памят", true) ||
            msg.contains("Не удалось создать каталог", true) || msg.contains("Повреждён", true) || msg.contains("Некорректный", true) ||
            msg.contains("Модель", true) || msg.contains("модель", true)
        return when {
            e is OutOfMemoryError -> "Не хватило памяти. Закройте другие приложения и повторите"
            msg.contains("ENOSPC", true) || msg.contains("no space", true) -> "Недостаточно свободного места"
            safe -> msg.take(160)
            else -> "Не удалось обработать запись (${e.javaClass.simpleName})"
        }
    }
}
