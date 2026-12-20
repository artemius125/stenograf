@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
package pro.netcraze.stenograf

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pro.netcraze.stenograf.engine.CpuTuning
import pro.netcraze.stenograf.engine.SegmentationMode
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

internal val RuLocale = Locale.forLanguageTag("ru")
internal fun formatDate(ms: Long, pattern: String = "d MMM, HH:mm"): String =
    DateTimeFormatter.ofPattern(pattern, RuLocale).withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(ms))

internal fun toast(ctx: Context, text: String) = Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show()

@Composable
fun AppTopBar(
    title: String,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    TopAppBar(
        title = {
            Column {
                Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!subtitle.isNullOrBlank()) Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        },
        navigationIcon = {
            if (onBack != null) IconButton(onClick = onBack) {
                Icon(painterResource(R.drawable.ic_back), contentDescription = "Назад")
            }
        },
        actions = actions,
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
    )
}

@Composable
fun AppBottomBar(screen: String, onSelect: (String) -> Unit) {
    NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
        listOf("home" to ("Главная" to R.drawable.ic_home), "list" to ("Расшифровки" to R.drawable.ic_notes), "settings" to ("Настройки" to R.drawable.ic_settings)).forEach { (key, value) ->
            NavigationBarItem(
                selected = screen == key,
                onClick = { onSelect(key) },
                icon = { Icon(painterResource(value.second), contentDescription = value.first) },
                label = { Text(value.first, style = MaterialTheme.typography.labelMedium) },
            )
        }
    }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.titleLarge, modifier = modifier.padding(top = 8.dp, bottom = 4.dp))
}

@Composable
fun SoftCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 0.dp,
    ) { Column(Modifier.padding(16.dp), content = content) }
}

