package com.triposr.mobile

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * SPAR3D's point samplers on an analytic denoiser: data drawn from N(mu, s²) has an exact noise prediction
 * and an exact end point of the sampling ODE (each point keeps its standardised value), so DDIM over all 32
 * steps and DPM-Solver++ 2M over 12 must both land there, and close to each other.
 */
class PointSamplerTest {
    /** A 1024-step linear-beta schedule respaced to 32 steps, as the pack's schedule is built. */
    private val train = run {
        var ab = 1.0
        DoubleArray(1024) { t -> ab *= 1 - (1e-4 + (0.02 - 1e-4) * t / 1023); ab }
    }
    private val alphas = DoubleArray(32) { train[it * 32] }
    private val alphasPrev = DoubleArray(32) { if (it == 0) 1.0 else alphas[it - 1] }
    private val none = { _: Int, v: Double -> v }

    private fun gaussian(mu: Double, s: Double) = PointSampler.Eps { x, i ->
        val a = alphas[i]
        DoubleArray(x.size) { k ->
            val x0 = mu + (sqrt(a) * s * s / (a * s * s + 1 - a)) * (x[k] - sqrt(a) * mu)
            (x[k] - sqrt(a) * x0) / sqrt(1 - a)
        }
    }

    private fun start(n: Int) = java.util.Random(7).let { r -> DoubleArray(n) { r.nextGaussian() } }

    private fun exact(xT: DoubleArray, mu: Double, s: Double): DoubleArray {
        val a = alphas.last()
        return DoubleArray(xT.size) { mu + s * (xT[it] - sqrt(a) * mu) / sqrt(a * s * s + 1 - a) }
    }

    private fun meanAbs(a: DoubleArray, b: DoubleArray) = a.indices.sumOf { abs(a[it] - b[it]) } / a.size

    @Test fun bothSamplersReachTheSameTarget() {
        for ((mu, s) in listOf(0.3 to 0.5, -0.5 to 1.0, 0.0 to 2.0)) {
            val xT = start(3000)
            val want = exact(xT, mu, s)
            var calls = 0
            val eps = gaussian(mu, s)
            val counting = PointSampler.Eps { x, i -> calls++; eps.at(x, i) }
            val ddim = PointSampler.ddim(xT.copyOf(), alphas, alphasPrev, none, counting)
            assertEquals(32, calls)
            calls = 0
            val dpm = PointSampler.dpmSolver2m(xT.copyOf(), alphas, alphasPrev, 12, none, counting)
            assertEquals(12, calls)
            val eDdim = meanAbs(ddim, want) / s
            val eDpm = meanAbs(dpm, want) / s
            assertTrue("DDIM off by ${eDdim} (mu ${mu}, s ${s})", eDdim < 0.1)
            assertTrue("DPM-Solver++ off by ${eDpm} (mu ${mu}, s ${s})", eDpm < 0.1)
            assertTrue("samplers differ by ${meanAbs(ddim, dpm) / s}", meanAbs(ddim, dpm) / s < 0.12)
        }
    }

    @Test fun aSinglePointTargetIsReachedExactly() {
        // The denoiser knows the answer (0.25 everywhere): every prediction is it, so both end on it.
        val target = 0.25
        val eps = PointSampler.Eps { x, i -> DoubleArray(x.size) { (x[it] - sqrt(alphas[i]) * target) / sqrt(1 - alphas[i]) } }
        val xT = start(100)
        for (out in listOf(PointSampler.ddim(xT.copyOf(), alphas, alphasPrev, none, eps),
                PointSampler.dpmSolver2m(xT.copyOf(), alphas, alphasPrev, 12, none, eps)))
            for (v in out) assertEquals(target, v, 1e-9)
    }

    @Test fun clippingAppliesToThePrediction() {
        val eps = gaussian(3.0, 0.1)
        val clip = { _: Int, v: Double -> v.coerceIn(-1.0, 1.0) }
        val out = PointSampler.dpmSolver2m(start(200), alphas, alphasPrev, 12, clip, eps)
        assertTrue(out.all { it in -1.0..1.0 })
        val d = PointSampler.ddim(start(200), alphas, alphasPrev, clip, eps)
        assertTrue(d.all { it in -1.0..1.0 })
    }

    @Test fun stepsAreDistinctAndEndClean() {
        val idx = PointSampler.pick(32, 12)
        assertEquals(12, idx.size)
        assertEquals(12, idx.toSet().size)
        assertEquals(31, idx.first())
        assertEquals(0, idx.last())
        assertTrue(idx.toList().zipWithNext().all { (a, b) -> a > b })
        assertArrayEquals(IntArray(5) { 4 - it }, PointSampler.pick(5, 12))
        // A tight count still gives distinct steps.
        val tight = PointSampler.pick(10, 9)
        assertEquals(9, tight.toSet().size)
    }

    @Test fun progressCountsEveryCall() {
        val seen = ArrayList<Int>()
        PointSampler.dpmSolver2m(start(10), alphas, alphasPrev, 12, none, gaussian(0.0, 1.0), onStep = { seen += it })
        assertEquals((1..12).toList(), seen)
    }
}
