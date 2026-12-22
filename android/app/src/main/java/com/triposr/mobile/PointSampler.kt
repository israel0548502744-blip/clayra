package com.triposr.mobile

import android.content.Context
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The samplers of SPAR3D's point stage (TripoEngine.pointCloud), as pure math so they can be checked on
 * the JVM with an analytic denoiser (PointSamplerTest). Both walk the pack's respaced schedule
 * ([alphas] = alphas_cumprod at each respaced step, noisiest last; [alphasPrev] the one before it, 1 for
 * step 0) and return the last prediction of the clean cloud, clipped by [clip] (index, value).
 *
 * - [ddim]: the reference sampler (convert/export_spar3d.py run_pdiff_numpy), one denoiser call per step.
 * - [dpmSolver2m]: DPM-Solver++ 2M (multistep, data prediction) on [steps] of the same respaced steps:
 *   12 calls instead of 32 with the same graphs (with guidance, 24 graph runs instead of 64).
 */
object PointSampler {
    /** The noise the denoiser sees in [x] at respaced step [i] (guidance already mixed in). */
    fun interface Eps { fun at(x: DoubleArray, i: Int): DoubleArray }

    /** "Fast points": SPAR3D's point stage with [FAST_STEPS] DPM-Solver++ steps. Off until the user compares. */
    const val FAST_STEPS = 12
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    fun fast(ctx: Context) = prefs(ctx).getBoolean("spar3d_fast_points", false)
    fun setFast(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("spar3d_fast_points", v).apply()

    /** DDIM (eta 0) over every respaced step, noisiest first; [onStep] gets the number of steps done. */
    fun ddim(x: DoubleArray, alphas: DoubleArray, alphasPrev: DoubleArray, clip: (Int, Double) -> Double, eps: Eps,
             onStep: (Int) -> Unit = {}, cancelled: () -> Boolean = { false }): DoubleArray {
        val n = x.size
        var x0 = DoubleArray(n)
        for ((done, i) in (alphas.size - 1 downTo 0).withIndex()) {
            if (cancelled()) throw kotlin.coroutines.cancellation.CancellationException()
            val e = eps.at(x, i)
            val a = alphas[i]; val ap = alphasPrev[i]
            val ra = sqrt(1 / a); val rm = sqrt(1 / a - 1)
            x0 = DoubleArray(n) { k -> clip(k, ra * x[k] - rm * e[k]) }
            val sa = sqrt(ap); val sb = sqrt(1 - ap)
            for (k in 0 until n) {
                val ek = (ra * x[k] - x0[k]) / rm
                x[k] = x0[k] * sa + sb * ek
            }
            onStep(done + 1)
        }
        return x0
    }

    /**
     * Which of [total] respaced steps [steps] calls use, noisiest first, all different, ending on step 0:
     * (total − 1)·u^1.5 for u from 1 to 0, denser towards the clean end where the noise level changes fastest
     * (on the analytic test this is closer to the exact result than evenly spaced steps).
     */
    fun pick(total: Int, steps: Int): IntArray {
        if (steps >= total) return IntArray(total) { total - 1 - it }
        val out = LinkedHashSet<Int>()
        for (k in 0 until steps) {
            val u = if (steps == 1) 0.0 else 1.0 - k.toDouble() / (steps - 1)
            out += Math.round((total - 1) * u.pow(1.5)).toInt()
        }
        // Rounding can repeat a step near the end: fill with the nearest unused ones so the count stays [steps].
        var fill = 0
        while (out.size < steps) { if (fill !in out) out += fill; fill++ }
        return out.sortedDescending().toIntArray()
    }

    /**
     * DPM-Solver++ 2M (Lu et al. 2022, the multistep second-order solver on the data prediction) over
     * [pick] (total, [steps]). The last two updates are first order ("lower order final", as diffusers does
     * below 15 steps), and the last one lands on the clean cloud (alphasPrev of step 0, normally 1).
     */
    fun dpmSolver2m(x: DoubleArray, alphas: DoubleArray, alphasPrev: DoubleArray, steps: Int, clip: (Int, Double) -> Double, eps: Eps,
                    onStep: (Int) -> Unit = {}, cancelled: () -> Boolean = { false }): DoubleArray {
        val n = x.size
        val idx = pick(alphas.size, steps)
        val k = idx.size
        var x0 = DoubleArray(n)
        var x0Prev: DoubleArray? = null
        var hPrev = 0.0
        for (s in 0 until k) {
            if (cancelled()) throw kotlin.coroutines.cancellation.CancellationException()
            val i = idx[s]
            val a = alphas[i]
            val at = sqrt(a); val st = sqrt(1 - a)
            val e = eps.at(x, i)
            x0 = DoubleArray(n) { j -> clip(j, (x[j] - st * e[j]) / at) }
            val next = if (s < k - 1) alphas[idx[s + 1]] else alphasPrev[i]
            onStep(s + 1)
            if (next >= 1.0 - 1e-12) { for (j in 0 until n) x[j] = x0[j]; break }
            val an = sqrt(next); val sn = sqrt(1 - next)
            val h = ln(an / sn) - ln(at / st)
            val prev = x0Prev
            val second = prev != null && s < k - 2
            val r = if (second) hPrev / h else 0.0
            val c = -an * (exp(-h) - 1)
            for (j in 0 until n) {
                val d = if (second) (1 + 1 / (2 * r)) * x0[j] - (1 / (2 * r)) * prev!![j] else x0[j]
                x[j] = (sn / st) * x[j] + c * d
            }
            x0Prev = x0; hPrev = h
        }
        return x0
    }
}