@Composable
fun StatusPill(text: String, color: Color = MaterialTheme.colorScheme.primary, filled: Boolean = false) {
    Surface(
        shape = RoundedCornerShape(50),
        color = if (filled) color else color.copy(alpha = 0.12f),
    ) {
        Text(
            text, style = MaterialTheme.typography.labelSmall,
            color = if (filled) MaterialTheme.colorScheme.onPrimary else color,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable
fun StenografApp(activity: MainActivity) {
    val ctx = LocalContext.current
    val dataVersion by Processor.dataVersion.collectAsState()
    val job by Processor.state.collectAsState()
    var screen by rememberSaveable { mutableStateOf("home") }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var search by rememberSaveable { mutableStateOf("") }
    var showLink by remember { mutableStateOf(false) }
    var linkInitial by remember { mutableStateOf<String?>(null) }
    var linkAutoProbe by remember { mutableStateOf(false) }
    var summaries by remember { mutableStateOf<List<TranscriptSummary>>(emptyList()) }
    var reconciled by remember { mutableStateOf(false) }
    val settingsListState = rememberLazyListState()

    fun navigate(target: String) { if (target != screen) Processor.dismissState(); screen = target }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            if (!Processor.busy) {
                val fixed = runCatching { TranscriptStore.reconcile(ctx) }.getOrDefault(0)
                runCatching { Storage.cleanupOrphans(ctx) }
                runCatching { Storage.deleteRecursively(Storage.workDir(ctx)) }
                runCatching {
                    val now = System.currentTimeMillis()
                    Storage.shareDir(ctx).listFiles()?.filter { now - it.lastModified() > 6 * 3600_000L }?.forEach { it.delete() }
                }
                AppLog.event(ctx, "I", "app_start", "version=${BuildConfig.VERSION_NAME}" + if (fixed > 0) " reconcileFixed=$fixed" else "")
            }
        }
        reconciled = true
        Processor.bump()
    }

    LaunchedEffect(dataVersion, search, screen, reconciled) {
        if (!reconciled) return@LaunchedEffect
        val query = if (screen == "list") search else ""
        summaries = withContext(Dispatchers.IO) { runCatching { TranscriptStore.list(ctx, query) }.getOrDefault(emptyList()) }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            if (!reconciled) { toast(ctx, "Подготовка… повторите через секунду") }
            else { Processor.submitFile(ctx, uri); screen = "home" }
        }
    }

    LaunchedEffect(activity.sharedUri, reconciled) {
        if (!reconciled) return@LaunchedEffect
        val uri = activity.sharedUri
        if (uri != null) {
            activity.sharedUri = null
            Processor.submitFile(ctx, uri)
            screen = "home"
        }
    }
    LaunchedEffect(activity.sharedUrl, reconciled) {
        if (!reconciled) return@LaunchedEffect
        val url = activity.sharedUrl
        if (url != null) {
            activity.sharedUrl = null
            linkInitial = url; linkAutoProbe = true; showLink = true
        }
    }
    LaunchedEffect(activity.debugFormatId, reconciled) {
        if (!reconciled) return@LaunchedEffect
        val id = activity.debugFormatId
        if (id != null) {
            val restart = activity.debugFormatRestart
            activity.debugFormatId = null
            activity.debugFormatRestart = false
            selectedId = id; screen = "transcript"
            Processor.submitFormat(ctx, id, restart = restart)
        }
    }
    LaunchedEffect(activity.debugLink, reconciled) {
        if (!reconciled) return@LaunchedEffect
        val link = activity.debugLink
        if (link != null) {
            activity.debugLink = null
            val info = LinkInfo(
                url = link.url, title = link.title, uploader = "debug", durationMs = 0, extractor = "debug",
                video = emptyList(), audio = listOf(AudioChoice("debug", link.formatId, link.ext)),
            )
            Processor.submitLink(ctx, info, link.action, link.formatId, link.ext)
            screen = "home"
        }
    }

    BackHandler(enabled = screen in listOf("transcript", "logs", "licenses")) {
        when (screen) {
            "transcript" -> { selectedId = null; screen = "list" }
            "logs", "licenses" -> screen = "settings"
        }
    }

    when (screen) {
        "transcript" -> {
            val id = selectedId
            if (id == null) {
                LaunchedEffect(Unit) { screen = "list" }
            } else key(id) {
                TranscriptScreen(
                    activity = activity, transcriptId = id, dataVersion = dataVersion, job = job,
                    onBack = { selectedId = null; screen = "list" },
                    onDeleted = { selectedId = null; screen = "list"; Processor.bump() },
                    onOpenSettings = { selectedId = null; screen = "settings" },
                )
            }
        }
        "logs" -> LogsScreen(onBack = { screen = "settings" })
        "licenses" -> LicensesScreen(onBack = { screen = "settings" })
        "settings" -> SettingsScreen(
            onBack = null,
            onOpenLogs = { screen = "logs" },
            onOpenLicenses = { screen = "licenses" },
            onDataChanged = { Processor.bump() },
            onNavigate = { navigate(it) },
            listState = settingsListState,
        )
        else -> {
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                topBar = {
                    when (screen) {
                        "home" -> AppTopBar("Стенограф", "расшифровка аудио и видео · офлайн")
                        "list" -> AppTopBar("Расшифровки")
                        else -> AppTopBar("Стенограф")
                    }
                },
                bottomBar = { AppBottomBar(screen) { navigate(it) } },
            ) { padding ->
                Box(Modifier.fillMaxSize().padding(padding)) {
                    when (screen) {
                        "home" -> HomeScreen(
                            ctx = ctx, summaries = summaries, job = job, ready = reconciled,
                            onPickFile = { filePicker.launch(arrayOf("*/*")) },
                            onOpenLink = { linkInitial = null; linkAutoProbe = false; showLink = true },
                            onOpen = { id -> selectedId = id; screen = "transcript" },
                            onAll = { screen = "list" },
                            onCancel = { Processor.requestCancel() },
                            onDismissJob = { Processor.dismissState() },
                        )
                        "list" -> HistoryScreen(
                            ctx = ctx, summaries = summaries, search = search, onSearch = { search = it },
                            onOpen = { id -> selectedId = id; screen = "transcript" },
                            job = job, onCancel = { Processor.requestCancel() },
                        )
                    }
                }
            }
        }
    }

    if (showLink) {
        LinkDialog(
            ctx = ctx, initialUrl = linkInitial, autoProbe = linkAutoProbe,
            onDismiss = { showLink = false; linkInitial = null; linkAutoProbe = false },
            onStart = { info, action, formatId, formatExt ->
                showLink = false; linkInitial = null; linkAutoProbe = false
                Processor.submitLink(ctx, info, action, formatId, formatExt)
                screen = "home"
            },
        )
    }
}

