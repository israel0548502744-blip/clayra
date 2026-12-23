package com.triposr.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The device profile on simulated phones: Build values as those phones report them, total RAM as
 * ActivityManager reports it (a little under the box value), and the Java heap limit with largeHeap.
 */
class DeviceProfileTest {
    private fun phone(model: String, socMaker: String, soc: String, hw: String, board: String, totalMb: Long,
                      heapMb: Long = 512, availMb: Long = totalMb * 45 / 100, sdk: Int = 35, lowRam: Boolean = false,
                      storageMb: Long = 40_000, usedHeapMb: Long = 40) =
        DeviceProfile(DeviceInfo("samsung", model, sdk, sdk.toString(), socMaker, soc, hw, board, totalMb, availMb, lowRam,
            heapMb, usedHeapMb, true, 8, storageMb))

    private val hn = ModelSpecs.HUNYUAN_MINI
    private val sf = ModelSpecs.SF3D

    // ---------------------------------------------------------------- phones

    val s25Ultra = phone("SM-S938B", "QTI", "SM8750", "qcom", "sun", 10_950)
    val s24Snap = phone("SM-S928U", "QTI", "SM8650", "qcom", "pineapple", 10_950)
    val s24Exynos = phone("SM-S921B", "Samsung", "s5e9945", "s5e9945", "s5e9945", 7_350)
    val s23 = phone("SM-S911B", "QTI", "SM8550", "qcom", "kalama", 7_350)
    val s26 = phone("SM-S948B", "QTI", "SM8850", "qcom", "canoe", 10_950)
    val pixel8 = phone("Pixel 8", "Google", "Tensor G3", "shiba", "shiba", 7_600)
    val dimensity = phone("V2309A", "Mediatek", "MT6989", "mt6989", "mt6989", 11_200)
    val a54 = phone("SM-A546B", "Samsung", "s5e8835", "s5e8835", "s5e8835", 5_500)
    val fourGb = phone("SM-A156B", "Mediatek", "MT6835", "mt6835", "mt6835", 3_600, heapMb = 256)
    /** Android 11 has no Build.SOC_MODEL: a Galaxy S21 (SM8350, "lahaina") reads only HARDWARE/BOARD. */
    val android11 = phone("SM-G991B", "", "", "qcom", "lahaina", 7_400, sdk = 30)
    /** A phone whose SOC_MODEL is missing but whose board names the chip. */
    val noSocModelSun = phone("X", "", "unknown", "qcom", "sun", 10_950, sdk = 30)
    /** An 8 Elite phone with 4 GB (no such phone is sold; tests the RAM rule alone). */
    val elite4Gb = phone("test", "QTI", "SM8750", "qcom", "sun", 3_600, heapMb = 256)
    /** An 8 Elite phone with a 384 MB heap: Hunyuan runs with lower limits, SF3D's encoder does not fit. */
    val eliteSmallHeap = phone("test", "QTI", "SM8750", "qcom", "sun", 7_350, heapMb = 384)

    // ---------------------------------------------------------------- chip detection

    @Test fun chipsAndHexagonVersions() {
        assertEquals("sm8750", s25Ultra.chip); assertEquals(79, s25Ultra.soc!!.hexagon); assertEquals(69, s25Ultra.soc!!.qnnSocId)
        assertEquals("sm8650", s24Snap.chip); assertEquals(75, s24Snap.soc!!.hexagon); assertEquals(57, s24Snap.soc!!.qnnSocId)
        assertEquals("sm8550", s23.chip); assertEquals(73, s23.soc!!.hexagon); assertEquals(43, s23.soc!!.qnnSocId)
        assertEquals("sm8850", s26.chip); assertEquals(81, s26.soc!!.hexagon); assertEquals(87, s26.soc!!.qnnSocId)
        for (p in listOf(s24Exynos, pixel8, dimensity, a54, fourGb)) {
            assertNull(p.info.model, p.chip); assertFalse(p.snapdragon); assertFalse(p.npuUsable)
        }
        assertTrue("Android 11 Snapdragon is still Snapdragon", android11.snapdragon)
        assertNull("lahaina (SM8350) is not mapped by codename", android11.chip)
        assertEquals("sm8750", noSocModelSun.chip)
        assertTrue(noSocModelSun.socSource.startsWith("codename sun"))
        assertEquals("SM8750-AC still reads as SM8750", "sm8750", SocTable.detect("QTI", "SM8750-AC", "qcom", "").soc?.chip)
        assertEquals("8s Gen 3 is V73", 73, SocTable.detect("QTI", "SM8635", "qcom", "").soc?.hexagon)
        assertFalse("V69 (8 Gen 1) has no QNN libraries in the APK", phone("x", "QTI", "SM8450", "qcom", "taro", 7_350).npuUsable)
    }

