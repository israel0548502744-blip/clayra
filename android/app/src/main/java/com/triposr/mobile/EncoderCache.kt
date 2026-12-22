package com.triposr.mobile

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors

/**
 * The encoder's output per picture, kept on disk so that running the same model again on the same
 * prepared picture (another seed, step count, sharpness, grid or texture) skips ENCODE entirely:
 * Hunyuan / Turbo's DINO conditioning (~8 MB) and Stable Fast 3D / SPAR3D's scene codes after
 * sf3d_post (~70 MB; SPAR3D's also skip the point diffusion, which is fixed for a picture).
 *
 * The key ([EncoderCacheKey]) is the exact input fed to the encoder plus every graph file it ran
 * (name, size, date: a pack update downloads new files and so misses). Regular Hunyuan and Turbo
 * use the very same DINO files (the shared hn_dino*), so they share entries only when their
 * prepared inputs are identical too.
 */
object EncoderCache {
    const val MAX_ENTRIES = 6
    /** Six Stable Fast 3D entries (71 MB each) fit; Hunyuan's are ~8 MB. */
    const val MAX_BYTES = 450L shl 20
    /** Never write when the phone has less free storage than this (besides the entry itself). */
    const val MIN_FREE_STORAGE = 1L shl 30

    @Volatile private var store: EncoderCacheStore? = null
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "encoder-cache").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }

    private fun store(ctx: Context): EncoderCacheStore = store ?: synchronized(this) {
        store ?: EncoderCacheStore(File(ctx.applicationContext.cacheDir, "encoder_cache"), MAX_ENTRIES, MAX_BYTES, MIN_FREE_STORAGE).also { store = it }
    }

    fun has(ctx: Context, key: String) = store(ctx).has(key)

    /** The saved output for [key], or null. Logs the size and the time it took. */
    fun get(ctx: Context, key: String, tag: String): EncoderCacheStore.Hit? {
        val t0 = System.nanoTime()
        val hit = runCatching { store(ctx).get(key) }.onFailure { CrashLog.log("${tag}: encoder cache unreadable (${it.message}), computing") }.getOrNull()
        if (hit != null) CrashLog.log("${tag}: Encoder output from cache (%.1f MB) in %.2f s, key %s".format(Locale.US,
            hit.data.size * 4.0 / (1 shl 20), (System.nanoTime() - t0) / 1e9, key.take(12)))
        return hit
    }

    /**
     * Saves [data] in the background. The caller must not change [data] afterwards (the encoders'
     * outputs are only read after ENCODE), so no copy is made.
     */
    fun put(ctx: Context, key: String, data: FloatArray, shape: LongArray, tag: String) {
        val s = store(ctx)
        writer.execute {
            val t0 = System.nanoTime()
            runCatching { s.put(key, data, shape) }
                .onSuccess { saved ->
                    CrashLog.log(if (saved) "${tag}: encoder output saved to cache (%.1f MB) in %.2f s, %d entries, %.0f MB".format(Locale.US,
                        data.size * 4.0 / (1 shl 20), (System.nanoTime() - t0) / 1e9, s.entries().size, s.entries().sumOf { it.bytes } / 1048576.0)
                    else "${tag}: encoder output not cached (too big or too little free storage)")
                }
                .onFailure { CrashLog.log("${tag}: encoder cache write failed: ${it.message}") }
        }
    }

    /** Forgets everything (a model pack was deleted). */
    fun clear(ctx: Context) {
        writer.execute { runCatching { store(ctx).clear() } }
        CrashLog.log("Encoder cache cleared")
    }
}

/** The cache key: SHA-256 of the encoder's exact input and the files of the graphs that read it. */
object EncoderCacheKey {
    /** "name|bytes|date" of an encoder file; a re-downloaded (updated) pack gets new dates. */
    fun fingerprint(f: File) = "${f.name}|${f.length()}|${f.lastModified()}"

    /**
     * [kind] names the encoder ("dino", "triplane"); [files] its graphs' fingerprints in the order they
     * run; [input] and [shape] the tensor fed to the first one; [extra] anything else the output depends on.
     */
    fun of(kind: String, files: List<String>, input: FloatArray, shape: LongArray, extra: String = ""): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update("clayra-encoder-cache-v1\n${kind}\n${extra}\n".toByteArray())
        for (f in files) { md.update(f.toByteArray()); md.update(10) }
        md.update(shape.joinToString(",").toByteArray()); md.update(10)
        // The floats' bytes in little-endian order, 64 KB at a time (no copy of the whole input).
        val buf = ByteBuffer.allocate(64 shl 10).order(ByteOrder.LITTLE_ENDIAN)
        val fb = buf.asFloatBuffer()
        var i = 0
        while (i < input.size) {
            val n = minOf(fb.capacity(), input.size - i)
            fb.clear(); fb.put(input, i, n)
            md.update(buf.array(), 0, n * 4)
            i += n
        }
        return md.digest().joinToString("") { "%02x".format(it) }.take(40)
    }
}

