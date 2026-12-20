package pro.netcraze.stenograf.engine

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.InflaterInputStream

/**
 * Разворачивает gigaam_int8.weights.pack обратно в gigaam_int8.weights —
 * байт-в-байт в тот файл, который был на десктопе, и доказывает это SHA-256.
 *
 * Формат описан в шапке scripts/pack-weights.py (он его пишет, этот файл читает;
 * менять только вместе). Коротко: магия, заголовок «ключ значение» построчно,
 * затем один zlib-поток, в котором подряд лежат отрезки исходного файла: либо
 * как есть (raw), либо fp32-числа, ужатые до fp16 (f16) — их разворот обратно
 * в fp32 однозначен, потому что упаковщик берёт в f16 только те тензоры, где
 * каждое число в fp16 представимо точно.
 *
 * Этот файл не знает ничего про Android: ни ассетов, ни filesDir. Он
 * компилируется и в APK, и в android/tools, где PackCheck.kt прогоняет его на
 * десктопе против исходного файла весов — это и есть проверка «распаковка
 * даёт оригинал», сделанная до телефона.
 */
object WeightsPack {
    private val MAGIC = "DWPACK01".toByteArray(Charsets.US_ASCII)

    /** Что упаковщик записал в заголовок. */
    class Header(
        val originalName: String,
        val originalSize: Long,
        val originalSha256: String,
        /** длина потока до zlib — по нему считается прогресс */
        val payloadSize: Long,
        val segments: List<Segment>,
    )

    class Segment(val encoding: Encoding, val offsetInOriginal: Long, val lengthInOriginal: Long)

    enum class Encoding { RAW, F16 }

    class CorruptPackException(message: String) : RuntimeException(message)

    /** Читает магию и заголовок; поток остаётся на начале zlib-данных. */
    fun readHeader(input: InputStream): Header = try { readValidatedHeader(input) }
        catch (e: CorruptPackException) { throw e }
        catch (e: Exception) { throw CorruptPackException("Некорректный заголовок: ${e.message}") }

    private fun readValidatedHeader(input: InputStream): Header {
        val magic = readExactly(input, MAGIC.size)
        if (!magic.contentEquals(MAGIC)) throw CorruptPackException("это не .pack: магия не совпала")
        val lengthBytes = readExactly(input, 4)
        val headerLength = (lengthBytes[0].toInt() and 0xFF) or
            ((lengthBytes[1].toInt() and 0xFF) shl 8) or
            ((lengthBytes[2].toInt() and 0xFF) shl 16) or
            ((lengthBytes[3].toInt() and 0xFF) shl 24)
        if (headerLength <= 0 || headerLength > 1 shl 20) throw CorruptPackException("неправдоподобная длина заголовка $headerLength")
        val lines = String(readExactly(input, headerLength), Charsets.UTF_8).lines().filter { it.isNotBlank() }

        val values = HashMap<String, String>()
        val segments = ArrayList<Segment>()
        for (line in lines) {
            val key = line.substringBefore(' ')
            val value = line.substringAfter(' ')
            if (key == "segment") {
                val (encoding, offset, length) = value.split(' ')
                segments.add(Segment(
                    when (encoding) {
                        "raw" -> Encoding.RAW
                        "f16" -> Encoding.F16
                        else -> throw CorruptPackException("неизвестное кодирование отрезка: $encoding")
                    },
                    offset.toLong(), length.toLong(),
                ))
            } else {
                if (values.put(key, value) != null) throw CorruptPackException("повтор поля $key")
            }
        }
        fun need(key: String) = values[key] ?: throw CorruptPackException("в заголовке нет $key")
        val header = Header(
            originalName = need("original_name"),
            originalSize = need("original_size").toLong(),
            originalSha256 = need("original_sha256"),
            payloadSize = need("payload_size").toLong(),
            segments = segments,
        )
        validate(header)
        return header
    }

    private fun validate(header: Header) {
        fun valid(ok: Boolean, message: String) { if (!ok) throw CorruptPackException(message) }
        valid(header.originalName == "gigaam_int8.weights", "неожиданное имя весов")
        valid(header.originalSize in 1..(2L * 1024 * 1024 * 1024), "неправдоподобный размер весов")
        valid(header.originalSha256.matches(Regex("[0-9a-f]{64}")), "неверный SHA-256 в заголовке")
        var offset = 0L
        var payload = 0L
        valid(header.segments.isNotEmpty(), "нет отрезков")
        for (segment in header.segments) {
            valid(segment.offsetInOriginal == offset, "дыра или пересечение отрезков")
            valid(segment.lengthInOriginal > 0 && segment.lengthInOriginal <= header.originalSize - offset, "неверная длина отрезка")
            valid(segment.encoding != Encoding.F16 || segment.lengthInOriginal % 4 == 0L, "f16-отрезок не делится на 4")
            offset += segment.lengthInOriginal
            payload += segment.lengthInOriginal / if (segment.encoding == Encoding.F16) 2 else 1
        }
        valid(offset == header.originalSize, "отрезки не покрывают файл")
        valid(payload == header.payloadSize, "размер payload не совпал")
    }

