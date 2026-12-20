package pro.netcraze.stenograf

import android.content.Context
import pro.netcraze.stenograf.engine.SegmentationMode

object AppPrefs {
    fun prefs(ctx: Context) = ctx.getSharedPreferences("stenograf", Context.MODE_PRIVATE)

    fun segmentation(ctx: Context): SegmentationMode =
        runCatching { SegmentationMode.valueOf(prefs(ctx).getString("segmentation", "WINDOWS_22S") ?: "WINDOWS_22S") }
            .getOrDefault(SegmentationMode.WINDOWS_22S)

    fun setSegmentation(ctx: Context, mode: SegmentationMode) {
        prefs(ctx).edit().putString("segmentation", mode.name).apply()
    }

    /** Число потоков Gemma; на 8-ядерном телефоне разумный компромисс — 4. */
    fun llmThreads(ctx: Context): Int {
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        return prefs(ctx).getInt("llm_threads", 0).takeIf { it in 1..cores } ?: minOf(4, cores)
    }

    fun setLlmThreads(ctx: Context, n: Int) { prefs(ctx).edit().putInt("llm_threads", n).apply() }

    fun dismissedJob(ctx: Context) = prefs(ctx).getString("dismissed_job", null)
    fun setDismissedJob(ctx: Context, id: String?) {
        prefs(ctx).edit().apply { if (id == null) remove("dismissed_job") else putString("dismissed_job", id) }.apply()
    }
}