/**
 * The files behind [EncoderCache]: one "<key>.enc" per entry (a small header with the shape, then
 * float32 little-endian), least recently used dropped beyond [maxEntries] or [maxBytes]. Plain
 * java.io, so it is tested on the JVM.
 */
class EncoderCacheStore(val dir: File, val maxEntries: Int, val maxBytes: Long, private val minFreeStorage: Long = 0L,
                        private val clock: () -> Long = System::currentTimeMillis) {
    class Hit(val data: FloatArray, val shape: LongArray)
    class Entry(val key: String, val bytes: Long, val lastUsed: Long)

    companion object {
        private const val MAGIC = 0x31454C43 // "CLE1"
        private const val SUFFIX = ".enc"

        fun headerBytes(rank: Int) = 4 + 4 + 8 * rank + 8

        /** The entries to delete: newest first, kept while both limits hold; the rest go. */
        fun evict(entries: List<Entry>, maxEntries: Int, maxBytes: Long): List<String> {
            var count = 0; var bytes = 0L
            val drop = ArrayList<String>()
            for (e in entries.sortedByDescending { it.lastUsed }) {
                if (count < maxEntries && bytes + e.bytes <= maxBytes) { count++; bytes += e.bytes } else drop += e.key
            }
            return drop
        }
    }

    private fun file(key: String) = File(dir, key + SUFFIX)

    @Synchronized fun has(key: String) = file(key).isFile

    @Synchronized fun entries(): List<Entry> = dir.listFiles { f -> f.name.endsWith(SUFFIX) }.orEmpty()
        .map { Entry(it.name.removeSuffix(SUFFIX), it.length(), it.lastModified()) }

    /** Read through a memory map (not the Java heap) straight into the result. Marks the entry as used. */
    @Synchronized fun get(key: String): Hit? {
        val f = file(key)
        if (!f.isFile) return null
        val hit = RandomAccessFile(f, "r").use { raf ->
            val mb = raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, raf.length()).order(ByteOrder.LITTLE_ENDIAN)
            if (raf.length() < headerBytes(0) || mb.int != MAGIC) null
            else {
                val rank = mb.int
                if (rank !in 0..8 || raf.length() < headerBytes(rank)) null
                else {
                    val shape = LongArray(rank) { mb.long }
                    val count = mb.long
                    if (count < 0 || count > Int.MAX_VALUE || raf.length() != headerBytes(rank) + count * 4) null
                    else Hit(FloatArray(count.toInt()).also { mb.asFloatBuffer().get(it) }, shape)
                }
            }
        }
        if (hit == null) { f.delete(); return null }
        // The date is the last use; where the file system refuses, the order falls back to the write order.
        f.setLastModified(clock())
        return hit
    }

    /** Writes the entry (to a temporary file, then renamed) and drops old ones. False when it does not fit. */
    @Synchronized fun put(key: String, data: FloatArray, shape: LongArray): Boolean {
        val size = headerBytes(shape.size) + data.size * 4L
        if (size > maxBytes || maxEntries <= 0) return false
        dir.mkdirs()
        if (minFreeStorage > 0 && dir.usableSpace < size + minFreeStorage) return false
        val tmp = File(dir, "${key}.tmp")
        try {
            FileOutputStream(tmp).channel.use { ch ->
                val head = ByteBuffer.allocate(headerBytes(shape.size)).order(ByteOrder.LITTLE_ENDIAN)
                head.putInt(MAGIC).putInt(shape.size)
                shape.forEach { head.putLong(it) }
                head.putLong(data.size.toLong()).flip()
                while (head.hasRemaining()) ch.write(head)
                // 1 MB native buffer refilled from the array: no second copy of the data on the heap.
                val buf = ByteBuffer.allocateDirect(1 shl 20).order(ByteOrder.LITTLE_ENDIAN)
                val fb = buf.asFloatBuffer()
                var i = 0
                while (i < data.size) {
                    val n = minOf(fb.capacity(), data.size - i)
                    fb.clear(); fb.put(data, i, n)
                    buf.clear(); buf.limit(n * 4)
                    while (buf.hasRemaining()) ch.write(buf)
                    i += n
                }
            }
            val f = file(key)
            f.delete()
            if (!tmp.renameTo(f)) { tmp.delete(); return false }
            f.setLastModified(clock())
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
        trim()
        return true
    }

    @Synchronized fun trim() {
        for (k in evict(entries(), maxEntries, maxBytes)) file(k).delete()
    }

    @Synchronized fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }
}
