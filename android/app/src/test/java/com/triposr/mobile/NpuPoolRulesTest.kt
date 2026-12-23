package com.triposr.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When NPU graphs stay open between runs and when they are closed (PoolRules in NpuPool.kt). */
class NpuPoolRulesTest {
    /** S25 Ultra: total RAM as ActivityManager reports it. */
    private val total = 10_950L
    private val keepFree = Limits.KEEP_FREE_MB.toLong()

    private fun item(key: String, mb: Long, used: Long, vararg users: String) = PoolRules.Item(key, mb, used, users.toSet())

    @Test fun capIsAShareOfTheRam() {
        assertEquals(3832L, PoolRules.capMb(total))
        // A whole Stable Fast 3D encoder (~2.3 GB) fits on the S25 Ultra.
        assertTrue(PoolRules.capMb(total) > 641 + 4 * 168 + 4 * 51 + 522)
    }

    @Test fun weightsBesideAGraph() {
        assertEquals("hn_dit0_sm8750_ctx_qnn.bin", PoolRules.weightsOf("hn_dit0_sm8750_ctx.onnx"))
        assertEquals("hn_dit0.bin", PoolRules.weightsOf("hn_dit0_gpu.onnx")); assertEquals("hn_vae_kv.bin", PoolRules.weightsOf("hn_vae_kv_cpu.onnx"))
    }

    @Test fun keepsOnlyInFrontWithRoomAndUnderTheCap() {
        assertTrue(PoolRules.keep(true, keepFree + PoolRules.RESERVE_MB, 168, 0, total))
        assertFalse("off screen", PoolRules.keep(false, 6000, 168, 0, total))
        assertFalse("RAM short", PoolRules.keep(true, keepFree + PoolRules.RESERVE_MB - 1, 168, 0, total))
        assertFalse("over the cap", PoolRules.keep(true, 6000, 600, 3300, total))
        assertTrue(PoolRules.keep(true, 6000, 500, 3300, total))
        assertFalse("unknown RAM", PoolRules.keep(true, 6000, 1, 0, 0))
    }

    @Test fun roomIsMadeFromOtherModelsFirstThenTheOldest() {
        val items = listOf(
            item("turbo_dit0", 200, 50, "hunyuan_turbo"),
            item("dino0", 568, 10, "hunyuan_mini", "hunyuan_turbo"),
            item("sf3d_image", 641, 5, "sf3d"),
            item("dino1", 560, 20, "hunyuan_mini", "hunyuan_turbo"),
        )
        // Turbo runs and needs 700 MB more: Stable Fast 3D's graph goes before any of Turbo's.
        assertEquals(listOf("sf3d_image", "dino0"), PoolRules.toFree(items, 2000, 3000, "hunyuan_turbo").map { it.key })
        assertEquals(listOf("sf3d_image"), PoolRules.toFree(items, 2000, 2600, "hunyuan_turbo").map { it.key })
        // No model given: plain least recently used.
        assertEquals(listOf("sf3d_image", "dino0"), PoolRules.toFree(items, 2000, 3000).map { it.key })
        assertTrue(PoolRules.toFree(items, 3000, 3000).isEmpty())
        // Not enough in the pool: everything goes, the caller copes as before.
        assertEquals(4, PoolRules.toFree(items, 0, 100_000).size)
    }

    @Test fun overTheCapTheOldestMakeWay() {
        val items = listOf(item("a", 1000, 3), item("b", 1000, 1), item("c", 1000, 2))
        assertTrue(PoolRules.overCap(items, 500, 3500).isEmpty())
        assertEquals(listOf("b"), PoolRules.overCap(items, 800, 3500).map { it.key })
        assertEquals(listOf("b", "c"), PoolRules.overCap(items, 1800, 3500).map { it.key })
        // A graph bigger than the whole pool never pushes the others out.
        assertTrue(PoolRules.overCap(items, 4000, 3500).isEmpty())
    }

    @Test fun idleGraphsExpireAfterThreeMinutes() {
        assertFalse(PoolRules.expired(1_000, 1_000 + PoolRules.IDLE_MS - 1))
        assertTrue(PoolRules.expired(1_000, 1_000 + PoolRules.IDLE_MS))
        assertEquals(180_000L, PoolRules.IDLE_MS)
    }

    @Test fun aModelSwitchClosesTheOtherModelsGraphs() {
        val sharedDino = setOf("hunyuan_mini", "hunyuan_turbo")
        // Stable Fast 3D after Turbo: Turbo's DiT and the shared DINO are all closed first.
        assertTrue(PoolRules.foreign(setOf("hunyuan_turbo"), "sf3d"))
        assertTrue(PoolRules.foreign(sharedDino, "sf3d"))
        // Turbo after regular Hunyuan: only Hunyuan's own DiT goes, the shared DINO stays.
        assertTrue(PoolRules.foreign(setOf("hunyuan_mini"), "hunyuan_turbo"))
        assertFalse(PoolRules.foreign(sharedDino, "hunyuan_turbo"))
        assertFalse(PoolRules.foreign(setOf("sf3d"), "sf3d"))
    }

    @Test fun preloadOnlyWithRoomToSpare() {
        assertTrue(PoolRules.canPreload(false, false, false, 641 + keepFree + PoolRules.RESERVE_MB, 641))
        assertFalse("a run is going", PoolRules.canPreload(true, false, false, 9000, 641))
        assertFalse("picture cached: no encoder will run", PoolRules.canPreload(false, true, false, 9000, 641))
        assertFalse("already open", PoolRules.canPreload(false, false, true, 9000, 641))
        assertFalse("RAM short", PoolRules.canPreload(false, false, false, 641 + keepFree + PoolRules.RESERVE_MB - 1, 641))
    }

    /** Stable Fast 3D's ten parts given back one by one on a phone with 5.5 GB free: how many stay open. */
    @Test fun stableFast3dOnTheS25UltraKeepsItsWholeEncoder() {
        val parts = listOf(641L) + List(4) { 168L } + List(4) { 51L } + listOf(522L)
        var free = 5500L
        var pooled = 0L
        var kept = 0
        for (mb in parts) {
            free -= mb // open while it runs
            if (PoolRules.keep(true, free, mb, pooled, total)) { pooled += mb; kept++ } else free += mb
        }
        assertEquals(10, kept)
        // With 3.5 GB free (another app open), only part of it stays: the rest closes, nothing is forced.
        free = 3500L; pooled = 0L; kept = 0
        for (mb in parts) {
            free -= mb
            if (PoolRules.keep(true, free, mb, pooled, total)) { pooled += mb; kept++ } else free += mb
        }
        assertTrue(kept in 1..9)
        assertTrue(free >= keepFree)
    }
}