    @Test fun ramClasses() {
        assertEquals(12, s25Ultra.ramClassGb); assertEquals(8, s23.ramClassGb); assertEquals(6, a54.ramClassGb); assertEquals(4, fourGb.ramClassGb)
    }

    // ---------------------------------------------------------------- offered models and messages

    @Test fun s25UltraRunsBothInFull() {
        for (spec in ModelSpecs.LAB) {
            val p = s25Ultra.plan(spec)
            assertTrue(spec.id, p.offered); assertNull(p.reason)
            assertTrue("nothing lowered on the S25 Ultra: ${p.lowered}", p.lowered.isEmpty())
            assertEquals(600_000, p.maxTriangles)
        }
        val h = s25Ultra.plan(hn)
        assertEquals(listOf(256), h.grids); assertEquals(30, h.steps); assertEquals(3072, h.textureMax); assertEquals(568 + 1300, h.startRamMb)
        assertEquals("4.9 GB free keeps all 4 DiT parts", 4, h.keptParts)
        val s = s25Ultra.plan(sf)
        assertEquals(listOf(128, 192, 256, 320), s.grids); assertEquals(2048, s.textureMax); assertEquals(641 + 1300, s.startRamMb)
        assertEquals("NPU", s.backends.toMap()["ENCODE"]); assertEquals("CPU", s.backends.toMap()["SURFACE"])
        assertEquals("sm8750", s25Ultra.packChip("sf3d"))
    }

    @Test fun snapdragonWithoutAPackSaysSo() {
        val s = s26.plan(sf)
        assertFalse(s.offered); assertEquals(Block.NO_PACK, s.block)
        assertTrue(s.reason!!, s.reason!!.contains(s26.soc!!.name))
        assertTrue(s.reason!!, s.reason!!.contains("Snapdragon 8 Elite") && s.reason!!.contains("Snapdragon 8 Gen 3") && s.reason!!.contains("Snapdragon 8 Gen 2"))
        assertNull(s26.packChip("sf3d"))
    }

    @Test fun stableFast3dRunsOn8Gen3And8Gen2() {
        assertTrue(s24Snap.plan(sf).offered); assertEquals("sm8650", s24Snap.packChip("sf3d"))
        assertTrue(s23.plan(sf).offered); assertEquals("sm8550", s23.packChip("sf3d"))
    }

    @Test fun hunyuanRunsOnEveryNpuWithAPack() {
        for ((p, chip) in listOf(s24Snap to "sm8650", s23 to "sm8550", s26 to "sm8850")) {
            val plan = p.plan(hn)
            assertTrue("${p.info.model}: ${plan.reason}", plan.offered); assertEquals(chip, p.packChip("hunyuan_mini"))
        }
    }

