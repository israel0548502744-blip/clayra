package com.triposr.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which processor Turbo runs on (ProcessorRules in TurboProcessor.kt). */
class TurboProcessorTest {
    private val npu = Backend.NPU
    private val gpu = Backend.GPU
    private val cpu = Backend.CPU

    @Test fun automaticFitsThePhone() {
        assertEquals(npu, ProcessorRules.pick(null, npuPack = true, gpu = true))
        assertEquals(gpu, ProcessorRules.pick(null, npuPack = false, gpu = true))
        assertEquals(cpu, ProcessorRules.pick(null, npuPack = false, gpu = false))
        // This phone's own runs say the CPU is faster than its GPU.
        assertEquals(cpu, ProcessorRules.pick(null, npuPack = false, gpu = true, cpuFaster = true))
        assertEquals(npu, ProcessorRules.pick(null, npuPack = true, gpu = true, cpuFaster = true))
    }

    @Test fun theUsersChoiceWins() {
        assertEquals(gpu, ProcessorRules.pick(gpu, npuPack = true, gpu = false))
        assertEquals(cpu, ProcessorRules.pick(cpu, npuPack = true, gpu = true))
        assertEquals(npu, ProcessorRules.pick(npu, npuPack = true, gpu = true))
        // No NPU graphs for this chip: automatic instead.
        assertEquals(gpu, ProcessorRules.pick(npu, npuPack = false, gpu = true))
    }

    @Test fun onlyAutomaticGoesOnToTheCpu() {
        assertEquals(listOf(gpu, cpu), ProcessorRules.chain(null, gpu))
        assertEquals(listOf(gpu), ProcessorRules.chain(gpu, gpu))
        assertEquals(listOf(npu), ProcessorRules.chain(null, npu))
        assertEquals(listOf(cpu), ProcessorRules.chain(null, cpu))
    }

    @Test fun threadsAreTheFastCores() {
        // Snapdragon 8 Elite: 2 x 4.47 + 6 x 3.53 GHz, all fast.
        assertEquals(8, ProcessorRules.cpuThreads(List(6) { 3_532_800L } + List(2) { 4_473_600L }, 8))
        // Exynos 1380: 4 x 2.4 + 4 x 2.0.
        assertEquals(8, ProcessorRules.cpuThreads(List(4) { 2_000_000L } + List(4) { 2_400_000L }, 8))
        // Tensor G3: 1 x 2.91 + 4 x 2.37 + 4 x 1.70: the small four are left out.
        assertEquals(5, ProcessorRules.cpuThreads(List(4) { 1_704_000L } + List(4) { 2_367_000L } + listOf(2_914_000L), 9))
        // Android doesn't say.
        assertEquals(4, ProcessorRules.cpuThreads(emptyList(), 8)); assertEquals(2, ProcessorRules.cpuThreads(listOf(0L), 2))
    }

    @Test fun relativeErrorCatchesWrongResults() {
        assertEquals(0.0, ProcessorRules.relativeError(floatArrayOf(1f, 2f), floatArrayOf(1f, 2f)), 1e-12)
        assertEquals(0.1, ProcessorRules.relativeError(floatArrayOf(3f, 4f), floatArrayOf(3f, 4.5f)), 1e-6)
        assertTrue(ProcessorRules.relativeError(floatArrayOf(1f), floatArrayOf(Float.NaN)).isInfinite())
        assertTrue(ProcessorRules.relativeError(floatArrayOf(1f), floatArrayOf(1f, 1f)).isInfinite())
    }
}