    /**
     * Разворачивает поток (уже за заголовком) в [output] и возвращает SHA-256
     * записанного. Сравнить его с [Header.originalSha256] — обязанность
     * вызывающего: только он знает, что делать с файлом, если не совпало.
     *
     * [onProgress] получает число записанных байт исходного файла.
     */
    fun unpack(input: InputStream, header: Header, output: OutputStream, onProgress: (Long) -> Unit): String {
        validate(header)
        val inflater = java.util.zip.Inflater()
        val inflated = InflaterInputStream(input, inflater, 1 shl 16)
        try {
        val digest = MessageDigest.getInstance("SHA-256")
        val rawChunk = ByteArray(1 shl 20)          // 1 МиБ исходника за раз
        val f16Chunk = ByteArray(rawChunk.size / 2)  // тот же кусок в упакованном виде
        var written = 0L
        for (segment in header.segments) {
            var remaining = segment.lengthInOriginal
            while (remaining > 0) {
                val n = minOf(remaining, rawChunk.size.toLong()).toInt()
                when (segment.encoding) {
                    Encoding.RAW -> readExactly(inflated, rawChunk, n)
                    Encoding.F16 -> {
                        if (n % 4 != 0) throw CorruptPackException("f16-отрезок не делится на 4 байта")
                        readExactly(inflated, f16Chunk, n / 2)
                        halfBytesToFloatBytes(f16Chunk, n / 2, rawChunk)
                    }
                }
                output.write(rawChunk, 0, n)
                digest.update(rawChunk, 0, n)
                written += n
                remaining -= n
                onProgress(written)
            }
        }
        if (written != header.originalSize) {
            throw CorruptPackException("распаковалось $written байт, в заголовке ${header.originalSize}")
        }
        // Reading through EOF checks the zlib trailer/Adler checksum too.
        if (inflated.read() != -1) throw CorruptPackException("лишние данные в payload")
        return digest.digest().joinToString("") { "%02x".format(it) }
        } finally { inflater.end() }
    }

    /**
     * fp16 little-endian → fp32 little-endian, [count] входных байт → 2×[count] выходных.
     * Руками, а не через android.util.Half: этот код должен собираться на голой JVM.
     * Разбор битов fp16: 1 знак, 5 экспонента (смещение 15), 10 мантисса.
     */
    fun halfBytesToFloatBytes(half: ByteArray, count: Int, out: ByteArray) {
        var o = 0
        var i = 0
        while (i < count) {
            val bits = (half[i].toInt() and 0xFF) or ((half[i + 1].toInt() and 0xFF) shl 8)
            val f = java.lang.Float.floatToRawIntBits(halfBitsToFloat(bits))
            out[o] = f.toByte()
            out[o + 1] = (f shr 8).toByte()
            out[o + 2] = (f shr 16).toByte()
            out[o + 3] = (f shr 24).toByte()
            i += 2
            o += 4
        }
    }

    fun halfBitsToFloat(bits: Int): Float {
        val sign = (bits and 0x8000) shl 16
        val exponent = (bits shr 10) and 0x1F
        val mantissa = bits and 0x3FF
        return when (exponent) {
            // ноль и денормализованные: значение = mantissa · 2^-24, в fp32 это точно
            0 -> if (mantissa == 0) java.lang.Float.intBitsToFloat(sign)
                 else { val v = mantissa * 5.9604645E-8f; if (sign != 0) -v else v }
            // бесконечность и NaN
            0x1F -> java.lang.Float.intBitsToFloat(sign or 0x7F800000 or (mantissa shl 13))
            // обычное число: экспоненту пересмещаем с 15 на 127, мантиссу сдвигаем к 23 битам
            else -> java.lang.Float.intBitsToFloat(sign or ((exponent + 112) shl 23) or (mantissa shl 13))
        }
    }

    private fun readExactly(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        readExactly(input, buf, n)
        return buf
    }

    private fun readExactly(input: InputStream, buf: ByteArray, n: Int) {
        var got = 0
        while (got < n) {
            val r = input.read(buf, got, n - got)
            if (r < 0) throw EOFException("поток .pack кончился раньше времени: нужно $n байт, есть $got")
            got += r
        }
    }
}