    @Test fun hunyuanTurboRunsFiveStepsOnThe8Elite() {
        val t = ModelSpecs.HUNYUAN_TURBO
        val p = s25Ultra.plan(t)
        assertTrue(p.reason ?: "", p.offered); assertEquals(5, p.steps); assertEquals(4, p.keptParts)
        assertEquals("sm8750", s25Ultra.packChip("hunyuan_turbo"))
        // Packs for the same chips as Hunyuan: 8 Gen 3, 8 Gen 2 and 8 Elite Gen 5 too.
        for ((ph, chip) in listOf(s24Snap to "sm8650", s23 to "sm8550", s26 to "sm8850")) {
            val q = ph.plan(t)
            assertTrue("${ph.info.model}: ${q.reason}", q.offered); assertEquals(chip, ph.packChip("hunyuan_turbo"))
        }
    }

    @Test fun phonesWithoutASnapdragonNpu() {
        for (p in listOf(s24Exynos, pixel8, dimensity, a54, fourGb)) for (spec in ModelSpecs.LAB.filterNot { it.portable }) {
            val plan = p.plan(spec)
            assertEquals(p.info.model, Block.NO_NPU, plan.block)
            assertTrue(plan.reason!!, plan.reason!!.contains("Snapdragon") && plan.reason!!.contains(p.info.socModel))
        }
        assertTrue(pixel8.plan(hn).reason!!.contains("Google Tensor G3"))
        assertTrue(s24Exynos.plan(hn).reason!!.contains("Exynos 2400 (s5e9945)"))
        assertTrue(a54.plan(sf).reason!!.contains("Exynos 1380"))
        assertEquals("Snapdragon lahaina", android11.socLabel)
        assertEquals(Block.UNKNOWN_CHIP, android11.plan(hn).block)
        assertEquals(Block.OLD_NPU, phone("x", "QTI", "SM8450", "qcom", "taro", 7_350).plan(sf).block)
    }

    @Test fun turboRunsOnTheGpuOrCpuWithoutAnNpuPack() {
        val t = ModelSpecs.HUNYUAN_TURBO
        for (p in listOf(s24Exynos, pixel8, dimensity, a54, android11, phone("x", "QTI", "SM8450", "qcom", "taro", 7_350))) {
            val plan = p.plan(t)
            assertTrue("${p.info.model}: ${plan.reason}", plan.offered); assertNull(p.packChip("hunyuan_turbo"))
            assertEquals("GPU/CPU", plan.backends.toMap()["ENCODE"]); assertEquals("CPU", plan.backends.toMap()["SURFACE"])
        }
        // The memory it needs is the same everywhere; regular Hunyuan still has only NPU graphs.
        assertEquals(Block.LOW_RAM, fourGb.plan(t).block)
        assertEquals("NPU", s25Ultra.plan(t).backends.toMap()["ENCODE"])
        assertEquals(listOf("hunyuan_turbo"), ModelSpecs.LAB.filter { it.portable }.map { it.id })
    }

    @Test fun memoryRules() {
        val p = elite4Gb.plan(hn)
        assertEquals(Block.LOW_RAM, p.block); assertTrue(p.reason!!, p.reason!!.contains("4 GB") && p.reason!!.contains("6 GB"))
        assertEquals(Block.LOW_RAM, phone("x", "QTI", "SM8750", "qcom", "sun", 10_950, lowRam = true).plan(sf).block)
        // 384 MB heap: Hunyuan runs with a 450k triangle cap and textures up to 2048; SF3D's encoder (~351 MB) can't.
        val h = eliteSmallHeap.plan(hn)
        assertTrue(h.offered); assertEquals(450_000, h.maxTriangles); assertEquals(2048, h.textureMax); assertEquals(2, h.lowered.size)
        val s = eliteSmallHeap.plan(sf)
        assertEquals(Block.SMALL_HEAP, s.block); assertTrue(s.reason!!, s.reason!!.contains("384 MB"))
    }

    @Test fun anAddedPackOpensTheModelOnThatChip() {
        val future = NpuPacks.BY_MODEL + ("sf3d" to setOf("sm8750", "sm8650", "sm8550", "sm8850"))
        val s26f = DeviceProfile(s26.info, future)
        assertTrue(s26f.plan(sf).offered); assertEquals("sm8850", s26f.packChip("sf3d"))
        assertFalse(s26.plan(sf).offered)
    }

