package pro.netcraze.stenograf.engine

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import kotlin.math.sin

/** Local first-run kernel benchmark, no microphone/audio/text and no network. */
object CpuTuning {
    private const val SCHEMA = "ort131-gigaam-v4-cpu-v2"
    const val BUDGET_MS = 12_000L
    private const val FRAMES = 400
    fun cores() = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    internal fun candidates(available: Int) = listOf(2,1,4,6,available).filter { it in 1..available }.distinct()
    internal fun choose(measured: Map<Int,Long>, cpuCosts: Map<Int,Long>): Int {
        val fastest = measured.values.minOrNull()!!
        // Пакетная расшифровка длинная: при близкой скорости выбираем больше потоков, а не экономию батареи.
        return measured.filterValues { it <= fastest*1.05 }.keys.maxOrNull()!!
    }
    internal fun signature() = "$SCHEMA:${Build.FINGERPRINT}:${cores()}"
    fun selected(ctx: Context): Int? = AppSettings.prefs(ctx).let {
        if (it.getString("cpu_signature",null) == signature())
            it.getInt("cpu_threads",0).takeIf { n -> n in 1..cores() } else null
    }
    fun summary(ctx: Context) = selected(ctx)?.let { "Авто · $it из ${cores()} потоков" }
        ?: "Авто · подбор при первой расшифровке"
    fun reset(ctx: Context) = AppSettings.prefs(ctx).edit().remove("cpu_signature").remove("cpu_threads").remove("cpu_measurements")
        .remove("recognition_speed_signature").remove("recognition_ms_per_second")
        .remove("recognition_chars_per_second").remove("recognition_chars_per_audio_second")
        .remove("cpu_tuning_retry_after").apply()
    /** Numeric timings only; first estimate comes from the existing CPU benchmark. */
    fun estimatedMsPerSecond(ctx: Context): Double? {
        val prefs = AppSettings.prefs(ctx)
        if(prefs.getString("recognition_speed_signature",null) == signature()) {
            val throughput = prefs.getFloat("recognition_chars_per_second",0f).toDouble()
            val density = prefs.getFloat("recognition_chars_per_audio_second",0f).toDouble()
            if(throughput.isFinite() && density.isFinite() && throughput > 0 && density > 0)
                return density*1000.0/throughput
            val rate = prefs.getFloat("recognition_ms_per_second",0f).toDouble()
            if(rate.isFinite() && rate > 0) return rate
        }
        val threads = selected(ctx) ?: return null
        val line = prefs.getString("cpu_measurements","").orEmpty().lineSequence()
            .firstOrNull { it.startsWith("$threads поток(а): ") } ?: return null
        val seconds = prefs.getInt("cpu_benchmark_frames",1000)/100.0
        return line.substringAfter(": ").substringBefore(" мс").toDoubleOrNull()?.div(seconds)?.takeIf { it > 0 }
    }
    fun recordDecodeSpeed(ctx: Context, audioMs: Long, wallMs: Long, characters: Int) {
        if(audioMs <= 0 || wallMs <= 0) return
        val observed = wallMs*1000.0/audioMs
        val previous = estimatedMsPerSecond(ctx)
        val rate = previous?.let { it*0.7+observed*0.3 } ?: observed
        val prefs = AppSettings.prefs(ctx)
        val sameDevice = prefs.getString("recognition_speed_signature",null) == signature()
        val edit = prefs.edit().putString("recognition_speed_signature",signature())
            .putFloat("recognition_ms_per_second",rate.toFloat())
        if(characters > 0) {
            fun average(key: String, sample: Float): Float = prefs.getFloat(key,0f).takeIf { sameDevice && it > 0 }
                ?.let { it*0.7f+sample*0.3f } ?: sample
            edit.putFloat("recognition_chars_per_second",average("recognition_chars_per_second",characters*1000f/wallMs))
                .putFloat("recognition_chars_per_audio_second",average("recognition_chars_per_audio_second",characters*1000f/audioMs))
        }
        edit.apply()
    }
    fun openRecognizer(ctx: Context): Recognizer {
        val threads = selected(ctx) ?: minOf(4, cores())
        return Recognizer(ModelInstaller.target(ctx).absolutePath, ModelInstaller.vocabulary(ctx), threads, noOpt = true)
    }

