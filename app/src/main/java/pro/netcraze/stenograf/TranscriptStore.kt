package pro.netcraze.stenograf

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import pro.netcraze.stenograf.engine.AsrSegment
import java.io.File
import java.time.Instant

data class TranscriptSummary(
    val id: String,
    val title: String,
    val createdAt: Long,
    val durationMs: Long,
    val sourceType: String,
    val sourceName: String,
    val status: String,
    val hasAi: Boolean,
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
    val segments: List<AsrSegment>,
    val metrics: JSONObject,
    val error: String?,
) {
    fun summary() = TranscriptSummary(id, title, createdAt, durationMs, sourceType, sourceName, status, !aiText.isNullOrBlank(), error)
}

private class Db(ctx: Context) : SQLiteOpenHelper(ctx, "transcripts.db", null, 1) {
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
                error TEXT
            )"""
        )
        db.execSQL("CREATE INDEX idx_transcripts_created ON transcripts(created_at DESC)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}
}

object TranscriptStore {
    private const val MAX_SEARCH_CHARS = 600_000

    @Volatile private var helper: Db? = null
    private fun open(ctx: Context): Db = helper ?: synchronized(this) { helper ?: Db(ctx.applicationContext).also { helper = it } }

    fun list(ctx: Context, query: String = ""): List<TranscriptSummary> {
        val db = open(ctx).readableDatabase
        val out = ArrayList<TranscriptSummary>()
        val q = query.trim().lowercase()
        val cursor = if (q.isEmpty()) {
            db.rawQuery("SELECT id,title,created_at,duration_ms,source_type,source_name,status,has_ai,error FROM transcripts ORDER BY created_at DESC", null)
        } else {
            val words = q.split(Regex("\\s+")).filter { it.isNotEmpty() }.take(8)
            val clause = words.joinToString(" AND ") { "search_text LIKE ?" }
            val args = words.map { "%$it%" }.toTypedArray()
            db.rawQuery(
                "SELECT id,title,created_at,duration_ms,source_type,source_name,status,has_ai,error FROM transcripts WHERE $clause ORDER BY created_at DESC",
                args
            )
        }
        cursor.use { c ->
            while (c.moveToNext()) {
                out += TranscriptSummary(
                    id = c.getString(0), title = c.getString(1), createdAt = c.getLong(2),
                    durationMs = c.getLong(3), sourceType = c.getString(4), sourceName = c.getString(5),
                    status = c.getString(6), hasAi = c.getInt(7) != 0, error = if (c.isNull(8)) null else c.getString(8)
                )
            }
        }
        return out
    }

    fun summary(ctx: Context, id: String): TranscriptSummary? =
        list(ctx).firstOrNull { it.id == id }

    fun create(ctx: Context, id: String, title: String, sourceType: String, sourceName: String, status: String = "queued"): TranscriptSummary {
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("id", id); put("title", title); put("created_at", now); put("duration_ms", 0)
            put("source_type", sourceType); put("source_name", sourceName); put("status", status)
            put("has_ai", 0); put("search_text", title.lowercase())
        }
        open(ctx).writableDatabase.insertOrThrow("transcripts", null, values)
        val dir = Storage.transcriptDir(ctx, id)
        dir.mkdirs()
        return TranscriptSummary(id, title, now, 0, sourceType, sourceName, status, false, null)
    }

    fun updateStatus(ctx: Context, id: String, status: String, error: String? = null, durationMs: Long? = null) {
        val values = ContentValues().apply { put("status", status); if (error != null) put("error", error) else putNull("error"); if (durationMs != null) put("duration_ms", durationMs) }
        open(ctx).writableDatabase.update("transcripts", values, "id=?", arrayOf(id))
    }

    fun setDuration(ctx: Context, id: String, durationMs: Long) {
        open(ctx).writableDatabase.update("transcripts", ContentValues().apply { put("duration_ms", durationMs) }, "id=?", arrayOf(id))
        updateMeta(ctx, id) { it.put("durationMs", durationMs) }
    }

    fun updateTitle(ctx: Context, id: String, title: String) {
        val db = open(ctx).writableDatabase
        db.update("transcripts", ContentValues().apply { put("title", title) }, "id=?", arrayOf(id))
        updateMeta(ctx, id) { it.put("title", title) }
        refreshSearch(ctx, id)
    }

    fun saveResult(
        ctx: Context, id: String, outcome: pro.netcraze.stenograf.engine.AsrOutcome,
        formatted: String, title: String, sourceUrl: String?, metrics: JSONObject,
    ) {
        val dir = Storage.transcriptDir(ctx, id).apply { mkdirs() }
        File(dir, "original.md").writeText(outcome.text, Charsets.UTF_8)
        File(dir, "formatted.md").writeText(formatted, Charsets.UTF_8)
        val segs = JSONArray()
        for (s in outcome.segments) segs.put(JSONObject().apply { put("startMs", s.startMs); put("endMs", s.endMs); put("text", s.text) })
        File(dir, "segments.json").writeText(segs.toString(), Charsets.UTF_8)
        val meta = JSONObject().apply {
            put("id", id); put("title", title); put("createdAt", System.currentTimeMillis())
            put("durationMs", outcome.durationMs); put("sourceUrl", sourceUrl ?: JSONObject.NULL)
            put("segmentation", outcome.mode.name); put("words", outcome.words.size)
            put("segments", outcome.segments.size); put("metrics", metrics)
        }
        File(dir, "meta.json").writeText(meta.toString(1), Charsets.UTF_8)
        val db = open(ctx).writableDatabase
        db.update("transcripts", ContentValues().apply {
            put("status", "done"); put("duration_ms", outcome.durationMs); putNull("error"); put("has_ai", 0)
        }, "id=?", arrayOf(id))
        refreshSearch(ctx, id)
    }

    fun saveAi(ctx: Context, id: String, aiText: String, aiModel: String) {
        val dir = Storage.transcriptDir(ctx, id).apply { mkdirs() }
        File(dir, "structured.md").writeText(aiText, Charsets.UTF_8)
        updateMeta(ctx, id) { it.put("aiModel", aiModel).put("aiAt", System.currentTimeMillis()) }
        open(ctx).writableDatabase.update("transcripts", ContentValues().apply { put("has_ai", 1); put("status", "done") }, "id=?", arrayOf(id))
        refreshSearch(ctx, id)
    }

    fun clearAi(ctx: Context, id: String) {
        val dir = Storage.transcriptDir(ctx, id)
        File(dir, "structured.md").delete()
        updateMeta(ctx, id) { it.remove("aiModel"); it.remove("aiAt") }
        open(ctx).writableDatabase.update("transcripts", ContentValues().apply { put("has_ai", 0) }, "id=?", arrayOf(id))
        refreshSearch(ctx, id)
    }

    private fun refreshSearch(ctx: Context, id: String) {
        val t = get(ctx, id) ?: return
        val text = buildString {
            append(t.title).append('\n').append(t.originalText).append('\n').append(t.formattedText)
            if (!t.aiText.isNullOrBlank()) append('\n').append(t.aiText)
        }.lowercase().take(MAX_SEARCH_CHARS)
        open(ctx).writableDatabase.update("transcripts", ContentValues().apply { put("search_text", text) }, "id=?", arrayOf(id))
    }

    fun get(ctx: Context, id: String): Transcript? {
        val db = open(ctx).readableDatabase
        var base: TranscriptSummary? = null
        db.rawQuery("SELECT id,title,created_at,duration_ms,source_type,source_name,status,has_ai,error FROM transcripts WHERE id=?", arrayOf(id)).use { c ->
            if (c.moveToFirst()) base = TranscriptSummary(
                c.getString(0), c.getString(1), c.getLong(2), c.getLong(3), c.getString(4), c.getString(5), c.getString(6), c.getInt(7) != 0, if (c.isNull(8)) null else c.getString(8)
            )
        }
        val b = base ?: return null
        val dir = Storage.transcriptDir(ctx, id)
        val meta = runCatching { JSONObject(File(dir, "meta.json").readText(Charsets.UTF_8)) }.getOrElse { JSONObject() }
        val original = File(dir, "original.md").let { if (it.isFile) it.readText(Charsets.UTF_8) else "" }
        val formatted = File(dir, "formatted.md").let { if (it.isFile) it.readText(Charsets.UTF_8) else original }
        val ai = File(dir, "structured.md").let { if (it.isFile) it.readText(Charsets.UTF_8) else null }
        val segs = ArrayList<AsrSegment>()
        runCatching {
            val arr = JSONArray(File(dir, "segments.json").readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                segs += AsrSegment(o.getLong("startMs"), o.getLong("endMs"), o.getString("text"))
            }
        }
        return Transcript(
            id = b.id, title = b.title, createdAt = b.createdAt, durationMs = b.durationMs,
            sourceType = b.sourceType, sourceName = b.sourceName,
            sourceUrl = if (!meta.has("sourceUrl") || meta.isNull("sourceUrl")) null else meta.optString("sourceUrl", null),
            status = b.status, originalText = original, formattedText = formatted, aiText = ai,
            segments = segs, metrics = meta.optJSONObject("metrics") ?: JSONObject(), error = b.error
        )
    }

    private fun updateMeta(ctx: Context, id: String, change: (JSONObject) -> Unit) {
        val file = File(Storage.transcriptDir(ctx, id), "meta.json")
        val json = runCatching { if (file.isFile) JSONObject(file.readText(Charsets.UTF_8)) else JSONObject() }.getOrElse { JSONObject() }
        change(json)
        runCatching { file.parentFile?.mkdirs(); file.writeText(json.toString(1), Charsets.UTF_8) }
    }

    fun delete(ctx: Context, id: String) {
        val db = open(ctx).writableDatabase
        db.beginTransaction()
        try {
            db.delete("transcripts", "id=?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        Storage.deleteRecursively(Storage.transcriptDir(ctx, id))
    }

    fun deleteAll(ctx: Context) {
        val db = open(ctx).writableDatabase
        db.beginTransaction()
        try { db.delete("transcripts", null, null); db.setTransactionSuccessful() } finally { db.endTransaction() }
        Storage.deleteRecursively(Storage.transcriptsDir(ctx))
    }

    fun metricsOf(ctx: Context, id: String): JSONObject {
        val file = File(Storage.transcriptDir(ctx, id), "meta.json")
        return runCatching { JSONObject(file.readText(Charsets.UTF_8)).optJSONObject("metrics") ?: JSONObject() }.getOrElse { JSONObject() }
    }

    fun putMetric(ctx: Context, id: String, key: String, value: Any?) {
        updateMeta(ctx, id) { meta ->
            val m = meta.optJSONObject("metrics") ?: JSONObject()
            m.put(key, value ?: JSONObject.NULL)
            meta.put("metrics", m)
        }
    }

    /** Приводит хранилище в согласованное состояние после сбоя/перезапуска. Вызывать при отсутствии активной обработки. */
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
        return fixed
    }
}
