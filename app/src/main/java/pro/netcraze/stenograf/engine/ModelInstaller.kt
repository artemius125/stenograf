package pro.netcraze.stenograf.engine

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

/** Immutable model bundles, published only after every file has been verified.
 * Graph, vocabulary and original weights identify a bundle together.
 * An interrupted install cannot replace the bundle an ASR session is using.
 */
object ModelInstaller {
    const val MODEL_NAME = "gigaam_int8.onnx"
    const val WEIGHTS_NAME = "gigaam_int8.weights"
    const val PACK_ASSET = "gigaam_int8.weights.pack"
    private const val VOCAB_NAME = "vocab.txt"
    private data class Identity(
        val id: String, val graphSha: String, val vocabSha: String,
        val graphSize: Long, val vocabSize: Long, val weightsSize: Long, val weightsSha: String,
    )
    private const val IDENTITY_KEY = "model_identity"
    @Volatile private var cachedIdentity: Identity? = null

    fun packHeader(ctx: Context): WeightsPack.Header = ctx.assets.open(PACK_ASSET).use { WeightsPack.readHeader(it) }
    fun packedSize(ctx: Context): Long = ctx.assets.openFd(PACK_ASSET).use { it.length }
    private fun hash(input: java.io.InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = ByteArray(1 shl 20)
        while (true) { val n = input.read(bytes); if (n < 0) break; if (n > 0) digest.update(bytes, 0, n) }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
    private fun hash(file: File): String = file.inputStream().use { hash(it) }
    private class Counted(val input: java.io.InputStream) : java.io.InputStream() {
        var count = 0L
        override fun read(): Int = input.read().also { if (it >= 0) count++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int = input.read(b, off, len).also { if (it > 0) count += it }
        override fun close() = input.close()
    }
    /** Ключ кэша идентичности: меняется только при обновлении APK. */
    private fun apkKey(ctx: Context): String? = try {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        @Suppress("DEPRECATION") "${info.lastUpdateTime}/${info.versionCode}"
    } catch (_: Exception) { null }

    private fun identity(ctx: Context): Identity {
        cachedIdentity?.let { return it }
        val key = apkKey(ctx)
        val prefs = AppSettings.prefs(ctx)
        if (key != null) {
            val p = prefs.getString(IDENTITY_KEY, null)?.split('|')
            if (p != null && p.size == 8 && p[0] == key) {
                val sizes = p.subList(4, 7).map { it.toLongOrNull() }
                if (sizes.none { it == null })
                    return Identity(p[1], p[2], p[3], sizes[0]!!, sizes[1]!!, sizes[2]!!, p[7]).also { cachedIdentity = it }
            }
        }
        val header = packHeader(ctx)
        val graphIn = Counted(ctx.assets.open(MODEL_NAME)); val graph = graphIn.use { hash(it) }
        val vocabIn = Counted(ctx.assets.open(VOCAB_NAME)); val vocab = vocabIn.use { hash(it) }
        val id = (graph + vocab + header.originalSha256).byteInputStream().use(::hash)
        val result = Identity(id, graph, vocab, graphIn.count, vocabIn.count, header.originalSize, header.originalSha256)
        if (key != null) prefs.edit().putString(IDENTITY_KEY, listOf(key, id, graph, vocab,
            result.graphSize, result.vocabSize, result.weightsSize, header.originalSha256).joinToString("|")).apply()
        cachedIdentity = result
        return result
    }
    private fun directory(ctx: Context) = File(File(ctx.filesDir, "models"), identity(ctx).id)
    fun target(ctx: Context) = File(directory(ctx), MODEL_NAME)
    fun vocabulary(ctx: Context): List<String> = File(directory(ctx), VOCAB_NAME).readLines()

    fun isInstalled(ctx: Context): Boolean = try {
        val info = identity(ctx)
        val dir = directory(ctx)
        File(dir, "verified").readText() == info.id &&
            File(dir, WEIGHTS_NAME).length() == info.weightsSize &&
            File(dir, MODEL_NAME).isFile && File(dir, VOCAB_NAME).isFile
    } catch (_: Exception) { false }

    /** Full check on model loading and explicit diagnostics, not on each UI frame. */
    @Synchronized fun verifyInstalled(ctx: Context): Boolean = try {
        if (!isInstalled(ctx)) false else {
            val info = identity(ctx); val dir = directory(ctx)
            hash(File(dir, WEIGHTS_NAME)) == info.weightsSha &&
                hash(File(dir, MODEL_NAME)) == info.graphSha && hash(File(dir, VOCAB_NAME)) == info.vocabSha
        }
    } catch (_: Exception) { false }

    /** Remove only superseded, previously verified model bundles. The caller holds the install lock. */
    private fun pruneVerifiedModels(root: File, active: File) {
        val bundleName = Regex("[0-9a-f]{64}")
        val modelFiles = setOf(MODEL_NAME, WEIGHTS_NAME, VOCAB_NAME, "verified")
        root.listFiles().orEmpty().filter { dir ->
            dir != active && bundleName.matches(dir.name) && dir.isDirectory && !Files.isSymbolicLink(dir.toPath())
        }.forEach { dir ->
            try {
                val files = dir.listFiles()?.toList() ?: return@forEach
                if (files.any { it.name !in modelFiles } ||
                    files.any { !it.isFile || Files.isSymbolicLink(it.toPath()) }) return@forEach
                val marker = File(dir, "verified")
                if (marker.length() != 64L || marker.readText() != dir.name) return@forEach
                // Delete the marker last so a temporarily failed deletion can be retried.
                if (files.filter { it != marker }.all { it.delete() }) {
                    marker.delete()
                    dir.delete()
                }
            } catch (e: java.io.IOException) {
                android.util.Log.w("StenografModel", "Cannot prune obsolete model bundle", e)
            }
        }
    }

    /** Быстрая проверка для холодного старта: маркер, размеры, наличие файлов. Без чтения весов. */
    @Synchronized fun verifyForUse(ctx: Context): Boolean = try {
        if (!isInstalled(ctx)) false else {
            val info = identity(ctx); val dir = directory(ctx)
            File(dir, MODEL_NAME).length() == info.graphSize && File(dir, VOCAB_NAME).length() == info.vocabSize
        }
    } catch (_: Exception) { false }

    /** Движок не открыл сессию: полная сверка; при несовпадении снять маркер, чтобы старт переустановил комплект. */
    @Synchronized fun invalidateIfCorrupt(ctx: Context): Boolean {
        if (!isInstalled(ctx)) return false
        if (verifyInstalled(ctx)) return false
        File(directory(ctx), "verified").delete()
        return true
    }

    @Synchronized fun install(ctx: Context, onProgress: (Float) -> Unit, cancelled: () -> Boolean = { false }) {
        val root = File(ctx.filesDir, "models").apply { check(mkdirs() || isDirectory) }
        RandomAccessFile(File(ctx.filesDir, "model-install.lock"), "rw").use { lockFile ->
            lockFile.channel.lock().use {
                if (cancelled()) throw java.util.concurrent.CancellationException("Отменено")
                if (verifyInstalled(ctx)) {
                    pruneVerifiedModels(root, directory(ctx))
                    onProgress(1f)
                    return
                }
                val info = identity(ctx)
                val destination = directory(ctx)
                root.listFiles()?.filter { it.name.startsWith(".stage-") || it.name.startsWith(".invalid-") }?.forEach { it.deleteRecursively() }
                if (cancelled()) throw java.util.concurrent.CancellationException("Отменено")
                val stage = File(root, ".stage-${UUID.randomUUID()}")
                check(stage.mkdir()) { "Не удалось создать каталог установки" }
                var quarantined: File? = null
                try {
                    val weights = File(stage, WEIGHTS_NAME)
                    val reusable = listOf(File(destination, WEIGHTS_NAME), File(ctx.filesDir, WEIGHTS_NAME)).firstOrNull {
                        it.isFile && it.length() == info.weightsSize && hash(it) == info.weightsSha
                    }
                    var reused = false
                    if (reusable != null) {
                        // Same filesystem: no second 303 MiB copy for upgrading 0.1–0.3.
                        try { Files.createLink(weights.toPath(), reusable.toPath()); reused = true } catch (_: Exception) {}
                    }
                    if (!reused) {
                        check(root.usableSpace > info.weightsSize + 16L * 1024 * 1024) {
                            "Для установки нужно ${info.weightsSize / (1 shl 20) + 16} МБ свободного места"
                        }
                        val actual = ctx.assets.open(PACK_ASSET).use { input ->
                            val header = WeightsPack.readHeader(input)
                            FileOutputStream(weights).use { file ->
                                val output = file.buffered(1 shl 20)
                                val sha = WeightsPack.unpack(input, header, output) {
                                    if (cancelled()) throw java.util.concurrent.CancellationException("Отменено")
                                    onProgress((it.toFloat() / header.originalSize).coerceIn(0f, 0.99f))
                                }
                                output.flush(); file.fd.sync(); sha
                            }
                        }
                        if (actual != info.weightsSha) throw WeightsPack.CorruptPackException("SHA-256 весов не совпал")
                    }
                    for ((name, sha) in listOf(MODEL_NAME to info.graphSha, VOCAB_NAME to info.vocabSha)) {
                        val out = File(stage, name)
                        FileOutputStream(out).use { file -> ctx.assets.open(name).use { it.copyTo(file) }; file.fd.sync() }
                        check(hash(out) == sha) { "Повреждён файл $name" }
                    }
                    if (cancelled()) throw java.util.concurrent.CancellationException("Отменено")
                    FileOutputStream(File(stage, "verified")).use { it.write(info.id.toByteArray()); it.fd.sync() }
                    if (destination.exists()) {
                        quarantined = File(root, ".invalid-${UUID.randomUUID()}")
                        Files.move(destination.toPath(), quarantined.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    }
                    try { Files.move(stage.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE) }
                    catch (e: Exception) {
                        quarantined?.let { Files.move(it.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE) }
                        throw e
                    }
                    quarantined?.deleteRecursively()
                    pruneVerifiedModels(root, destination)
                    // Old mapped files remain valid for an already running 0.3 session.
                    for (name in listOf(MODEL_NAME, WEIGHTS_NAME, "gigaam_int8.weights.sha256")) File(ctx.filesDir, name).delete()
                    onProgress(1f)
                } finally { stage.deleteRecursively() }
            }
        }
    }
}