    @Synchronized fun prepare(ctx: Context, cancelled: () -> Boolean, status: (String) -> Unit) {
        if (selected(ctx) != null) return
        val path = ModelInstaller.target(ctx).absolutePath
        val vocab = ModelInstaller.vocabulary(ctx)
        val count = cores()
        val power = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        fun checkConditions() {
            check(!power.isPowerSaveMode) { "Выключите энергосбережение и повторите подготовку." }
            check(Build.VERSION.SDK_INT < 29 || power.currentThermalStatus < PowerManager.THERMAL_STATUS_MODERATE) {
                "Дайте устройству остыть и повторите подготовку."
            }
        }
        checkConditions()
        val candidates = candidates(count)
        // 4 s of valid-shaped log-mel input. Values are generated math, never
        // personal speech; graph shapes/cost match the real recognition path.
        val frames = FRAMES
        val features = FloatArray(Mel.N_MELS*frames) { i -> (-8.0+3.0*sin(i*0.017)).toFloat() }
        val measured = linkedMapOf<Int,Long>()
        val cpuCosts = linkedMapOf<Int,Long>()
        val watchdog = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task,"cpu-tuning-deadline").apply { isDaemon = true }
        }
        try {
        for ((index,n) in candidates.withIndex()) {
            if (cancelled()) throw java.util.concurrent.CancellationException("Отменено")
            status("Проверяем процессор · вариант ${index+1}/${candidates.size}")
            val r = Recognizer(path,vocab,n,noOpt = true)
            val budgetStarted = SystemClock.elapsedRealtime()
            try {
                val options = ai.onnxruntime.OrtSession.RunOptions()
                val guard = Any(); var open = true
                val stop = watchdog.scheduleAtFixedRate({
                    if(cancelled() || SystemClock.elapsedRealtime()-budgetStarted >= BUDGET_MS)
                        synchronized(guard) { if(open) options.setTerminate(true) }
                },0,40,java.util.concurrent.TimeUnit.MILLISECONDS)
                try {
                r.labels(features,frames,options) // allocation/cache warmup excluded
                val times = ArrayList<Long>(); val cpu = ArrayList<Long>()
                repeat(2) {
                    if(times.isNotEmpty() && SystemClock.elapsedRealtime()-budgetStarted >= BUDGET_MS) return@repeat
                    if (cancelled()) throw java.util.concurrent.CancellationException("Отменено")
                    val start = SystemClock.elapsedRealtimeNanos(); val c = android.os.Process.getElapsedCpuTime()
                    r.labels(features,frames,options)
                    times.add((SystemClock.elapsedRealtimeNanos()-start)/1_000_000)
                    cpu.add(android.os.Process.getElapsedCpuTime()-c)
                }
                if(times.isNotEmpty()) {
                    measured[n] = times.sorted()[times.size/2]; cpuCosts[n] = cpu.sorted()[cpu.size/2]
                }
                } finally {
                    stop.cancel(false)
                    synchronized(guard) { open = false; options.close() }
                }
            } catch(e: ai.onnxruntime.OrtException) {
                if(cancelled()) throw java.util.concurrent.CancellationException("Загрузка отменена")
                if(SystemClock.elapsedRealtime()-budgetStarted < BUDGET_MS) throw e
            } finally { r.close() }
        }
        } finally { watchdog.shutdownNow() }
        if (cancelled()) throw java.util.concurrent.CancellationException("Отменено")
        checkConditions()
        // Within 5% of the fastest wall time, prefer less CPU work/battery use.
        // Each candidate gets its own inference deadline; opening the model is excluded.
        // A timed-out candidate does not prevent the remaining configurations from running.
        val chosen = if (measured.isEmpty()) minOf(2,count) else choose(measured,cpuCosts)
        AppSettings.prefs(ctx).edit()
            .putString("cpu_signature",signature()).putInt("cpu_threads",chosen)
            .putInt("cpu_benchmark_frames",frames)
            .putString("cpu_measurements",measured.entries.joinToString("\n") { "${it.key} поток(а): ${it.value} мс" }).apply()
    }
}
