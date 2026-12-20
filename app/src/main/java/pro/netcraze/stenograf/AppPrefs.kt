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

    /** Бэкенд Gemma: cpu | gpu | auto (GPU с откатом на CPU). */
    fun llmBackend(ctx: Context): String =
        prefs(ctx).getString("llm_backend", "cpu")?.takeIf { it in setOf("cpu", "gpu", "auto") } ?: "cpu"

    fun setLlmBackend(ctx: Context, value: String) {
        prefs(ctx).edit().putString("llm_backend", value).remove("llm_gpu_failed_sig").apply()
    }

    /** MTP / speculative decoding для Gemma 4 E2B. */
    fun llmMtp(ctx: Context): Boolean = prefs(ctx).getBoolean("llm_mtp", true)

    fun setLlmMtp(ctx: Context, enabled: Boolean) { prefs(ctx).edit().putBoolean("llm_mtp", enabled).apply() }

    /** Только для debug-сборки: остановиться после N фрагментов (0 — без лимита). */
    fun llmChunkLimit(ctx: Context): Int = prefs(ctx).getInt("llm_chunk_limit", 0)
    fun setLlmChunkLimit(ctx: Context, n: Int) { prefs(ctx).edit().putInt("llm_chunk_limit", n.coerceAtLeast(0)).apply() }

    fun lastLlmTokensPerSec(ctx: Context): Double = prefs(ctx).getFloat("llm_last_tps", 0f).toDouble()

    fun recordLlmSpeed(ctx: Context, tokensPerSec: Double) {
        if (tokensPerSec.isFinite() && tokensPerSec > 0) prefs(ctx).edit().putFloat("llm_last_tps", tokensPerSec.toFloat()).apply()
    }

    fun dismissedJob(ctx: Context) = prefs(ctx).getString("dismissed_job", null)
    fun setDismissedJob(ctx: Context, id: String?) {
        prefs(ctx).edit().apply { if (id == null) remove("dismissed_job") else putString("dismissed_job", id) }.apply()
    }
}