    // ---------------------------------------------------------------- start checks

    @Test fun startChecks() {
        // Enough of everything: starts, nothing lowered.
        val ok = s25Ultra.startCheck(sf, 320, availRamMb = 4_000, heapUsedMb = 40, freeStorageMb = 20_000)
        assertTrue(ok.ok); assertEquals(320, ok.grid); assertNull(ok.message)
        // RAM: under 641 + 1300 free → refused, with the numbers.
        val ram = s25Ultra.startCheck(sf, 256, availRamMb = 1_500, heapUsedMb = 40, freeStorageMb = 20_000)
        assertFalse(ram.ok); assertTrue(ram.message!!, ram.message!!.contains("1500") && ram.message!!.contains("1941"))
        assertFalse(s25Ultra.startCheck(hn, 256, 1_800, 40, 20_000).ok)
        assertTrue(s25Ultra.startCheck(hn, 256, 1_900, 40, 20_000).ok)
        // Storage.
        assertFalse(s25Ultra.startCheck(hn, 256, 4_000, 40, 200).ok)
        // Heap: SF3D's encoder needs ~216 MB on top of what is in use (the triplane rewritten in place).
        assertFalse(s25Ultra.startCheck(sf, 256, 4_000, 320, 20_000).ok)
        assertTrue(s25Ultra.startCheck(sf, 256, 4_000, 140, 20_000).ok)
        // Heap: the 320³ grid doesn't fit with 120 MB in use; lowered to 256³ and said so.
        val low = s25Ultra.startCheck(sf, 320, 4_000, 120, 20_000)
        assertTrue(low.ok); assertEquals(256, low.grid); assertTrue(low.message!!.contains("256"))
        // A model the phone can't run is refused with its reason.
        assertEquals(s24Exynos.plan(sf).reason, s24Exynos.startCheck(sf, 256, 4_000, 40, 20_000).message)
    }

    @Test fun keptPartsFollowsSgEngine() {
        val dit = ModelSpecs.HUNYUAN_DIT_MB
        assertEquals(4, Limits.keptParts(5_000, dit))
        assertEquals("room for the first 2 only", 2, Limits.keptParts(1_600 + 199 + 194 + 100, dit))
        assertEquals(0, Limits.keptParts(1_700, dit))
    }

    /** Prints the table for the report (also a smoke test of describe()). */
    @Test fun table() {
        val phones = listOf("S25 Ultra" to s25Ultra, "S24 Snapdragon" to s24Snap, "S24 Exynos 2400" to s24Exynos, "S23 8GB" to s23,
            "S26" to s26, "Pixel 8" to pixel8, "Dimensity 9300" to dimensity, "A54 6GB" to a54, "4 GB phone" to fourGb,
            "Android 11 (S21)" to android11, "8 Elite, no SOC_MODEL" to noSocModelSun, "8 Elite 4GB (synthetic)" to elite4Gb,
            "8 Elite 384MB heap (synthetic)" to eliteSmallHeap)
        for ((name, p) in phones) {
            val row = ModelSpecs.LAB.joinToString(" | ") { s -> p.plan(s).let { pl ->
                if (pl.offered) "${s.id}: grids ${pl.grids.joinToString("/")}, tex ${pl.textureMax}, tri ${pl.maxTriangles}" +
                    (if (pl.steps > 0) ", steps ${pl.steps}" else "") else "${s.id}: ${pl.block}" } }
            println("%-32s %-44s %s".format(name, p.socLabel, row))
            assertNotNull(p.describe())
        }
        println(s25Ultra.describe())
        println(s24Exynos.plan(hn).reason)
        println(s24Snap.plan(sf).reason)
        println(elite4Gb.plan(hn).reason)
        println(android11.plan(hn).reason)
    }
}
