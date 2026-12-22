package com.triposr.mobile

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The encoder cache's key, file format and least-recently-used limits (EncoderCache.kt), on the JVM. */
class EncoderCacheTest {
    @get:Rule val tmp = TemporaryFolder()

    private val image = FloatArray(3 * 64 * 64) { (it % 97) / 97f - 0.5f }
    private val shape = longArrayOf(1, 3, 64, 64)
    private val files = listOf("hn_dino0_sm8750_ctx.onnx|1000|5", "hn_dino0_sm8750_ctx_qnn.bin|595591168|5")

    /** A clock that moves 1 s per read, so every write and read has its own date. */
    private fun clock(): () -> Long { var t = 1_700_000_000_000L; return { t += 1000; t } }

    private fun store(maxEntries: Int = 6, maxBytes: Long = 1L shl 30) =
        EncoderCacheStore(File(tmp.root, "cache"), maxEntries, maxBytes, 0L, clock())

    // ---------------------------------------------------------------- key

    @Test fun sameInputAndFilesGiveTheSameKey() {
        assertEquals(EncoderCacheKey.of("dino", files, image, shape), EncoderCacheKey.of("dino", files, image.copyOf(), shape.copyOf()))
        assertEquals(40, EncoderCacheKey.of("dino", files, image, shape).length)
    }

    @Test fun oneChangedPixelChangesTheKey() {
        val other = image.copyOf().also { it[1234] += 1e-6f }
        assertNotEquals(EncoderCacheKey.of("dino", files, image, shape), EncoderCacheKey.of("dino", files, other, shape))
    }

    @Test fun anUpdatedPackChangesTheKey() {
        // A re-downloaded graph has another date (or size): the old entry is never used for it.
        val updated = listOf(files[0], "hn_dino0_sm8750_ctx_qnn.bin|595591168|6")
        assertNotEquals(EncoderCacheKey.of("dino", files, image, shape), EncoderCacheKey.of("dino", updated, image, shape))
    }

    @Test fun kindShapeAndExtraAreInTheKey() {
        val k = EncoderCacheKey.of("dino", files, image, shape)
        assertNotEquals(k, EncoderCacheKey.of("triplane:sf3d", files, image, shape))
        assertNotEquals(k, EncoderCacheKey.of("dino", files, image, longArrayOf(1, 3, 32, 128)))
        assertNotEquals(k, EncoderCacheKey.of("dino", files, image, shape, extra = "seed 0"))
    }

    @Test fun hunyuanAndTurboShareOnlyWithTheSameFilesAndInput() {
        // Both packs run the very same hn_dino files from the models folder: same fingerprints, same key.
        val mini = EncoderCacheKey.of("dino", files, image, shape)
        val turbo = EncoderCacheKey.of("dino", files.toList(), image.copyOf(), shape)
        assertEquals(mini, turbo)
        // A different framing (another padding in the config) is another input: no sharing.
        assertNotEquals(mini, EncoderCacheKey.of("dino", files, FloatArray(image.size) { image[it] * 0.99f }, shape))
    }

    @Test fun fingerprintFollowsSizeAndDate() {
        val f = tmp.newFile("sf3d_post_sm8750_ctx_qnn.bin").apply { writeBytes(ByteArray(100)); setLastModified(1_600_000_000_000L) }
        val a = EncoderCacheKey.fingerprint(f)
        assertTrue(a.startsWith("sf3d_post_sm8750_ctx_qnn.bin|100|"))
        f.setLastModified(1_600_000_100_000L)
        assertNotEquals(a, EncoderCacheKey.fingerprint(f))
    }

    // ---------------------------------------------------------------- store

    @Test fun roundTripKeepsEveryBitAndTheShape() {
        val s = store()
        val data = FloatArray(300_001) { if (it % 7 == 0) Float.MIN_VALUE * it else it * 0.37f - 1000f }
        assertTrue(s.put("k1", data, longArrayOf(3, 40, 2500)))
        assertTrue(s.has("k1"))
        val hit = s.get("k1")
        assertNotNull(hit)
        assertArrayEquals(longArrayOf(3, 40, 2500), hit!!.shape)
        assertEquals(data.size, hit.data.size)
        for (i in data.indices) assertEquals(data[i].toRawBits(), hit.data[i].toRawBits())
        assertEquals(EncoderCacheStore.headerBytes(3) + data.size * 4L, s.entries().single().bytes)
    }

    @Test fun missIsNull() {
        assertNull(store().get("nothing"))
    }

    @Test fun leastRecentlyUsedGoesFirst() {
        val s = store(maxEntries = 3)
        for (k in listOf("a", "b", "c")) s.put(k, FloatArray(10) { 1f }, longArrayOf(10))
        assertNotNull(s.get("a")) // a is used again: b is now the oldest
        s.put("d", FloatArray(10), longArrayOf(10))
        assertEquals(setOf("a", "c", "d"), s.entries().map { it.key }.toSet())
    }

    @Test fun sizeLimitDropsOldEntries() {
        val one = EncoderCacheStore.headerBytes(1) + 1000 * 4L
        val s = store(maxEntries = 10, maxBytes = 2 * one + 10)
        s.put("a", FloatArray(1000), longArrayOf(1000))
        s.put("b", FloatArray(1000), longArrayOf(1000))
        s.put("c", FloatArray(1000), longArrayOf(1000))
        assertEquals(setOf("b", "c"), s.entries().map { it.key }.toSet())
    }

    @Test fun anEntryLargerThanTheLimitIsNotWritten() {
        val s = store(maxEntries = 6, maxBytes = 1000)
        assertFalse(s.put("big", FloatArray(1000), longArrayOf(1000)))
        assertTrue(s.entries().isEmpty())
    }

    @Test fun aDamagedFileIsAMissAndIsRemoved() {
        val s = store()
        s.put("k", FloatArray(100) { it.toFloat() }, longArrayOf(100))
        val f = File(s.dir, "k.enc")
        f.writeBytes(f.readBytes().copyOf(200)) // cut short
        assertNull(s.get("k"))
        assertFalse(f.exists())
        File(s.dir, "j.enc").writeBytes(ByteArray(64) { 7 }) // not ours
        assertNull(s.get("j"))
    }

    @Test fun putReplacesAndClearEmpties() {
        val s = store()
        s.put("k", FloatArray(5) { 1f }, longArrayOf(5))
        s.put("k", FloatArray(5) { 2f }, longArrayOf(5))
        assertEquals(2f, s.get("k")!!.data[4])
        assertEquals(1, s.entries().size)
        s.clear()
        assertTrue(s.entries().isEmpty())
        assertFalse(s.has("k"))
    }

    @Test fun evictKeepsNewestWithinBothLimits() {
        val e = listOf(EncoderCacheStore.Entry("old", 10, 1), EncoderCacheStore.Entry("mid", 10, 2), EncoderCacheStore.Entry("new", 10, 3))
        assertEquals(listOf("old"), EncoderCacheStore.evict(e, 2, 1000))
        assertEquals(listOf("mid", "old"), EncoderCacheStore.evict(e, 6, 15))
        assertEquals(emptyList<String>(), EncoderCacheStore.evict(e, 6, 1000))
        // Stable Fast 3D's 71 MB entries: six fit in the app's 450 MB limit, a seventh pushes the oldest out.
        val sf = (1..7).map { EncoderCacheStore.Entry("e${it}", 71L shl 20, it.toLong()) }
        assertEquals(listOf("e1"), EncoderCacheStore.evict(sf, EncoderCache.MAX_ENTRIES, EncoderCache.MAX_BYTES))
    }
}
