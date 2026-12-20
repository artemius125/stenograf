package pro.netcraze.stenograf.engine

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Лог-мел-фронтенд GigaAM. В ONNX-граф он не входит (там только энкодер и
 * голова), поэтому воспроизведён здесь один в один по torchaudio.MelSpectrogram
 * с теми параметрами, которые FeatureExtractor задаёт в config.json, и
 * умолчаниями torchaudio, которые он не переопределяет:
 *
 *   sample_rate 16000, n_fft 320, win_length 320, hop_length 160, center=false,
 *   n_mels 64, f_min 0, f_max 8000, power 2.0, norm=None, mel_scale="htk",
 *   окно — ханново ПЕРИОДИЧЕСКОЕ (torch.hann_window по умолчанию periodic=true,
 *   делитель n, а не n-1), затем log(clamp(x, 1e-9, 1e9)).
 *
 * Эталонная реализация на numpy и проверка против torch лежат в
 * scripts/mel_reference.py — расхождение по корпусу 2e-3 в лог-шкале.
 *
 * `push()` можно вызывать на растущем буфере: уже посчитанные мел-кадры не
 * меняются, поэтому каждый кадр вычисляется ровно один раз. Клавиатура сейчас
 * подаёт сюда целую запись после отпускания кнопки. Прямое ДПФ (320 точек — не
 * степень двойки, быстрой бабочки нет) делает повторный пересчёт заметным.
 */
class Mel {
    companion object {
        const val SR = 16000
        const val N_FFT = 320
        const val WIN = 320
        const val HOP = 160
        const val N_MELS = 64
        const val N_FREQS = N_FFT / 2 + 1        // 161

        private fun hzToMel(f: Double) = 2595.0 * log10(1.0 + f / 700.0)
        private fun melToHz(m: Double) = 700.0 * (Math.pow(10.0, m / 2595.0) - 1.0)
    }

    private val window = FloatArray(WIN) { (0.5 - 0.5 * cos(2.0 * PI * it / WIN)).toFloat() }

    /** Таблицы ДПФ: cosTab[k * WIN + n], sinTab[k * WIN + n]. ~400 КБ. */
    private val cosTab = FloatArray(N_FREQS * WIN)
    private val sinTab = FloatArray(N_FREQS * WIN)

    /** Банк фильтров, fb[k * N_MELS + m]. */
    private val fb = FloatArray(N_FREQS * N_MELS)

    init {
        for (k in 0 until N_FREQS) for (n in 0 until WIN) {
            val a = -2.0 * PI * k * n / N_FFT
            cosTab[k * WIN + n] = cos(a).toFloat()
            sinTab[k * WIN + n] = sin(a).toFloat()
        }
        // Треугольные фильтры, как в torchaudio.functional.melscale_fbanks(norm=None)
        val allFreqs = DoubleArray(N_FREQS) { it * (SR / 2).toDouble() / (N_FREQS - 1) }
        val mMin = hzToMel(0.0); val mMax = hzToMel((SR / 2).toDouble())
        val fPts = DoubleArray(N_MELS + 2) { melToHz(mMin + (mMax - mMin) * it / (N_MELS + 1)) }
        val fDiff = DoubleArray(N_MELS + 1) { fPts[it + 1] - fPts[it] }
        for (k in 0 until N_FREQS) for (m in 0 until N_MELS) {
            val down = -(fPts[m] - allFreqs[k]) / fDiff[m]
            val up = (fPts[m + 2] - allFreqs[k]) / fDiff[m + 1]
            fb[k * N_MELS + m] = max(0.0, min(down, up)).toFloat()
        }
    }

    /** Все посчитанные кадры, каждый — FloatArray(64). */
    val frames = ArrayList<FloatArray>()

    /** Сколько кадров уже посчитано; следующий начнётся с сэмпла frames.size * HOP. */
    val count: Int get() = frames.size

    fun reset() = frames.clear()

    /**
     * Кадры [from, to) в раскладке (64, T), как их ждёт вход графа `features`:
     * flat[c * T + i] — коэффициент c кадра from + i. Это копия: поток
     * распознавания снимает её под замком и дальше работает без него, а
     * frames тем временем могут сбросить под новую сессию.
     */
    fun features(from: Int, to: Int): FloatArray {
        // пустой диапазон (запись короче кадра, конец раньше начала) — пустой массив, не исключение
        val t = max(0, to - from)
        val flat = FloatArray(N_MELS * t)
        for (i in 0 until t) {
            val f = frames[from + i]
            for (c in 0 until N_MELS) flat[c * t + i] = f[c]
        }
        return flat
    }

    /**
     * Досчитывает кадры, которые целиком помещаются в первые [nSamples] сэмплов
     * массива [pcm]. Кадр f покрывает сэмплы [f*HOP, f*HOP + WIN).
     */
    fun push(pcm: FloatArray, nSamples: Int) {
        val power = FloatArray(N_FREQS)
        while (frames.size * HOP + WIN <= nSamples) {
            val off = frames.size * HOP
            for (k in 0 until N_FREQS) {
                var re = 0f; var im = 0f
                val base = k * WIN
                for (n in 0 until WIN) {
                    val x = pcm[off + n] * window[n]
                    re += x * cosTab[base + n]
                    im += x * sinTab[base + n]
                }
                power[k] = re * re + im * im
            }
            val mel = FloatArray(N_MELS)
            for (k in 0 until N_FREQS) {
                val p = power[k]
                if (p == 0f) continue
                val base = k * N_MELS
                for (m in 0 until N_MELS) mel[m] += p * fb[base + m]
            }
            for (m in 0 until N_MELS) {
                mel[m] = ln(mel[m].coerceIn(1e-9f, 1e9f))
            }
            frames.add(mel)
        }
    }
}
