package pro.netcraze.stenograf.engine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * GigaAM-v4 CTC E2E inference with the offline encoder and punctuated head.
 * The 64-channel log-mel input produces one output frame per four mel frames
 * (40 ms). The head has 145 character tokens and a final CTC blank class.
 * Vocabulary lines keep literal spaces. The desktop tools can also decode
 * the earlier SentencePiece vocabulary, which uses ▁ as its word boundary.
 */
class Recognizer(
    modelPath: String,
    private val pieces: List<String>,
    threads: Int = 2,
    ep: String = "cpu",
    /** Сохранить оптимизированный граф сюда (веса — рядом, под именем [OPTIMIZED_WEIGHTS]). Только для инструментов. */
    optimizedOut: String? = null,
    /** Граф уже оптимизирован: не оптимизировать повторно (так и устроен граф, лежащий в ассетах). */
    noOpt: Boolean = false,
    /**
     * Быстрый старт: параллельный режим исполнения без планирования повторного использования
     * памяти. Сессия открывается в ≈3 раза быстрее, метки те же (проверено побитно по логитам),
     * но сами прогоны медленнее — поэтому после неё в фоне открывается обычная ([upgrade]).
     */
    fast: Boolean = false,
) {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment().also { it.setTelemetry(false) }
    @Volatile private var session: OrtSession
    private var closed = false

    val blankId = pieces.size

    /** Длительность самого первого labels() после открытия сессии; -1 — ещё не было. */
    @Volatile var firstLabelsMs = -1L
        private set

    init {
        session = createSession(env, modelPath, threads, ep, optimizedOut, noOpt, fast)
    }

    /**
     * Открыть обычную (последовательную) сессию той же модели и подменить ею текущую.
     * Долгий шаг идёт вне блокировки, подмена — внутри: идущий прогон дожидается, следующий
     * уже на новой сессии. Если распознаватель успели закрыть, новая сессия закрывается.
     * Возвращает время открытия, мс; -1 — распознаватель уже закрыт.
     */
    fun upgrade(modelPath: String, threads: Int, noOpt: Boolean): Long {
        val began = System.nanoTime()
        if (synchronized(this) { closed }) return -1
        val fresh = createSession(env, modelPath, threads, "cpu", null, noOpt, false)
        val ms = (System.nanoTime() - began) / 1_000_000
        val old = synchronized(this) {
            if (closed) null else session.also { session = fresh }
        }
        if (old == null) { fresh.close(); return -1 }
        old.close()
        return ms
    }

    fun resetFirstLabels() { firstLabelsMs = -1 }

    /** Аргмакс по кадрам энкодера для мел-кадров [from, to). Удобная обёртка для tools и бенчмарка. */
    fun labels(mel: Mel, from: Int, to: Int): IntArray = labels(mel.features(from, to), to - from)

    /**
     * Аргмакс по кадрам энкодера. [features] — раскладка (64, T) из Mel.features().
     *
     * synchronized по объекту: сам ORT переживает параллельные run(), но не
     * run() одновременно с close() — а close() зовётся из onDestroy службы,
     * пока поток распознавания может ещё доделывать фразу.
     */
    @Synchronized
    fun labels(features: FloatArray, t: Int, runOptions: OrtSession.RunOptions? = null): IntArray {
        if (t < 16) return IntArray(0)
        val began = if (firstLabelsMs < 0) System.nanoTime() else 0L
        try { return runLabels(features, t, runOptions) }
        finally { if (began != 0L) firstLabelsMs = (System.nanoTime() - began) / 1_000_000 }
    }

    private fun runLabels(features: FloatArray, t: Int, runOptions: OrtSession.RunOptions?): IntArray {
        OnnxTensor.createTensor(env, FloatBuffer.wrap(features), longArrayOf(1, Mel.N_MELS.toLong(), t.toLong())).use { ft ->
            OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(t.toLong())), longArrayOf(1)).use { lt ->
                session.run(mapOf("features" to ft, "feature_lengths" to lt),runOptions).use { res ->
                    @Suppress("UNCHECKED_CAST")
                    val logits = (res[0].value as Array<Array<FloatArray>>)[0]
                    val outLen = (res[1].value as IntArray)[0]
                    check(outLen in 0..logits.size && logits.firstOrNull()?.size == blankId + 1) {
                        "Размер выхода модели не совпадает со словарём"
                    }
                    val out = IntArray(outLen)
                    for (i in 0 until outLen) {
                        val row = logits[i]
                        var best = 0; var bestV = row[0]
                        for (c in 1 until row.size) if (row[c] > bestV) { bestV = row[c]; best = c }
                        out[i] = best
                    }
                    return out
                }
            }
        }
    }

    /** CTC-схлопывание: (токен, кадр энкодера). */
    fun collapse(lab: IntArray): List<Pair<Int, Int>> {
        val out = ArrayList<Pair<Int, Int>>()
        for (i in lab.indices) {
            val t = lab[i]
            if (t != blankId && (i == 0 || t != lab[i - 1])) out.add(t to i)
        }
        return out
    }

    fun text(toks: List<Pair<Int, Int>>): String =
        toks.joinToString("") { pieces[it.first] }.replace('▁', ' ').trimStart()

    /** Мел-кадры [from, to) -> текст. */
    fun transcribe(mel: Mel, from: Int, to: Int): String = text(collapse(labels(mel, from, to)))

    /** Признаки (64, T) из Mel.features() -> текст. */
    fun transcribe(features: FloatArray, t: Int): String = text(collapse(labels(features, t)))

    /** Exact digital silence can produce spurious tokens in v4; skip that window. */
    fun decodeWindow(mel: Mel, pcm: FloatArray): List<TimedWord>? {
        if (pcm.all { it == 0f }) return null
        mel.reset()
        mel.push(pcm, pcm.size)
        return words(mel.features(0, mel.count), mel.count)
    }

    /** Decode words with CTC emission times, relative to this audio window. */
    fun words(features: FloatArray, t: Int): List<TimedWord> {
        return timedWords(labels(features, t))
    }

    fun timedWords(lab: IntArray): List<TimedWord> {
        val result = ArrayList<TimedWord>()
        val word = StringBuilder()
        var start = 0.0
        var end = 0.0
        fun flush() {
            if (word.isNotEmpty()) result.add(TimedWord(word.toString(), start, end))
            word.setLength(0)
        }
        for (i in lab.indices) {
            val id = lab[i]
            if (id == blankId || (i > 0 && id == lab[i - 1])) continue
            var last = i
            while (last + 1 < lab.size && lab[last + 1] == id) last++
            for (c in pieces[id]) {
                if (c == '▁' || c.isWhitespace()) flush()
                else {
                    if (word.isEmpty()) start = i * 0.04
                    word.append(c)
                    end = (last + 1) * 0.04
                }
            }
        }
        flush()
        return result
    }

    @Synchronized
    fun close() { if (closed) return; closed = true; session.close() }

    companion object {
        /** Имя внешних весов, которое ORT пишет рядом с оптимизированным графом. */
        const val OPTIMIZED_WEIGHTS = "opt.weights"

        private fun createSession(
            env: OrtEnvironment, modelPath: String, threads: Int, ep: String,
            optimizedOut: String?, noOpt: Boolean, fast: Boolean,
        ): OrtSession = OrtSession.SessionOptions().use { opts ->
            // Android passes the result of CpuTuning's local benchmark. JVM tools
            // may still request an explicit count for reproducible comparisons.
            opts.setIntraOpNumThreads(threads)
            opts.setInterOpNumThreads(if (fast) 2 else 1)
            // Работа рваная — запись раз в несколько секунд, — и арена аллокатора
            // тут только держит память между проходами, не давая выигрыша по
            // скорости (замерено: 54 против 55 мс на трёх секундах аудио).
            opts.setCPUArenaAllocator(false)
            if (noOpt) opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT)
            // Предупаковка весов матриц — на всех потоках пула. Ключ есть в
            // onnxruntime_session_options_config_keys.h (ORT 1.31); числа не меняет.
            opts.addConfigEntry("session.prepack.enable_parallel", "1")
            // Планирование повторного использования памяти в последовательном режиме
            // занимает ≈2,7 с из ≈3,5 с открытия (граф ≈3000 узлов); параллельный режим
            // его пропускает. Выключать предупаковку (session.disable_prepacking) нельзя:
            // на x86 она меняет логиты (проверено), а на телефоне замедляет прогоны на 25 %.
            if (fast) opts.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.PARALLEL)
            if (optimizedOut != null) {
                // Ключи сверены с onnxruntime_session_options_config_keys.h (ORT 1.31).
                opts.setOptimizedModelFilePath(optimizedOut)
                opts.addConfigEntry("session.optimized_model_external_initializers_file_name", OPTIMIZED_WEIGHTS)
                opts.addConfigEntry("session.optimized_model_external_initializers_min_size_in_bytes", "1024")
            }
            when (ep) {
                // XNNPACK и NNAPI проверялись раньше и проиграли: XNNPACK не быстрее обычного
                // CPU-провайдера (разброс между прогонами одной конфигурации больше разницы),
                // NNAPI на Snapdragon 765G медленнее в десять раз. Ветки оставлены только для замеров.
                "xnnpack" -> try {
                    opts.addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
                } catch (e: Throwable) {
                    // не android.util.Log: этот класс компилируется и на голой JVM
                    System.err.println("XNNPACK недоступен, остаюсь на CPU: ${e.message}")
                }
                "nnapi" -> opts.addNnapi()
            }
            env.createSession(modelPath, opts)
        }
    }
}
