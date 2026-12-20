package pro.netcraze.stenograf

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import pro.netcraze.stenograf.engine.AsrSegment
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.concurrent.CancellationException

data class TranscriptSummary(
    val id: String,
    val title: String,
    val createdAt: Long,
    val durationMs: Long,
    val sourceType: String,
    val sourceName: String,
    val status: String,
    val aiState: String,   // none | partial | done
    val aiDone: Int,
    val aiTotal: Int,
    val error: String?,
)

data class Transcript(
    val id: String,
    val title: String,
    val createdAt: Long,
    val durationMs: Long,
    val sourceType: String,
    val sourceName: String,
    val sourceUrl: String?,
    val status: String,
    val originalText: String,
    val formattedText: String,
    val aiText: String?,
    val aiState: String,
    val aiDone: Int,
    val aiTotal: Int,
    val segments: List<AsrSegment>,
    val metrics: JSONObject,
    val error: String?,
    /** true, когда поверх готового structured.md идёт пересборка и показан прежний полный текст. */
    val aiRebuilding: Boolean = false,
) {
    fun summary() = TranscriptSummary(id, title, createdAt, durationMs, sourceType, sourceName, status, aiState, aiDone, aiTotal, error)
}

private class Db(ctx: Context) : SQLiteOpenHelper(ctx, "transcripts.db", null, 2) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE transcripts(
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                duration_ms INTEGER NOT NULL DEFAULT 0,
                source_type TEXT NOT NULL,
                source_name TEXT NOT NULL,
                status TEXT NOT NULL,
                has_ai INTEGER NOT NULL DEFAULT 0,
                search_text TEXT NOT NULL DEFAULT '',
                error TEXT,
                ai_state TEXT NOT NULL DEFAULT 'none',
                ai_done INTEGER NOT NULL DEFAULT 0,
                ai_total INTEGER NOT NULL DEFAULT 0
            )"""
        )
        db.execSQL("CREATE INDEX idx_transcripts_created ON transcripts(created_at DESC)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE transcripts ADD COLUMN ai_state TEXT NOT NULL DEFAULT 'none'")
            db.execSQL("ALTER TABLE transcripts ADD COLUMN ai_done INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE transcripts ADD COLUMN ai_total INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE transcripts SET ai_state='done' WHERE has_ai=1")
        }
    }
}

object TranscriptStore {
    private const val MAX_SEARCH_CHARS = 600_000
    private const val SUMMARY_COLUMNS =
        "id,title,created_at,duration_ms,source_type,source_name,status,error,ai_state,ai_done,ai_total"

    @Volatile private var helper: Db? = null
    private fun open(ctx: Context): Db = helper ?: synchronized(this) { helper ?: Db(ctx.applicationContext).also { helper = it } }

    private fun readSummary(c: android.database.Cursor) = TranscriptSummary(
        id = c.getString(0), title = c.getString(1), createdAt = c.getLong(2),
        durationMs = c.getLong(3), sourceType = c.getString(4), sourceName = c.getString(5),
        status = c.getString(6), error = if (c.isNull(7)) null else c.getString(7),
        aiState = normalizeAiState(c.getString(8)),
        aiDone = c.getInt(9), aiTotal = c.getInt(10),
    )

    private fun normalizeAiState(s: String?): String = when (s) {
        "done", "partial" -> s
        else -> "none"
    }

    fun list(ctx: Context, query: String = ""): List<TranscriptSummary> {
        val db = open(ctx).readableDatabase
        val out = ArrayList<TranscriptSummary>()
        val q = query.trim().lowercase(Locale.ROOT)
        val cursor = if (q.isEmpty()) {
            db.rawQuery("SELECT $SUMMARY_COLUMNS FROM transcripts ORDER BY created_at DESC", null)
        } else {
            val words = q.split(Regex("\\s+")).filter { it.isNotEmpty() }.take(8)
            val clause = words.joinToString(" AND ") { "search_text LIKE ? ESCAPE '\\'" }
            val args = words.map { "%" + it.replace("\\\\", "\\\\\\\\").replace("%", "\\\\%").replace("_", "\\\\_") + "%" }.toTypedArray()
            db.rawQuery(
                "SELECT $SUMMARY_COLUMNS FROM transcripts WHERE $clause ORDER BY created_at DESC",
                args
            )
        }
        cursor.use { c ->
            while (c.moveToNext()) out += readSummary(c)
        }
        return out
    }

    fun summary(ctx: Context, id: String): TranscriptSummary? {
        val db = open(ctx).readableDatabase
        db.rawQuery("SELECT $SUMMARY_COLUMNS FROM transcripts WHERE id=?", arrayOf(id)).use { c ->
            return if (c.moveToFirst()) readSummary(c) else null
        }
    }

    @Synchronized
    fun create(ctx: Context, id: String, title: String, sourceType: String, sourceName: String, status: String = "queued"): TranscriptSummary {
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("id", id); put("title", title); put("created_at", now); put("duration_ms", 0)
            put("source_type", sourceType); put("source_name", sourceName); put("status", status)
            put("has_ai", 0); put("search_text", title.lowercase())
            put("ai_state", "none"); put("ai_done", 0); put("ai_total", 0)
        }
        open(ctx).writableDatabase.insertOrThrow("transcripts", null, values)
        val dir = Storage.transcriptDir(ctx, id)
        dir.mkdirs()
        return TranscriptSummary(id, title, now, 0, sourceType, sourceName, status, "none", 0, 0, null)
    }

    @Synchronized
    fun updateStatus(ctx: Context, id: String, status: String, error: String? = null, durationMs: Long? = null) {
        val values = ContentValues().apply { put("status", status); if (error != null) put("error", error) else putNull("error"); if (durationMs != null) put("duration_ms", durationMs) }
        open(ctx).writableDatabase.update("transcripts", values, "id=?", arrayOf(id))
    }

    @Synchronized
    fun setDuration(ctx: Context, id: String, durationMs: Long) {
        open(ctx).writableDatabase.update("transcripts", ContentValues().apply { put("duration_ms", durationMs) }, "id=?", arrayOf(id))
        updateMeta(ctx, id) { it.put("durationMs", durationMs) }
    }

    @Synchronized
    fun updateTitle(ctx: Context, id: String, title: String) {
        val db = open(ctx).writableDatabase
        db.update("transcripts", ContentValues().apply { put("title", title) }, "id=?", arrayOf(id))
        updateMeta(ctx, id) { it.put("title", title) }
        refreshSearch(ctx, id)
    }

    private fun writeAtomic(file: File, text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, ".${file.name}.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun deleteAiArtifacts(dir: File) {
        File(dir, "structured.md").delete()
        File(dir, "structured.partial.md").delete()
        Storage.deleteRecursively(File(dir, "ai"))
    }

    @Synchronized
    fun saveResult(
        ctx: Context, id: String, outcome: pro.netcraze.stenograf.engine.AsrOutcome,
        formatted: String, title: String, sourceUrl: String?, metrics: JSONObject,
    ) {
        val dir = Storage.transcriptDir(ctx, id).apply { mkdirs() }
        writeAtomic(File(dir, "original.md"), outcome.text)
        writeAtomic(File(dir, "formatted.md"), formatted)
        val segs = JSONArray()
        for (s in outcome.segments) segs.put(JSONObject().apply { put("startMs", s.startMs); put("endMs", s.endMs); put("text", s.text) })
        writeAtomic(File(dir, "segments.json"), segs.toString())
        val meta = JSONObject().apply {
            put("id", id); put("title", title); put("createdAt", System.currentTimeMillis())
            put("durationMs", outcome.durationMs); put("sourceUrl", sourceUrl ?: JSONObject.NULL)
            put("segmentation", outcome.mode.name); put("words", outcome.words.size)
            put("segments", outcome.segments.size); put("metrics", metrics)
        }
        writeAtomic(File(dir, "meta.json"), meta.toString(1))
        deleteAiArtifacts(dir)
        val db = open(ctx).writableDatabase
        val updated = db.update("transcripts", ContentValues().apply {
            put("status", "done"); put("duration_ms", outcome.durationMs); putNull("error")
            put("has_ai", 0); put("ai_state", "none"); put("ai_done", 0); put("ai_total", 0)
        }, "id=?", arrayOf(id))
        if (updated == 0) {
            Storage.deleteRecursively(dir)
            throw CancellationException("Расшифровка удалена")
        }
        refreshSearch(ctx, id)
    }

    /** Сохраняет готовый фрагмент оформления. Текст остаётся доступен, даже если задачу отменят или прервут. */
    @Synchronized
    fun saveAiProgress(ctx: Context, id: String, done: Int, total: Int, combinedText: String) {
        val db = open(ctx).writableDatabase
        var exists = false
        db.rawQuery("SELECT 1 FROM transcripts WHERE id=?", arrayOf(id)).use { exists = it.moveToFirst() }
        if (!exists) throw CancellationException("Расшифровка удалена")
        val dir = Storage.transcriptDir(ctx, id).apply { mkdirs() }
        writeAtomic(File(dir, "structured.partial.md"), combinedText)
        val updated = db.update("transcripts", ContentValues().apply {
            put("has_ai", 1); put("ai_state", "partial"); put("ai_done", done); put("ai_total", total)
        }, "id=?", arrayOf(id))
        if (updated == 0) throw CancellationException("Расшифровка удалена")
        updateMeta(ctx, id) { it.put("aiPartialDone", done).put("aiPartialTotal", total) }
        refreshSearch(ctx, id)
    }

    @Synchronized
    fun clearAiPartial(ctx: Context, id: String) {
        val dir = Storage.transcriptDir(ctx, id)
        val dirExists = dir.isDirectory
        if (dirExists) {
            File(dir, "structured.partial.md").delete()
            Storage.deleteRecursively(File(dir, "ai"))
        }
        val hasFinal = dirExists && File(dir, "structured.md").let { it.isFile && it.length() > 0 }
        val db = open(ctx).writableDatabase
        val values = if (hasFinal) ContentValues().apply {
            put("ai_state", "done"); put("ai_done", 0); put("ai_total", 0); put("has_ai", 1)
        } else ContentValues().apply {
            put("ai_state", "none"); put("ai_done", 0); put("ai_total", 0); put("has_ai", 0)
        }
        db.update("transcripts", values, "id=?", arrayOf(id))
        if (dirExists) {
            updateMeta(ctx, id) { it.remove("aiPartialDone"); it.remove("aiPartialTotal") }
            refreshSearch(ctx, id)
        }
    }

    @Synchronized
    fun saveAi(ctx: Context, id: String, aiText: String, aiModel: String, done: Int = 0, total: Int = 0) {
        val db = open(ctx).writableDatabase
        var exists = false
        db.rawQuery("SELECT 1 FROM transcripts WHERE id=?", arrayOf(id)).use { exists = it.moveToFirst() }
        if (!exists) throw CancellationException("Расшифровка удалена")
        val dir = Storage.transcriptDir(ctx, id).apply { mkdirs() }
        writeAtomic(File(dir, "structured.md"), aiText)
        // Сначала фиксируем готовый результат в БД, и только потом убираем partial/ai:
        // при убийстве процесса между шагами reconcile увидит done + structured.md.
        val updated = db.update("transcripts", ContentValues().apply {
            put("has_ai", 1); put("ai_state", "done"); put("status", "done")
            if (total > 0) { put("ai_done", total); put("ai_total", total) }
        }, "id=?", arrayOf(id))
        if (updated == 0) {
            Storage.deleteRecursively(dir)
            throw CancellationException("Расшифровка удалена")
        }
        File(dir, "structured.partial.md").delete()
        Storage.deleteRecursively(File(dir, "ai"))
        updateMeta(ctx, id) {
            it.put("aiModel", aiModel).put("aiAt", System.currentTimeMillis())
            it.remove("aiPartialDone"); it.remove("aiPartialTotal")
        }
        refreshSearch(ctx, id)
    }

    @Synchronized
    fun clearAi(ctx: Context, id: String) {
        val dir = Storage.transcriptDir(ctx, id)
        deleteAiArtifacts(dir)
        updateMeta(ctx, id) { it.remove("aiModel"); it.remove("aiAt"); it.remove("aiPartialDone"); it.remove("aiPartialTotal") }
        open(ctx).writableDatabase.update("transcripts", ContentValues().apply {
            put("has_ai", 0); put("ai_state", "none"); put("ai_done", 0); put("ai_total", 0)
        }, "id=?", arrayOf(id))
        refreshSearch(ctx, id)
    }

    private fun refreshSearch(ctx: Context, id: String) {
        val t = get(ctx, id) ?: return
        val text = buildString {
            append(t.title).append('\n').append(t.originalText).append('\n').append(t.formattedText)
            if (!t.aiText.isNullOrBlank()) append('\n').append(t.aiText)
        }.lowercase(Locale.ROOT).take(MAX_SEARCH_CHARS)
        open(ctx).writableDatabase.update("transcripts", ContentValues().apply { put("search_text", text) }, "id=?", arrayOf(id))
    }

    fun get(ctx: Context, id: String): Transcript? {
        val db = open(ctx).readableDatabase
        var b: TranscriptSummary? = null
        db.rawQuery("SELECT $SUMMARY_COLUMNS FROM transcripts WHERE id=?", arrayOf(id)).use { c ->
            if (c.moveToFirst()) b = readSummary(c)
        }
        val base = b ?: return null
        val dir = Storage.transcriptDir(ctx, id)
        val meta = runCatching { JSONObject(File(dir, "meta.json").readText(Charsets.UTF_8)) }.getOrElse { JSONObject() }
        val original = File(dir, "original.md").let { if (it.isFile) it.readText(Charsets.UTF_8) else "" }
        val formatted = File(dir, "formatted.md").let { if (it.isFile) it.readText(Charsets.UTF_8) else original }
        val finalFile = File(dir, "structured.md")
        val partialFile = File(dir, "structured.partial.md")
        val finalAi = if (finalFile.isFile && finalFile.length() > 0) finalFile.readText(Charsets.UTF_8) else null
        val partialAi = if (partialFile.isFile && partialFile.length() > 0) partialFile.readText(Charsets.UTF_8) else null
        val rebuilding = base.aiState == "partial" && finalAi != null && partialAi != null
        val (ai, state) = when {
            base.aiState == "done" && finalAi != null -> finalAi to "done"
            // При пересборке поверх готового текста старый structured.md остаётся видимым,
            // а прогресс новой версии хранится в partial/ai и продолжается по кнопке «Продолжить».
            base.aiState != "none" && partialAi != null -> (if (finalAi != null) finalAi else partialAi) to "partial"
            finalAi != null -> finalAi to "done"
            else -> null to "none"
        }
        val segs = ArrayList<AsrSegment>()
        runCatching {
            val arr = JSONArray(File(dir, "segments.json").readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                segs += AsrSegment(o.getLong("startMs"), o.getLong("endMs"), o.getString("text"))
            }
        }
        return Transcript(
            id = base.id, title = base.title, createdAt = base.createdAt, durationMs = base.durationMs,
            sourceType = base.sourceType, sourceName = base.sourceName,
            sourceUrl = if (!meta.has("sourceUrl") || meta.isNull("sourceUrl")) null else meta.optString("sourceUrl", null),
            status = base.status, originalText = original, formattedText = formatted, aiText = ai,
            aiState = state, aiDone = base.aiDone, aiTotal = base.aiTotal,
            segments = segs, metrics = meta.optJSONObject("metrics") ?: JSONObject(), error = base.error,
            aiRebuilding = rebuilding,
        )
    }

    @Synchronized
    private fun updateMeta(ctx: Context, id: String, change: (JSONObject) -> Unit) {
        val file = File(Storage.transcriptDir(ctx, id), "meta.json")
        val json = runCatching { if (file.isFile) JSONObject(file.readText(Charsets.UTF_8)) else JSONObject() }.getOrElse { JSONObject() }
        change(json)
        runCatching { writeAtomic(file, json.toString(1)) }
    }

    @Synchronized
    fun delete(ctx: Context, id: String) {
        val db = open(ctx).writableDatabase
        db.beginTransaction()
        try {
            db.delete("transcripts", "id=?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        Storage.deleteRecursively(Storage.transcriptDir(ctx, id))
        runCatching { db.execSQL("PRAGMA wal_checkpoint(TRUNCATE)") }
    }

    @Synchronized
    fun deleteAll(ctx: Context) {
        val db = open(ctx).writableDatabase
        db.beginTransaction()
        try { db.delete("transcripts", null, null); db.setTransactionSuccessful() } finally { db.endTransaction() }
        Storage.deleteRecursively(Storage.transcriptsDir(ctx))
        runCatching { db.execSQL("PRAGMA wal_checkpoint(TRUNCATE)") }
        runCatching { db.execSQL("VACUUM") }
    }

    fun metricsOf(ctx: Context, id: String): JSONObject {
        val file = File(Storage.transcriptDir(ctx, id), "meta.json")
        return runCatching { JSONObject(file.readText(Charsets.UTF_8)).optJSONObject("metrics") ?: JSONObject() }.getOrElse { JSONObject() }
    }

    @Synchronized
    fun putMetric(ctx: Context, id: String, key: String, value: Any?) {
        updateMeta(ctx, id) { meta ->
            val m = meta.optJSONObject("metrics") ?: JSONObject()
            m.put(key, value ?: JSONObject.NULL)
            meta.put("metrics", m)
        }
    }

    private fun assembleFromAi(aiDir: File): Triple<String, Int, Int>? {
        val st = runCatching { JSONObject(File(aiDir, "state.json").readText(Charsets.UTF_8)) }.getOrNull() ?: return null
        val done = st.optInt("done", 0)
        val total = st.optInt("chunks", 0)
        if (done <= 0) return null
        val parts = ArrayList<String>()
        for (i in 0 until done) {
            val f = File(aiDir, "chunk-%04d.md".format(i + 1))
            if (!f.isFile || f.length() == 0L) return null
            val t = f.readText(Charsets.UTF_8)
            if (t.isBlank()) return null
            parts += t
        }
        val combined = parts.joinToString("\n\n").trim()
        if (combined.isBlank()) return null
        return Triple(combined, done, total)
    }

    /** Приводит хранилище в согласованное состояние после сбоя/перезапуска. Вызывать при отсутствии активной обработки. */
    @Synchronized
    fun reconcile(ctx: Context): Int {
        var fixed = 0
        val dir = Storage.transcriptsDir(ctx)
        val idsOnDisk = dir.listFiles()?.filter { it.isDirectory }?.map { it.name }?.toSet().orEmpty()
        val known = list(ctx).map { it.id }.toSet()
        // Нет папки — нет расшифровки.
        for (id in known - idsOnDisk) { delete(ctx, id); fixed++ }
        // Незавершённые задачи после перезапуска не могут продолжаться.
        val db = open(ctx).writableDatabase
        fixed += db.update("transcripts", ContentValues().apply { put("status", "done"); putNull("error") }, "status='formatting'", null)
        val cv = ContentValues().apply { put("status", "error"); put("error", "Обработка была прервана") }
        fixed += db.update("transcripts", cv, "status IN ('queued','processing')", null)
        // Папки без записи в БД.
        for (id in idsOnDisk - list(ctx).map { it.id }.toSet()) { Storage.deleteRecursively(File(dir, id)); fixed++ }
        // Согласованность оформления: финальный structured.md, частичный structured.partial.md и папка ai.
        for (s in list(ctx)) {
            val tdir = Storage.transcriptDir(ctx, s.id)
            val finalFile = File(tdir, "structured.md")
            val partialFile = File(tdir, "structured.partial.md")
            val aiDir = File(tdir, "ai")
            val hasFinal = finalFile.isFile && finalFile.length() > 0
            val hasPartial = partialFile.isFile && partialFile.length() > 0
            var changed = false
            fun setAi(state: String, done: Int = 0, total: Int = 0) {
                val values = ContentValues().apply {
                    put("ai_state", state); put("has_ai", if (state == "none") 0 else 1)
                    put("ai_done", done); put("ai_total", total)
                }
                fixed += db.update("transcripts", values, "id=?", arrayOf(s.id))
                changed = true
            }
            when (s.aiState) {
                "done" -> {
                    if (!hasFinal) {
                        if (hasPartial) setAi("partial", s.aiDone, s.aiTotal)
                        else { setAi("none"); partialFile.delete(); Storage.deleteRecursively(aiDir) }
                    } else if (hasPartial || aiDir.exists()) {
                        // Финальный текст есть; незавершённая пересборка не нужна.
                        partialFile.delete(); Storage.deleteRecursively(aiDir); fixed++; changed = true
                    }
                }
                "partial" -> {
                    val rec = if (aiDir.exists()) assembleFromAi(aiDir) else null
                    if (hasFinal) {
                        val finalText = runCatching { finalFile.readText(Charsets.UTF_8).trim() }.getOrNull().orEmpty()
                        val newComplete = rec != null && (rec.second >= rec.third || rec.first.trim() == finalText)
                        if (newComplete) {
                            // Процесс убит после готовности всех фрагментов/записи structured.md, но до обновления БД.
                            val finalized = rec!!.first.trim() == finalText || runCatching { writeAtomic(finalFile, rec.first) }.isSuccess
                            if (finalized) {
                                setAi("done")
                                partialFile.delete(); Storage.deleteRecursively(aiDir)
                            }
                        } else if (rec != null && rec.second < rec.third) {
                            // Идёт пересборка поверх прежнего готового текста: сохраняем и structured.md, и прогресс в ai/.
                            var progressChanged = false
                            val savedPartial = if (partialFile.isFile) runCatching { partialFile.readText(Charsets.UTF_8).trim() }.getOrNull() else null
                            if (savedPartial != rec.first.trim()) {
                                partialFile.writeText(rec.first, Charsets.UTF_8); progressChanged = true
                            }
                            if (s.aiDone != rec.second || s.aiTotal != rec.third) {
                                setAi("partial", rec.second, rec.third); progressChanged = true
                            }
                            if (progressChanged) { fixed++; changed = true }
                        } else {
                            // Восстановить прогресс пересборки не из чего: готовый structured.md важнее.
                            setAi("done")
                            partialFile.delete(); Storage.deleteRecursively(aiDir)
                        }
                    } else if (!hasPartial) {
                        if (rec != null) {
                            partialFile.writeText(rec.first, Charsets.UTF_8)
                            if (s.aiDone != rec.second || s.aiTotal != rec.third) setAi("partial", rec.second, rec.third)
                            fixed++; changed = true
                        } else {
                            setAi("none"); Storage.deleteRecursively(aiDir)
                        }
                    } else if (rec != null && (s.aiDone != rec.second || s.aiTotal != rec.third)) {
                        setAi("partial", rec.second, rec.third)
                    }
                }
                else -> {
                    if (hasFinal) {
                        // Файл готового текста есть, а БД не успела обновиться — сохраняем результат.
                        setAi("done"); partialFile.delete(); Storage.deleteRecursively(aiDir)
                    } else {
                        val rec = if (aiDir.exists()) assembleFromAi(aiDir) else null
                        if (rec != null) {
                            partialFile.writeText(rec.first, Charsets.UTF_8)
                            setAi("partial", rec.second, rec.third)
                        } else if (hasPartial) {
                            // Текст цел, но state.json отсутствует: не удаляем его, продолжение начнётся заново.
                            setAi("partial", 0, 0)
                        } else if (aiDir.exists()) {
                            Storage.deleteRecursively(aiDir); fixed++; changed = true
                        }
                    }
                }
            }
            // Старый флаг has_ai держим синхронным.
            val now = summary(ctx, s.id)
            if (now != null) {
                val want = if (now.aiState != "none") 1 else 0
                val cur = db.rawQuery("SELECT has_ai FROM transcripts WHERE id=?", arrayOf(s.id)).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
                if (cur != want) { fixed += db.update("transcripts", ContentValues().apply { put("has_ai", want) }, "id=?", arrayOf(s.id)); changed = true }
                if (changed) {
                    updateMeta(ctx, s.id) { m ->
                        if (now.aiState == "partial" && now.aiTotal > 0) { m.put("aiPartialDone", now.aiDone); m.put("aiPartialTotal", now.aiTotal) }
                        else { m.remove("aiPartialDone"); m.remove("aiPartialTotal") }
                    }
                    refreshSearch(ctx, s.id)
                }
            }
        }
        return fixed
    }
}