@Composable
fun HomeScreen(
    ctx: Context, summaries: List<TranscriptSummary>, job: JobState?, ready: Boolean,
    onPickFile: () -> Unit, onOpenLink: () -> Unit, onOpen: (String) -> Unit,
    onAll: () -> Unit, onCancel: () -> Unit, onDismissJob: () -> Unit,
) {
    val busy = Processor.busy || job?.status == "running" || !ready
    val dataVersion by Processor.dataVersion.collectAsState()
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(20.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.primary) {
                            Icon(painterResource(R.drawable.ic_wave), contentDescription = null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.padding(10.dp).size(26.dp))
                        }
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text("Расшифровать запись", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
                            Text("файл, видео или ссылка", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f))
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = onPickFile, enabled = !busy,
                            modifier = Modifier.weight(1f).height(50.dp),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                        ) {
                            Icon(painterResource(R.drawable.ic_file), null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Файл или видео", maxLines = 1, fontSize = 14.sp, softWrap = false)
                        }
                        OutlinedButton(
                            onClick = onOpenLink, enabled = !busy,
                            modifier = Modifier.weight(1f).height(50.dp),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                        ) {
                            Icon(painterResource(R.drawable.ic_link), null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Ссылка", maxLines = 1, fontSize = 14.sp, softWrap = false)
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "Офлайн: GigaAM‑v4 распознаёт речь, Gemma 4 E2B по кнопке оформляет текст. Интернет нужен только для ссылки.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                    )
                }
            }
        }
        if (job != null) {
            item {
                JobCard(job = job, onCancel = onCancel, onDismiss = onDismissJob, onOpen = { id -> onOpen(id) })
            }
        }
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                SectionTitle("Последние расшифровки", Modifier.weight(1f))
                if (summaries.isNotEmpty()) TextButton(onClick = onAll) { Text("Все · ${summaries.size}") }
            }
        }
        if (summaries.isEmpty() && !ready) {
            item {
                SoftCard {
                    Text("Загрузка…", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        } else if (summaries.isEmpty() && (job == null || job.status != "done")) {
            item {
                SoftCard {
                    Text("Пока пусто", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Выберите аудио или видео из памяти телефона либо вставьте ссылку на YouTube/VK. Готовый текст можно скопировать, отправить или экспортировать в Markdown, TXT или SRT.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        items(summaries.take(4), key = { it.id }) { item ->
            TranscriptCard(ctx, item, dataVersion, onClick = { onOpen(item.id) })
        }
    }
}

@Composable
fun JobCard(job: JobState, onCancel: () -> Unit, onDismiss: () -> Unit, onOpen: (String) -> Unit) {
    val active = job.status == "running"
    val openable = job.transcriptId != null
    SoftCard(
        Modifier.clip(RoundedCornerShape(16.dp)).let { base ->
            if (openable) base.clickable { onOpen(job.transcriptId!!) } else base
        }
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(job.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    when (job.status) {
                        "running" -> if (job.kind == "format") "Оформление · ${job.stage}" else job.stage
                        "done" -> if (job.kind == "format") "Текст оформлен" else "Расшифровка готова"
                        "cancelled" -> if (job.kind == "format") "Оформление остановлено" else "Отменено"
                        else -> "Ошибка"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (job.status == "error") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
            }
            if (job.status != "running") {
                TextButton(onClick = onDismiss) { Text("Скрыть") }
            }
        }
        if (active) {
            Spacer(Modifier.height(10.dp))
            if (job.progress != null) {
                LinearProgressIndicator(progress = { job.progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            Spacer(Modifier.height(8.dp))
            val meta = buildString {
                if (job.detail.isNotBlank()) append(job.detail)
                if (job.elapsedMs > 0) { if (isNotEmpty()) append(" · "); append("${"%.0f".format(job.elapsedMs / 1000.0)} с") }
                if (job.chunks > 0) { if (isNotEmpty()) append(" · "); append("фрагмент ${job.chunkIndex.coerceAtLeast(1)}/${job.chunks}") }
                if (job.generatedChars > 0) { if (isNotEmpty()) append(" · "); append("${job.generatedChars} симв.") }
                if (job.tokensPerSec > 0) { if (isNotEmpty()) append(" · "); append("${"%.1f".format(job.tokensPerSec)} ток/с" + if (job.exactSpeed) "" else " (оценка)") }
            }
            if (meta.isNotBlank()) Text(meta, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (job.liveText.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    job.liveText.takeLast(600).replace(Regex("(?m)^#{1,6}\\s*"), "").replace(Regex("[*_`>#]+"), ""),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (openable) {
                    OutlinedButton(onClick = { onOpen(job.transcriptId!!) }, modifier = Modifier.weight(1f)) {
                        Text(if (job.kind == "format") "Открыть текст" else "Открыть расшифровку", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f)) { Text("Отменить") }
            }
        }
        if (job.status == "error") {
            Spacer(Modifier.height(6.dp))
            Text(job.message ?: "Не удалось обработать запись", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
        if (job.status == "done" && job.transcriptId != null) {
            Spacer(Modifier.height(10.dp))
            Button(onClick = { onOpen(job.transcriptId) }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                Text(if (job.kind == "format") "Открыть оформленный текст" else "Открыть расшифровку")
            }
        }
    }
}

@Composable
fun TranscriptCard(ctx: Context, item: TranscriptSummary, dataVersion: Long, onClick: () -> Unit) {
    val snippet by produceState("", item.id, dataVersion, item.aiState) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val dir = Storage.transcriptDir(ctx, item.id)
                val finalFile = File(dir, "structured.md").takeIf { it.isFile && it.length() > 0 }
                val name = when (item.aiState) {
                    "done" -> "structured.md"
                    "partial" -> if (finalFile != null) "structured.md" else "structured.partial.md"
                    else -> "formatted.md"
                }
                val f = File(dir, name)
                val fallback = if (item.aiState != "none") File(dir, "formatted.md") else File(dir, "original.md")
                val text = when {
                    f.isFile && f.length() > 0 -> f.readText(Charsets.UTF_8)
                    fallback.isFile -> fallback.readText(Charsets.UTF_8)
                    else -> ""
                }
                text.replace(Regex("(?m)^#{1,6}\\s*"), "")
                    .replace(Regex("[*_`>#]+"), "")
                    .replace(Regex("\\s+"), " ").trim().take(130)
            }.getOrDefault("")
        }
    }
    SoftCard(Modifier.clip(RoundedCornerShape(16.dp)).clickable(onClick = onClick)) {
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f)) {
                Text(item.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(3.dp))
                Text(
                    buildString {
                        append(formatDate(item.createdAt))
                        if (item.durationMs > 0) append(" · ${Storage.formatDuration(item.durationMs)}")
                    },
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(painterResource(R.drawable.ic_chevron), null, Modifier.size(18.dp).padding(top = 2.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            StatusPill(if (item.sourceType == "LINK") "Ссылка" else "Файл", MaterialTheme.colorScheme.onSurfaceVariant)
            if (item.status == "formatting") {
                StatusPill("Оформление…", MaterialTheme.colorScheme.primary)
            } else if (item.status == "done") {
                when (item.aiState) {
                    "done" -> StatusPill("Оформлено", MaterialTheme.colorScheme.primary)
                    "partial" -> StatusPill("Оформлено частично" + if (item.aiTotal > 0) " · ${item.aiDone}/${item.aiTotal}" else "", MaterialTheme.colorScheme.primary)
                }
            } else {
                val (txt, col) = when (item.status) {
                    "queued" -> "В очереди" to MaterialTheme.colorScheme.onSurfaceVariant
                    "processing" -> "Распознавание…" to MaterialTheme.colorScheme.primary
                    "cancelled" -> "Отменено" to MaterialTheme.colorScheme.onSurfaceVariant
                    "error" -> "Ошибка" to MaterialTheme.colorScheme.error
                    else -> item.status to MaterialTheme.colorScheme.onSurfaceVariant
                }
                StatusPill(txt, col)
            }
        }
        if (snippet.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(snippet, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        if (item.status == "error" && !item.error.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(item.error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
fun HistoryScreen(
    ctx: Context, summaries: List<TranscriptSummary>, search: String, onSearch: (String) -> Unit,
    onOpen: (String) -> Unit, job: JobState?, onCancel: () -> Unit,
) {
    val dataVersion by Processor.dataVersion.collectAsState()
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            OutlinedTextField(
                value = search, onValueChange = onSearch,
                modifier = Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text("Поиск по названию и тексту") },
                leadingIcon = { Icon(painterResource(R.drawable.ic_notes), null, Modifier.size(18.dp)) },
                trailingIcon = {
                    if (search.isNotEmpty()) IconButton(onClick = { onSearch("") }) { Icon(painterResource(R.drawable.ic_close), "Очистить", Modifier.size(18.dp)) }
                },
                shape = RoundedCornerShape(14.dp),
            )
        }
        if (job != null && job.status == "running") {
            item { JobCard(job = job, onCancel = onCancel, onDismiss = { Processor.dismissState() }, onOpen = { onOpen(it) }) }
        }
        if (summaries.isEmpty()) {
            item {
                SoftCard {
                    Text(if (search.isBlank()) "Расшифровок пока нет" else "Ничего не найдено", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(4.dp))
                    Text(if (search.isBlank()) "Добавьте файл или ссылку на главной." else "Попробуйте изменить запрос.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        items(summaries, key = { it.id }) { item ->
            TranscriptCard(ctx, item, dataVersion, onClick = { onOpen(item.id) })
        }
    }
}

data class StorageStats(
    val transcripts: Long, val temp: Long, val logs: Long, val asr: Long, val vad: Long, val llm: Long, val runtime: Long, val llmCache: Long = 0,
) {
    val total: Long get() = transcripts + temp + logs + asr + vad + llm + runtime + llmCache
}

object StorageInspector {
    fun collect(ctx: Context): StorageStats {
        val models = Storage.dirSize(Storage.modelsDir(ctx))
        val vad = Storage.dirSize(Storage.vadDir(ctx))
        val llm = Storage.dirSize(Storage.llmDir(ctx))
        val asr = (models - vad - llm).coerceAtLeast(0)
        val db = Storage.dbFile(ctx)
        val dbBytes = Storage.dirSize(db) + Storage.dirSize(File(db.parentFile, "transcripts.db-wal")) + Storage.dirSize(File(db.parentFile, "transcripts.db-shm")) + Storage.dirSize(File(db.parentFile, "transcripts.db-journal"))
        return StorageStats(
            transcripts = Storage.dirSize(Storage.transcriptsDir(ctx)) + dbBytes,
            temp = Storage.dirSize(Storage.workDir(ctx)) + Storage.dirSize(Storage.shareDir(ctx)),
            logs = AppLog.size(ctx),
            asr = asr, vad = vad, llm = llm,
            runtime = Storage.dirSize(File(ctx.filesDir, "chaquopy")) + Storage.dirSize(File(ctx.cacheDir, "chaquopy")),
            llmCache = Storage.dirSize(LlmModel.cacheDir(ctx)),
        )
    }
}

@Composable
fun SettingsScreen(
    onBack: (() -> Unit)?, onOpenLogs: () -> Unit, onOpenLicenses: () -> Unit,
    onDataChanged: () -> Unit, onNavigate: (String) -> Unit, listState: LazyListState,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val dataVersion by Processor.dataVersion.collectAsState()
    var segmentation by remember { mutableStateOf(AppPrefs.segmentation(ctx)) }
    val llmState by LlmInstaller.state.collectAsState()
    val llmInstalled = remember(dataVersion, llmState.finishedSerial, llmState.running) { LlmModel.isInstalled(ctx) }
    var llmBackend by remember { mutableStateOf(AppPrefs.llmBackend(ctx)) }
    var llmMtp by remember { mutableStateOf(AppPrefs.llmMtp(ctx)) }
    var storage by remember { mutableStateOf(StorageStats(0, 0, 0, 0, 0, 0, 0, 0)) }
    var confirmDeleteAll by remember { mutableStateOf(false) }
    var confirmWipe by remember { mutableStateOf(false) }
    val importLlm = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) LlmInstaller.startImport(ctx, uri)
    }

    LaunchedEffect(dataVersion, llmState.finishedSerial, llmState.running) {
        storage = withContext(Dispatchers.IO) { StorageInspector.collect(ctx) }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { AppTopBar("Настройки", onBack = onBack) },
        bottomBar = { AppBottomBar("settings", onSelect = onNavigate) },
    ) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item { SectionTitle("Распознавание") }
            item {
                SoftCard {
                    SettingRow("Модель", "GigaAM‑v4 CTC E2E · INT8")
                    HorizontalDivider(Modifier.padding(vertical = 10.dp), color = MaterialTheme.colorScheme.outlineVariant)
                    SettingRow("Процессор", CpuTuning.summary(ctx))
                    HorizontalDivider(Modifier.padding(vertical = 10.dp), color = MaterialTheme.colorScheme.outlineVariant)
                    Text("Нарезка длинной речи", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = segmentation == SegmentationMode.WINDOWS_22S,
                            onClick = { segmentation = SegmentationMode.WINDOWS_22S; AppPrefs.setSegmentation(ctx, segmentation) },
                            label = { Text("22 с · 4 слова") },
                        )
                        FilterChip(
                            selected = segmentation == SegmentationMode.VAD,
                            onClick = { segmentation = SegmentationMode.VAD; AppPrefs.setSegmentation(ctx, segmentation) },
                            label = { Text("GigaAM VAD") },
                        )
                    }
                    Text(
                        when (segmentation) {
                            SegmentationMode.WINDOWS_22S -> "Проверенный режим: окна 22 секунды с перекрытием четырёх слов. Не зависит от шума и пауз."
                            SegmentationMode.VAD -> "Экспериментально: детектор речи находит фрагменты до 30 секунд и пропускает тишину, даёт отдельные таймкоды. Сравните качество и скорость на своих записях."
                        },
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            item { SectionTitle("Оформление текста") }
            item {
                SoftCard {
                    SettingRow("Модель", "Gemma 4 E2B IT · LiteRT‑LM 0.21")
                    Spacer(Modifier.height(4.dp))
                    val lastTps = AppPrefs.lastLlmTokensPerSec(ctx)
                    Text(
                        if (llmInstalled) "Установлена · 2.48 ГБ. Запускается только кнопкой «Оформить», в фоне, по фрагментам с сохранением." +
                            if (lastTps > 0) " Последняя скорость: ${"%.1f".format(lastTps)} ток/с." else ""
                        else if (storage.llm > 0) "Загрузка не завершена: ${Storage.formatBytes(storage.llm)}. Можно продолжить с того же места или удалить частичный файл."
                        else "Не установлена. Нужна только для кнопки «Оформить»: абзацы, заголовки, списки, чистка оговорок. Оригинал не изменяется.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(10.dp))
                    Text("Устройство", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(4.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("auto" to "Авто", "cpu" to "CPU", "gpu" to "GPU (OpenCL)").forEach { (key, label) ->
                            FilterChip(
                                selected = llmBackend == key,
                                onClick = { llmBackend = key; AppPrefs.setLlmBackend(ctx, key) },
                                enabled = !Processor.busy && !llmState.running,
                                label = { Text(label) },
                            )
                        }
                    }
                    Text(
                        when (llmBackend) {
                            "gpu" -> "GPU с автоматическим откатом на CPU, если OpenCL недоступен."
                            "cpu" -> "Только процессор, ${AppPrefs.llmThreads(ctx)} потока."
                            else -> "Авто: сначала GPU (OpenCL), при ошибке — CPU. На слабых GPU это может быть медленнее CPU."
                        },
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("MTP (speculative decoding)", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text("Ускоряет генерацию Gemma 4 без потери качества (до 1.5× на CPU).", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(
                            checked = llmMtp,
                            onCheckedChange = { llmMtp = it; AppPrefs.setLlmMtp(ctx, it) },
                            enabled = !Processor.busy && !llmState.running,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    if (llmState.running) {
                        Text(llmState.label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(progress = { if (llmState.total > 0) (llmState.done.toFloat() / llmState.total).coerceIn(0f, 1f) else 0f }, modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(4.dp))
                        Text("${Storage.formatBytes(llmState.done)} из ${Storage.formatBytes(llmState.total)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(onClick = { LlmInstaller.cancel() }, modifier = Modifier.fillMaxWidth()) { Text("Отменить") }
                    } else if (!llmInstalled) {
                        if (!llmState.error.isNullOrBlank()) {
                            Text(llmState.error!!, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            Spacer(Modifier.height(6.dp))
                        }
                        Button(
                            onClick = {
                                if (Processor.busy) { toast(ctx, "Дождитесь окончания обработки"); return@Button }
                                LlmInstaller.startDownload(ctx)
                            },
                            enabled = !Processor.busy,
                            modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp),
                        ) { Icon(painterResource(R.drawable.ic_download), null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(if (storage.llm > 0) "Продолжить скачивание Gemma" else "Скачать модель · 2.48 ГБ") }
                        Spacer(Modifier.height(8.dp))
                        if (storage.llm > 0) {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        withContext(Dispatchers.IO) { LlmModel.delete(ctx) }
                                        storage = withContext(Dispatchers.IO) { StorageInspector.collect(ctx) }
                                        Processor.bump(); toast(ctx, "Частичная загрузка удалена")
                                    }
                                },
                                enabled = !Processor.busy, modifier = Modifier.fillMaxWidth(),
                            ) { Text("Удалить незавершённую загрузку") }
                            Spacer(Modifier.height(8.dp))
                        }
                        OutlinedButton(onClick = { if (Processor.busy) toast(ctx, "Дождитесь окончания обработки") else importLlm.launch(arrayOf("*/*")) }, enabled = !Processor.busy, modifier = Modifier.fillMaxWidth()) { Text("Импортировать файл .litertlm") }
                    } else {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    if (Processor.busy) { toast(ctx, "Дождитесь окончания обработки"); return@launch }
                                    withContext(Dispatchers.IO) { LlmModel.delete(ctx) }
                                    Processor.bump(); toast(ctx, "Модель Gemma удалена")
                                }
                            },
                            enabled = !Processor.busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Удалить модель Gemma") }
                    }
                }
            }

            item { SectionTitle("Данные и хранилище") }
            item {
                SoftCard {
                    StorageRow("Расшифровки и индекс", storage.transcripts)
                    StorageRow("Временные файлы", storage.temp)
                    StorageRow("Кэш Gemma", storage.llmCache)
                    StorageRow("Логи", storage.logs)
                    StorageRow("GigaAM‑v4", storage.asr)
                    StorageRow("GigaAM VAD", storage.vad)
                    StorageRow("Gemma 4 E2B", storage.llm)
                    StorageRow("Среда yt-dlp (Python)", storage.runtime)
                    HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
                    StorageRow("Всего в приложении", storage.total, bold = true)
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    if (Processor.busy || llmState.running) { toast(ctx, "Идёт обработка — очистка временных файлов недоступна"); return@launch }
                                    withContext(Dispatchers.IO) {
                                        Storage.deleteRecursively(Storage.workDir(ctx))
                                        Storage.shareDir(ctx).listFiles()?.forEach { it.delete() }
                                        Storage.deleteRecursively(File(ctx.cacheDir, "llm"))
                                        Storage.deleteRecursively(File(ctx.cacheDir, "chaquopy"))
                                    }
                                    storage = withContext(Dispatchers.IO) { StorageInspector.collect(ctx) }; toast(ctx, "Временные файлы очищены")
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("Временные", maxLines = 1) }
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    withContext(Dispatchers.IO) { AppLog.clear(ctx) }
                                    storage = withContext(Dispatchers.IO) { StorageInspector.collect(ctx) }; toast(ctx, "Логи очищены")
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("Логи", maxLines = 1) }
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = onOpenLogs, modifier = Modifier.fillMaxWidth()) {
                        Icon(painterResource(R.drawable.ic_log), null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Открыть лог приложения")
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = { confirmDeleteAll = true }, enabled = !Processor.busy && !llmState.running, modifier = Modifier.fillMaxWidth()) { Text("Удалить все расшифровки") }
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = { confirmWipe = true }, enabled = !Processor.busy && !llmState.running,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Удалить все данные") }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Экспортированные файлы и сохранённые в «Загрузках» видео и аудио при очистке не удаляются.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            item { SectionTitle("О приложении") }
            item {
                SoftCard {
                    SettingRow("Версия", BuildConfig.VERSION_NAME)
                    HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
                    Row(Modifier.fillMaxWidth().clickable { onOpenLicenses() }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Лицензии и компоненты", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        Icon(painterResource(R.drawable.ic_chevron), null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.height(6.dp))
                    Text("Локальное приложение без сервера, аккаунтов и синхронизации. Тексты и настройки хранятся только на устройстве.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }

    if (confirmDeleteAll) {
        AlertDialog(
            onDismissRequest = { confirmDeleteAll = false },
            title = { Text("Удалить все расшифровки?") },
            text = { Text("Будут удалены все тексты, оформленные варианты, таймкоды и индекс поиска. Действие необратимо.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDeleteAll = false
                    scope.launch {
                        var deleted = false
                        withContext(Dispatchers.IO) {
                            if (!Processor.busy && !llmState.running) { TranscriptStore.deleteAll(ctx); deleted = true }
                        }
                        if (!deleted) { toast(ctx, "Идёт обработка — повторите позже"); return@launch }
                        onDataChanged(); toast(ctx, "Все расшифровки удалены")
                    }
                }) { Text("Удалить", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDeleteAll = false }) { Text("Отмена") } },
        )
    }
    if (confirmWipe) {
        var alsoLlm by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { confirmWipe = false },
            title = { Text("Удалить все данные приложения?") },
            text = {
                Column {
                    Text("Будут удалены расшифровки, индекс, логи, настройки, временные файлы и распакованная модель GigaAM‑v4. Действие необратимо.")
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { alsoLlm = !alsoLlm }) {
                        Checkbox(checked = alsoLlm, onCheckedChange = { alsoLlm = it })
                        Text("Удалить также модель Gemma 4 E2B (2.48 ГБ)")
                    }
                    Spacer(Modifier.height(6.dp))
                    Text("GigaAM‑v4 при необходимости снова установится из APK без интернета. Экспортированные файлы и «Загрузки» не затрагиваются.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmWipe = false
                    scope.launch {
                        var wiped = false
                        withContext(Dispatchers.IO) {
                            if (Processor.busy || llmState.running) return@withContext
                            TranscriptStore.deleteAll(ctx)
                            AppLog.clear(ctx)
                            Storage.deleteRecursively(Storage.workDir(ctx))
                            Storage.shareDir(ctx).listFiles()?.forEach { it.delete() }
                            Storage.deleteRecursively(File(ctx.cacheDir, "llm"))
                            Storage.deleteRecursively(File(ctx.cacheDir, "chaquopy"))
                            Storage.deleteRecursively(Storage.vadDir(ctx))
                            Storage.modelsDir(ctx).listFiles()?.forEach { f ->
                                if (f.name != "llm") { if (f.isDirectory) Storage.deleteRecursively(f) else f.delete() }
                            }
                            if (alsoLlm) LlmModel.deleteAll(ctx)
                            ctx.getSharedPreferences("stenograf", Context.MODE_PRIVATE).edit().clear().apply()
                            ctx.getSharedPreferences("stenograf_engine", Context.MODE_PRIVATE).edit().clear().apply()
                            Storage.deleteRecursively(Storage.transcriptsDir(ctx))
                            AppLog.event(ctx, "I", "data_wiped", "llmDeleted=$alsoLlm")
                            wiped = true
                        }
                        if (!wiped) { toast(ctx, "Идёт обработка — повторите позже"); return@launch }
                        segmentation = AppPrefs.segmentation(ctx)
                        llmBackend = AppPrefs.llmBackend(ctx)
                        llmMtp = AppPrefs.llmMtp(ctx)
                        LlmInstaller.clearNotice()
                        storage = withContext(Dispatchers.IO) { StorageInspector.collect(ctx) }
                        onDataChanged(); toast(ctx, "Данные приложения удалены")
                    }
                }) { Text("Удалить всё", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmWipe = false }) { Text("Отмена") } },
        )
    }
}

@Composable
private fun SettingRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(108.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun StorageRow(label: String, bytes: Long, bold: Boolean = false) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal, modifier = Modifier.weight(1f))
        Text(Storage.formatBytes(bytes), style = MaterialTheme.typography.bodyMedium, fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal)
    }
}

/** Делит большой текст на небольшие блоки для ленивого списка, не разрывая строки. */
private fun textBlocks(text: String, limit: Int = 2400): List<String> {
    if (text.isEmpty()) return emptyList()
    val blocks = ArrayList<String>()
    val sb = StringBuilder()
    for (line in text.lineSequence()) {
        if (sb.isNotEmpty() && sb.length + line.length + 1 > limit) {
            blocks += sb.toString(); sb.setLength(0)
        }
        if (sb.isNotEmpty()) sb.append('\n')
        sb.append(line)
    }
    if (sb.isNotEmpty()) blocks += sb.toString()
    return blocks
}

@Composable
fun LogsScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var version by remember { mutableIntStateOf(0) }
    val blocks = remember(text) { textBlocks(text) }
    LaunchedEffect(version) { text = withContext(Dispatchers.IO) { AppLog.read(ctx) } }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            AppTopBar("Лог приложения", onBack = onBack, actions = {
                IconButton(onClick = {
                    val share = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text.take(200_000).ifBlank { "Лог пуст" }) }
                    ctx.startActivity(Intent.createChooser(share, "Отправить лог"))
                }, enabled = text.isNotBlank()) { Icon(painterResource(R.drawable.ic_share), "Поделиться логом") }
                IconButton(onClick = {
                    scope.launch { withContext(Dispatchers.IO) { AppLog.clear(ctx) }; version++; toast(ctx, "Лог очищен") }
                }) { Icon(painterResource(R.drawable.ic_delete), "Очистить лог") }
            })
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(16.dp)) {
            Text("Только технические события: этапы, время, скорости, память, ошибки. Без текста расшифровок, аудио и ссылок.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(10.dp))
            Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxSize()) {
                if (text.isBlank()) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("Лог пуст", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                else LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp)) {
                    items(blocks) { block ->
                        SelectionContainer {
                            Text(block, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 16.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun LicensesScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val text by produceState("Загрузка…") {
        value = withContext(Dispatchers.IO) {
            val asset = runCatching { ctx.assets.open("licenses.txt").bufferedReader(Charsets.UTF_8).use { it.readText() } }.getOrDefault("")
            """
Стенограф — локальная расшифровка аудио и видео.

GigaAM-v4 — © SberDevices / ai-sage, лицензия MIT.
GigaAM VAD — © SberDevices / ai-sage, ONNX-экспорт istupakov, лицензия MIT.
Gemma 4 E2B — © Google, лицензия Apache-2.0 (модель загружается отдельно).
LiteRT-LM — © Google, Apache-2.0.
ONNX Runtime — © Microsoft, MIT.
FFmpegKit maintained fork / FFmpeg — LGPL-3.0 (audio-вариант, без GPL-сборки).
yt-dlp — Unlicense; yt-dlp-android — MIT (включает Python и Chaquopy).
Jetpack Compose / AndroidX — Apache-2.0.

--- Тексты лицензий из APK ---

""".trimIndent() + "\n\n" + asset
        }
    }
    val blocks = remember(text) { textBlocks(text) }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { AppTopBar("Лицензии", onBack = onBack) },
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(16.dp)) {
            items(blocks) { block ->
                SelectionContainer {
                    Text(block, style = MaterialTheme.typography.bodySmall, lineHeight = 18.sp)
                }
            }
        }
    }
}
