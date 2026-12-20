@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package pro.netcraze.stenograf

import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Composable
fun LinkDialog(
    ctx: Context, initialUrl: String?, autoProbe: Boolean,
    onDismiss: () -> Unit,
    onStart: (LinkInfo, String, String, String) -> Unit,
) {
    var url by remember { mutableStateOf(initialUrl ?: "") }
    var probing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var info by remember { mutableStateOf<LinkInfo?>(null) }
    var probeFailed by remember { mutableStateOf(false) }
    var action by remember { mutableStateOf("TRANSCRIBE") }
    var videoIdx by remember { mutableIntStateOf(0) }
    var audioIdx by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val appCtx = ctx.applicationContext
    val maxDialogHeight = (LocalConfiguration.current.screenHeightDp.dp - 32.dp).coerceAtLeast(240.dp)

    val probe: () -> Unit = {
        val clean = url.trim()
        if (!clean.startsWith("http://") && !clean.startsWith("https://")) {
            probeFailed = false
            error = "Вставьте ссылку, начинающуюся с http:// или https://"
        } else {
            probing = true; error = null; info = null; probeFailed = false
            scope.launch {
                val result = withContext(Dispatchers.IO) { runCatching { YtDlpManager.probe(appCtx, clean) } }
                probing = false
                result.onSuccess {
                    probeFailed = false
                    info = it; videoIdx = 0; audioIdx = 0
                    if (it.video.isEmpty()) action = if (action == "SAVE_VIDEO") "TRANSCRIBE" else action
                }.onFailure {
                    probeFailed = true
                    error = it.message ?: "Не удалось проверить ссылку"
                }
            }
        }
    }
    LaunchedEffect(initialUrl) {
        if (autoProbe && !initialUrl.isNullOrBlank()) { url = initialUrl; probe() }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 3.dp,
            modifier = Modifier.fillMaxWidth().padding(16.dp).heightIn(max = maxDialogHeight),
        ) {
            Column(Modifier.padding(20.dp).verticalScroll(rememberScrollState())) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Ссылка на видео", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    IconButton(onClick = onDismiss) { Icon(painterResource(R.drawable.ic_close), "Закрыть") }
                }
                Text("Одно видео: YouTube, VK и другие сайты, которые поддерживает yt-dlp. Плейлисты не обрабатываются.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = url,
                    onValueChange = {
                        url = it
                        info = null; error = null; probeFailed = false
                        action = "TRANSCRIBE"; videoIdx = 0; audioIdx = 0
                    },
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("Ссылка") }, placeholder = { Text("https://…") },
                    shape = RoundedCornerShape(12.dp), enabled = !probing,
                )
                Spacer(Modifier.height(10.dp))
                if (probing) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
                        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text("Получаем информацию о видео…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else if (info == null) {
                    Button(onClick = probe, enabled = url.isNotBlank(), modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                        Text(if (probeFailed) "Повторить" else "Проверить ссылку")
                    }
                }
                if (error != null) {
                    Spacer(Modifier.height(8.dp))
                    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.error.copy(alpha = 0.1f), modifier = Modifier.fillMaxWidth()) {
                        Text(error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(12.dp))
                    }
                }
                val link = info
                if (link != null && !probing) {
                    Spacer(Modifier.height(12.dp))
                    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp)) {
                            Text(link.title, style = MaterialTheme.typography.titleMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                            Spacer(Modifier.height(4.dp))
                            Text(
                                buildString {
                                    if (link.uploader.isNotBlank()) append(link.uploader).append(" · ")
                                    if (link.durationMs > 0) append(Storage.formatDuration(link.durationMs)).append(" · ")
                                    append(link.extractor.ifBlank { "видео" })
                                },
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Text("Что сделать", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = action == "TRANSCRIBE", onClick = { action = "TRANSCRIBE" }, label = { Text("Расшифровать") })
                        FilterChip(selected = action == "SAVE_VIDEO", onClick = { if (link.video.isNotEmpty()) action = "SAVE_VIDEO" }, enabled = link.video.isNotEmpty(), label = { Text("Видео") })
                        FilterChip(selected = action == "SAVE_AUDIO", onClick = { action = "SAVE_AUDIO" }, label = { Text("Аудио") })
                    }
                    Spacer(Modifier.height(8.dp))
                    when (action) {
                        "TRANSCRIBE" -> Text(
                            "Скачается только аудиодорожка во временную папку. После расшифровки она автоматически удаляется. Подойдёт лучшее доступное аудио.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        "SAVE_VIDEO" -> {
                            if (link.video.isEmpty()) {
                                Text("Для этого видео нет готовых видеоформатов одним файлом. Выберите «Аудио» или «Расшифровать».", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            } else {
                                Text("Качество видео (сохранится в «Загрузки/Stenograf» и будет расшифровано):", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                link.video.forEachIndexed { index, choice ->
                                    Row(Modifier.fillMaxWidth().clickable { videoIdx = index }.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                                        RadioButton(selected = videoIdx == index, onClick = { videoIdx = index })
                                        Text(choice.label, style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                            }
                        }
                        "SAVE_AUDIO" -> {
                            Text("Формат аудио (сохранится в «Загрузки/Stenograf» и будет расшифровано):", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            link.audio.forEachIndexed { index, choice ->
                                Row(Modifier.fillMaxWidth().clickable { audioIdx = index }.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                                    RadioButton(selected = audioIdx == index, onClick = { audioIdx = index })
                                    Text(choice.label, style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    val canStart = when (action) {
                        "SAVE_VIDEO" -> link.video.isNotEmpty()
                        "SAVE_AUDIO" -> link.audio.isNotEmpty()
                        else -> true
                    }
                    Button(
                        onClick = {
                            when (action) {
                                "SAVE_VIDEO" -> {
                                    val v = link.video.getOrNull(videoIdx) ?: return@Button
                                    onStart(link, "SAVE_VIDEO", v.formatId, v.ext)
                                }
                                "SAVE_AUDIO" -> {
                                    val a = link.audio.getOrNull(audioIdx) ?: return@Button
                                    onStart(link, "SAVE_AUDIO", a.formatId, a.ext)
                                }
                                else -> {
                                    val a = link.audio.firstOrNull() ?: AudioChoice("Лучшее аудио", "bestaudio/best", "m4a")
                                    onStart(link, "TRANSCRIBE", a.formatId, a.ext)
                                }
                            }
                        },
                        enabled = canStart, modifier = Modifier.fillMaxWidth().height(48.dp), shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(
                            when (action) {
                                "SAVE_VIDEO" -> "Скачать видео и расшифровать"
                                "SAVE_AUDIO" -> "Скачать аудио и расшифровать"
                                else -> "Расшифровать"
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun LlmProgressCard(job: JobState, onCancel: () -> Unit) {
    SoftCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_sparkle), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(8.dp))
            Text("Оформление · Gemma 4 E2B", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        Text(job.stage, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(8.dp))
        if (job.progress != null) LinearProgressIndicator(progress = { job.progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
        else LinearProgressIndicator(Modifier.fillMaxWidth())
        Spacer(Modifier.height(10.dp))
        DetailPair("Прошло", "${"%.0f".format(job.elapsedMs / 1000.0)} с")
        if (job.chunks > 0) DetailPair("Фрагмент", "${job.chunkIndex.coerceAtLeast(1)} из ${job.chunks}")
        if (job.generatedChars > 0) DetailPair("Готово текста", "${job.generatedChars} символов")
        if (job.tokensPerSec > 0) DetailPair("Скорость", "${"%.1f".format(job.tokensPerSec)} ток/с" + if (job.exactSpeed) "" else " (оценка)")
        if (job.detail.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(job.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(10.dp))
        OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) { Text("Отменить оформление") }
    }
}

@Composable
private fun DetailPair(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(150.dp))
        Text(value, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
    }
}

@Composable
fun TranscriptScreen(
    activity: MainActivity, transcriptId: String, dataVersion: Long, job: JobState?,
    onBack: () -> Unit, onDeleted: () -> Unit, onOpenSettings: () -> Unit,
) {
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var transcript by remember { mutableStateOf<Transcript?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var tab by rememberSaveable(transcriptId) { mutableIntStateOf(0) }
    var showExport by remember { mutableStateOf(false) }
    var exportKind by remember { mutableStateOf(ExportKind.TEXT_MD) }
    var pendingContent by remember { mutableStateOf<ExportContent?>(null) }
    var showDelete by remember { mutableStateOf(false) }
    var showEditTitle by remember { mutableStateOf(false) }
    var titleDraft by remember { mutableStateOf("") }
    var showDetails by remember { mutableStateOf(false) }
    var showTimecodes by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var confirmRestart by remember { mutableStateOf(false) }

    LaunchedEffect(transcriptId, dataVersion) {
        val loadedTranscript = withContext(Dispatchers.IO) { runCatching { TranscriptStore.get(ctx, transcriptId) }.getOrNull() }
        transcript = loadedTranscript
        loaded = true
    }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val content = pendingContent
        pendingContent = null
        if (result.resultCode == android.app.Activity.RESULT_OK && result.data?.data != null && content != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) { Exporter.writeToUri(ctx, result.data!!.data!!, content) }
                toast(ctx, if (ok) "Файл сохранён" else "Не удалось сохранить файл")
            }
        }
    }
    val llmInstalled = remember(dataVersion) { LlmModel.isInstalled(ctx) }
    val t = transcript
    val maxDialogHeight = (LocalConfiguration.current.screenHeightDp.dp - 32.dp).coerceAtLeast(240.dp)
    val activeHere = job != null && job.transcriptId == transcriptId
    val formatting = activeHere && job?.kind == "format" && job.status == "running"
    val formatFailed = activeHere && job?.kind == "format" && job.status == "error"
    val formatCancelled = activeHere && job?.kind == "format" && job.status == "cancelled"
    val formatStopped = formatFailed || formatCancelled
    val asrActive = activeHere && job?.kind == "asr" && job.status == "running"
    val liveText = if (formatting) job?.liveText.orEmpty() else ""
    val hasAi = !t?.aiText.isNullOrBlank()
    val showProcessed = hasAi || formatting
    val processedText = if (formatting && liveText.isNotBlank()) liveText else t?.aiText.orEmpty()
    val originalText = t?.let { Exporter.displayOriginal(it) }.orEmpty()
    val copyAvailable = if (tab == 1 || !showProcessed) originalText.isNotBlank() else processedText.isNotBlank()
    val showStaticStatus = t != null && when (t.status) {
        "error", "cancelled" -> true
        "queued", "processing" -> !asrActive
        else -> false
    }

    fun copyVisible() {
        if (t == null) return
        val text = if (tab == 1 || !showProcessed) originalText else processedText
        if (text.isBlank()) {
            toast(ctx, if (formatting && tab == 0) "Черновик ещё не готов" else "Текст пока пуст")
            return
        }
        clipboard.setText(AnnotatedString(text))
        toast(ctx, "Текст скопирован")
    }

    fun shareContent(content: ExportContent) {
        scope.launch {
            val intent = withContext(Dispatchers.IO) { runCatching { Exporter.shareIntent(ctx.applicationContext, content) }.getOrNull() }
            if (intent == null) toast(ctx, "Не удалось подготовить файл")
            else runCatching { ctx.startActivity(Intent.createChooser(intent, "Поделиться")) }.onFailure { toast(ctx, "Нет приложения для отправки") }
        }
    }

    fun shareDefault() {
        val cur = t ?: return
        val kind = if (showProcessed && tab == 1) ExportKind.ORIGINAL_MD else ExportKind.TEXT_MD
        shareContent(Exporter.build(cur, kind))
    }

    fun startFormat(restart: Boolean) {
        val cur = t ?: return
        tab = 0
        Processor.submitFormat(ctx, cur.id, restart)
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            AppTopBar(
                title = t?.title ?: "Расшифровка",
                subtitle = t?.let { "${formatDate(it.createdAt)} · ${Storage.formatDuration(it.durationMs)}" },
                onBack = onBack,
                actions = {
                    if (t != null) {
                        IconButton(onClick = { copyVisible() }, enabled = copyAvailable) {
                            Icon(painterResource(R.drawable.ic_copy), "Копировать")
                        }
                        IconButton(onClick = { exportKind = ExportKind.TEXT_MD; showExport = true }, enabled = originalText.isNotBlank()) {
                            Icon(painterResource(R.drawable.ic_share), "Экспорт")
                        }
                        Box {
                            IconButton(onClick = { menuOpen = true }) { Icon(painterResource(R.drawable.ic_more), "Ещё") }
                            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                DropdownMenuItem(text = { Text("Переименовать") }, onClick = {
                                    menuOpen = false; titleDraft = t.title; showEditTitle = true
                                })
                                DropdownMenuItem(text = { Text("Поделиться") }, onClick = { menuOpen = false; shareDefault() })
                                DropdownMenuItem(
                                    text = { Text("Удалить", color = MaterialTheme.colorScheme.error) },
                                    enabled = !(activeHere && job?.status == "running"),
                                    onClick = { menuOpen = false; showDelete = true },
                                )
                            }
                        }
                    }
                },
            )
        },
    ) { padding ->
        if (!loaded) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return@Scaffold
        }
        if (t == null) {
            Column(Modifier.fillMaxSize().padding(padding).padding(20.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Расшифровка не найдена", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(10.dp))
                Button(onClick = onBack) { Text("Назад") }
            }
            return@Scaffold
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (asrActive && job != null) {
                item { JobCard(job = job, onCancel = { Processor.requestCancel() }, onDismiss = { Processor.dismissState() }, onOpen = {}) }
            }
            if (formatting && job != null) {
                item { LlmProgressCard(job = job, onCancel = { Processor.requestCancel() }) }
            }
            if (formatStopped && job != null) {
                item {
                    SoftCard {
                        val isErr = job.status == "error"
                        Text(
                            if (isErr) "Оформление не удалось" else "Оформление остановлено",
                            style = MaterialTheme.typography.titleMedium,
                            color = if (isErr) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(job.message ?: if (isErr) "Модель не смогла оформить текст. Оригинал не изменён." else "Оформление отменено.", style = MaterialTheme.typography.bodyMedium)
                        if (t.aiState == "partial" && t.aiText != null) {
                            Spacer(Modifier.height(6.dp))
                            if (t.aiTotal > 0) Text("Сохранено фрагментов: ${t.aiDone} из ${t.aiTotal}." + if (t.aiRebuilding) " Прежний оформленный текст сохранён." else " Оригинал не изменён.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            else Text("Сохранён черновик оформленного текста." + if (t.aiRebuilding) " Прежний оформленный текст сохранён." else " Оригинал не изменён.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.height(10.dp))
                            if (llmInstalled) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (t.aiTotal > 0 && t.aiDone < t.aiTotal) {
                                        Button(onClick = { startFormat(false) }, enabled = !Processor.busy, modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp)) {
                                            Text("Продолжить")
                                        }
                                    }
                                    OutlinedButton(onClick = { confirmRestart = true }, enabled = !Processor.busy, modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp)) {
                                        Text("Начать заново")
                                    }
                                }
                            } else {
                                OutlinedButton(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) {
                                    Icon(painterResource(R.drawable.ic_download), null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Установить Gemma 4 E2B (2.48 ГБ)")
                                }
                            }
                        } else if (llmInstalled) {
                            Spacer(Modifier.height(10.dp))
                            Button(onClick = { startFormat(false) }, enabled = !Processor.busy, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                                Text(if (Processor.busy) "Идёт другая задача…" else "Повторить оформление")
                            }
                        } else {
                            Spacer(Modifier.height(10.dp))
                            OutlinedButton(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) {
                                Icon(painterResource(R.drawable.ic_download), null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Установить Gemma 4 E2B (2.48 ГБ)")
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        TextButton(onClick = { Processor.dismissState() }) { Text("Скрыть") }
                    }
                }
            }
            if (showStaticStatus) {
                item {
                    SoftCard {
                        Text(
                            when (t.status) {
                                "error" -> "Расшифровка не завершена"
                                "cancelled" -> "Расшифровка отменена"
                                "queued" -> "В очереди на обработку"
                                else -> "Идёт обработка…"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            color = if (t.status == "error") MaterialTheme.colorScheme.error else if (t.status == "cancelled") MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.primary,
                        )
                        if (!t.error.isNullOrBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(t.error, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                        }
                        if (t.status == "cancelled") {
                            Spacer(Modifier.height(4.dp))
                            Text("Обработка остановлена. Запись не расшифрована — удалите её и добавьте файл заново.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (t.status == "processing" && !asrActive) {
                            Spacer(Modifier.height(4.dp))
                            Text("Если обработка прервалась, удалите запись и добавьте файл заново.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            if (!formatting && !formatStopped && originalText.isNotBlank()) {
                item {
                    if (t.aiState == "partial" && hasAi) {
                        SoftCard {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                StatusPill("Оформлено частично" + if (t.aiTotal > 0) " · ${t.aiDone} из ${t.aiTotal}" else "", MaterialTheme.colorScheme.primary)
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(
                                if (t.aiRebuilding) "Показан прежний оформленный текст. Новая версия собрана на ${t.aiDone} из ${t.aiTotal} фрагментов — её можно продолжить или начать заново. Оригинал не изменится."
                                else "Готовые фрагменты сохранены. Можно продолжить с места остановки или начать заново — оригинал не изменится.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(10.dp))
                            if (llmInstalled) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (t.aiTotal > 0 && t.aiDone < t.aiTotal) {
                                        Button(onClick = { startFormat(false) }, enabled = !Processor.busy, modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp)) {
                                            Text("Продолжить")
                                        }
                                    }
                                    OutlinedButton(onClick = { confirmRestart = true }, enabled = !Processor.busy, modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp)) {
                                        Text("Начать заново")
                                    }
                                }
                            } else {
                                OutlinedButton(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) {
                                    Icon(painterResource(R.drawable.ic_download), null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Установить Gemma 4 E2B (2.48 ГБ)")
                                }
                            }
                        }
                    } else if (t.aiState == "done" && hasAi) {
                        SoftCard {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                StatusPill("Оформлено · Gemma 4 E2B", MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.weight(1f))
                                TextButton(
                                    onClick = { if (llmInstalled) confirmRestart = true else onOpenSettings() },
                                    enabled = !Processor.busy || !llmInstalled,
                                ) { Text(if (llmInstalled) "Оформить заново" else "Установить Gemma") }
                            }
                        }
                    } else {
                        SoftCard {
                            Text("Оформление текста", style = MaterialTheme.typography.titleMedium)
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "Gemma 4 E2B уберёт оговорки и повторы, добавит абзацы, заголовки и списки. Оригинал не изменится. Скорость — несколько токенов в секунду, длинная запись обрабатывается по фрагментам с сохранением.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(10.dp))
                            if (llmInstalled) {
                                Button(
                                    onClick = { startFormat(false) },
                                    enabled = !Processor.busy,
                                    modifier = Modifier.fillMaxWidth().height(48.dp), shape = RoundedCornerShape(12.dp),
                                ) {
                                    Icon(painterResource(R.drawable.ic_sparkle), null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                                    Text(if (Processor.busy) "Идёт другая задача…" else "Оформить · Gemma 4 E2B")
                                }
                            } else {
                                OutlinedButton(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth().height(48.dp), shape = RoundedCornerShape(12.dp)) {
                                    Icon(painterResource(R.drawable.ic_download), null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Установить Gemma 4 E2B (2.48 ГБ)")
                                }
                            }
                        }
                    }
                }
            }
            if (originalText.isNotBlank()) {
                item {
                    SoftCard(Modifier.clip(RoundedCornerShape(16.dp)).clickable { showDetails = !showDetails }) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(painterResource(R.drawable.ic_log), null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.width(8.dp))
                            Text("Подробности обработки", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                            Icon(painterResource(if (showDetails) R.drawable.ic_expand else R.drawable.ic_chevron), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (showDetails) {
                            Spacer(Modifier.height(10.dp))
                            val rows = metricRows(t)
                            if (rows.isEmpty()) Text("Метрик пока нет", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            rows.forEach { (label, value) -> DetailPair(label, value) }
                        }
                    }
                }
                if (t.segments.isNotEmpty()) {
                    item {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { showTimecodes = true }) {
                                Icon(painterResource(R.drawable.ic_clock), null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Таймкоды · ${t.segments.size}")
                            }
                        }
                    }
                }
                if (showProcessed) {
                    item {
                        TabRow(selectedTabIndex = tab, containerColor = MaterialTheme.colorScheme.background) {
                            Tab(
                                selected = tab == 0,
                                onClick = { tab = 0 },
                                text = {
                                    Text(
                                        when {
                                            formatting -> "Обработанный · идёт"
                                            t.aiRebuilding -> "Обработанный · пересборка"
                                            t.aiState == "partial" -> "Обработанный · частично"
                                            else -> "Обработанный"
                                        },
                                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    )
                                },
                            )
                            Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Оригинал") })
                        }
                    }
                    if (tab == 0) {
                        item {
                            Text(
                                when {
                                    formatting -> "Черновик обновляется по мере генерации. Оригинал не изменяется; готовые фрагменты сохраняются."
                                    t.aiRebuilding -> "Показан прежний оформленный текст. Он заменится новым после завершения пересборки; оригинал не изменён."
                                    t.aiState == "partial" -> "Сохранена часть оформленного текста. Продолжить можно кнопкой сверху. Оригинал не изменён."
                                    else -> "Оригинал GigaAM сохранён без изменений во вкладке «Оригинал». Модель исправляет распознавание и оформляет текст, сохраняя смысл."
                                },
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        item {
                            val body = LlmFormatter.cleanOutput(processedText)
                            if (body.isBlank()) {
                                Text(
                                    if (formatting) "Текст появится после первого фрагмента…" else "Обработанный текст пока пуст",
                                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                SelectionContainer {
                                    Text(
                                        markdownText(body),
                                        style = MaterialTheme.typography.bodyLarge,
                                        lineHeight = 26.sp,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }
                    } else {
                        item {
                            SelectionContainer {
                                Text(originalText, style = MaterialTheme.typography.bodyLarge, lineHeight = 26.sp, modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                } else {
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            StatusPill("Оригинал · GigaAM-v4", MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    item {
                        SelectionContainer {
                            Text(originalText, style = MaterialTheme.typography.bodyLarge, lineHeight = 26.sp, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
    }

    if (showTimecodes && t != null && t.segments.isNotEmpty()) {
        Dialog(onDismissRequest = { showTimecodes = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surface, tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth().padding(16.dp).heightIn(max = maxDialogHeight)) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Таймкоды · ${t.segments.size}", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                        IconButton(onClick = { showTimecodes = false }) { Icon(painterResource(R.drawable.ic_close), "Закрыть") }
                    }
                    Spacer(Modifier.height(8.dp))
                    LazyColumn(Modifier.heightIn(max = (maxDialogHeight - 88.dp).coerceAtLeast(160.dp))) {
                        items(t.segments) { seg ->
                            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                                Text(
                                    "${Storage.formatDuration(seg.startMs)} – ${Storage.formatDuration(seg.endMs)}",
                                    fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.width(116.dp).padding(top = 2.dp),
                                )
                                SelectionContainer(Modifier.weight(1f)) {
                                    Text(seg.text, style = MaterialTheme.typography.bodyMedium, lineHeight = 20.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmRestart && t != null) {
        AlertDialog(
            onDismissRequest = { confirmRestart = false },
            title = { Text("Начать оформление заново?") },
            text = {
                Text(
                    if (t.aiState == "done" && !t.aiRebuilding) "Оформленный текст будет сгенерирован заново и заменён только после успешного завершения. Оригинал расшифровки не изменится."
                    else "Сохранённые фрагменты оформленного текста будут удалены и сгенерированы заново. Оригинал расшифровки не изменится."
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmRestart = false; startFormat(true) }) { Text("Начать заново", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmRestart = false }) { Text("Отмена") } },
        )
    }

    if (showExport && t != null) {
        val kinds = ExportKind.entries.filter { it != ExportKind.SRT || t.segments.isNotEmpty() }
        val hasProcessed = !t.aiText.isNullOrBlank()
        AlertDialog(
            onDismissRequest = { showExport = false },
            title = { Text("Экспорт") },
            text = {
                Column {
                    kinds.forEach { kind ->
                        val label = when (kind) {
                            ExportKind.TEXT_MD -> if (t.aiState != "none" && hasProcessed) "Обработанный · Markdown" else "Текст · Markdown"
                            ExportKind.TEXT_TXT -> if (t.aiState != "none" && hasProcessed) "Обработанный · TXT" else "Текст · TXT"
                            else -> kind.label
                        }
                        val desc = when (kind) {
                            ExportKind.TEXT_MD, ExportKind.TEXT_TXT -> when {
                                t.aiState == "partial" -> "Обработанный текст, сохранено ${t.aiDone} из ${t.aiTotal} фрагментов"
                                t.aiState == "done" && hasProcessed -> if (kind == ExportKind.TEXT_TXT) "Обработанный текст без Markdown-разметки" else "Обработанный текст с заголовками и списками"
                                kind == ExportKind.TEXT_TXT -> "Текст GigaAM с абзацами по паузам, без разметки"
                                else -> "Текст GigaAM с абзацами по паузам и заголовком"
                            }
                            ExportKind.ORIGINAL_MD, ExportKind.ORIGINAL_TXT -> "Оригинал GigaAM с абзацами по паузам, без обработки"
                            else -> ""
                        }
                        Row(Modifier.fillMaxWidth().clickable { exportKind = kind }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = exportKind == kind, onClick = { exportKind = kind })
                            Column {
                                Text(label, style = MaterialTheme.typography.bodyMedium)
                                if (desc.isNotBlank()) Text(desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("Файл: ${Exporter.build(t, exportKind).fileName}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val content = Exporter.build(t, exportKind)
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = content.mime
                        putExtra(Intent.EXTRA_TITLE, content.fileName)
                    }
                    pendingContent = content
                    showExport = false
                    exportLauncher.launch(intent)
                }) { Text("Сохранить файл") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        showExport = false
                        shareContent(Exporter.build(t, exportKind))
                    }) { Text("Поделиться") }
                    TextButton(onClick = { showExport = false }) { Text("Отмена") }
                }
            },
        )
    }

    if (showDelete && t != null) {
        AlertDialog(
            onDismissRequest = { showDelete = false },
            title = { Text("Удалить расшифровку?") },
            text = { Text("Текст, оформленный вариант и таймкоды будут удалены. Действие необратимо.") },
            confirmButton = {
                TextButton(onClick = {
                    showDelete = false
                    scope.launch {
                        withContext(Dispatchers.IO) { TranscriptStore.delete(ctx, t.id); AppLog.event(ctx, "I", "transcript_deleted") }
                        onDeleted()
                    }
                }) { Text("Удалить", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { showDelete = false }) { Text("Отмена") } },
        )
    }

    if (showEditTitle && t != null) {
        AlertDialog(
            onDismissRequest = { showEditTitle = false },
            title = { Text("Название") },
            text = { OutlinedTextField(value = titleDraft, onValueChange = { titleDraft = it }, singleLine = true, modifier = Modifier.fillMaxWidth()) },
            confirmButton = {
                TextButton(onClick = {
                    val newTitle = titleDraft.trim().take(160)
                    showEditTitle = false
                    if (newTitle.isNotBlank() && newTitle != t.title) {
                        scope.launch {
                            withContext(Dispatchers.IO) { TranscriptStore.updateTitle(ctx, t.id, newTitle) }
                            Processor.bump(); toast(ctx, "Название изменено")
                        }
                    }
                }) { Text("Сохранить") }
            },
            dismissButton = { TextButton(onClick = { showEditTitle = false }) { Text("Отмена") } },
        )
    }
}

private fun metricRows(t: Transcript): List<Pair<String, String>> {
    val m: JSONObject = t.metrics
    if (m.length() == 0) return emptyList()
    val rows = ArrayList<Pair<String, String>>()
    fun add(label: String, value: String) { rows += label to value }
    fun ms(v: Long): String = "${"%.2f".format(v / 1000.0)} с"
    fun num(key: String): Double? = if (m.has(key) && !m.isNull(key)) m.optDouble(key, Double.NaN).takeIf { !it.isNaN() } else null
    if (m.has("asrModel")) add("Модель ASR", m.optString("asrModel"))
    if (m.has("segmentation")) add("Нарезка", when (m.optString("segmentation")) { "WINDOWS_22S" -> "22 с · перекрытие 4 слова"; "VAD" -> "GigaAM VAD · до 30 с"; else -> m.optString("segmentation") })
    num("speedX")?.let { add("Скорость", "${"%.2f".format(it)}× реального времени") }
    num("rtf")?.let { add("RTF", "%.3f".format(it)) }
    num("durationMs")?.let { add("Длительность аудио", Storage.formatDuration(it.toLong())) }
    num("asrMs")?.let { add("Время распознавания", ms(it.toLong())) }
    num("speechMs")?.let { if (m.optString("segmentation") == "VAD" && it > 0) add("Речь по VAD", ms(it.toLong())) }
    num("vadMs")?.let { if (it > 0) add("Время VAD", ms(it.toLong())) }
    num("segmentsOrWindows")?.let { add(if (m.optString("segmentation") == "VAD") "Фрагментов речи" else "Окон распознавания", it.toInt().toString()) }
    num("words")?.let { add("Слов", it.toInt().toString()) }
    num("threads")?.let { add("Потоков CPU", it.toInt().toString()) }
    num("extractMs")?.let { if (it >= 0) add("Извлечение звука", ms(it.toLong())) }
    num("modelInstallMs")?.let { add("Подготовка модели", ms(it.toLong())) }
    num("cpuTuneMs")?.let { if (it > 0) add("Настройка CPU", ms(it.toLong())) }
    num("linkDownloadMs")?.let { if (it > 0) add("Скачивание по ссылке", ms(it.toLong())) }
    if (m.has("downloadFormat")) add("Формат скачивания", m.optString("downloadFormat"))
    if (m.has("savedTo") && !m.isNull("savedTo")) add("Сохранено", m.optString("savedTo"))
    if (m.has("availMemBeforeMb") && m.has("availMemAfterMb")) add("Свободно RAM", "${m.optLong("availMemBeforeMb")} → ${m.optLong("availMemAfterMb")} МБ")
    if (m.has("processor")) add("Процессор", m.optString("processor"))
    num("totalMs")?.let { add("Всего времени", ms(it.toLong())) }
    if (t.aiState == "partial" && t.aiTotal > 0) add("Оформлено фрагментов", "${t.aiDone} из ${t.aiTotal} (частично)")
    val ai = m.optJSONObject("ai")
    if (ai != null) {
        if (ai.has("model")) add("Модель LLM", ai.optString("model"))
        if (ai.has("backend")) add("Бэкенд LLM", ai.optString("backend"))
        if (ai.has("chunks")) add("Фрагментов LLM", ai.optInt("chunks").toString())
        if (ai.has("charsIn")) add("Символов вход → выход", "${ai.optInt("charsIn")} → ${ai.optInt("charsOut")}")
        if (ai.has("outputTokens") && ai.optInt("outputTokens") > 0) add("Токенов на выходе", ai.optInt("outputTokens").toString())
        else if (ai.has("outputTokensApprox")) add("Токенов на выходе (оценка)", ai.optInt("outputTokensApprox").toString())
        if (ai.has("elapsedMs")) add("Время оформления", ms(ai.optLong("elapsedMs")))
        if (ai.has("avgTokensPerSec")) add("Скорость декодирования", "${"%.1f".format(ai.optDouble("avgTokensPerSec", 0.0))} ток/с")
        if (ai.has("guardRecall")) add("Сохранено смысловых слов", "${(ai.optDouble("guardRecall", 0.0) * 100).toInt()}%")
        if (ai.has("guardFallbacks") && ai.optInt("guardFallbacks") > 0) add("Фрагментов оставлено без обработки", ai.optInt("guardFallbacks").toString())
        if (ai.has("resumedFrom") && ai.optInt("resumedFrom") > 1) add("Продолжено с фрагмента", ai.optInt("resumedFrom").toString())
    }
    return rows
}
