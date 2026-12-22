package com.triposr.mobile

/**
 * The app's native library (libclayra_mesh.so, from src/main/cpp): meshoptimizer's QEM simplifier.
 * Loaded on first use; when it can't be loaded (JVM unit tests, a broken install) [available] is
 * false and callers use the Kotlin fallbacks.
 */
object NativeMesh {
    /** meshoptimizer's option bits (meshoptimizer.h, v1.3). */
    const val PRUNE = 1 shl 3
    const val REGULARIZE = 1 shl 4
    const val REGULARIZE_LIGHT = 1 shl 6

    @Volatile private var loaded: Boolean? = null

    /** Loads the library once; false (and logged) when it can't be loaded. */
    val available: Boolean
        get() {
            loaded?.let { return it }
            synchronized(this) {
                loaded?.let { return it }
                val ok = runCatching {
                    System.loadLibrary("clayra_mesh")
                    version()
                }.onSuccess { CrashLog.log("Native mesh library loaded (meshoptimizer ${it / 1000}.${it % 1000 / 10})") }
                    .onFailure { CrashLog.log("Native mesh library not loaded, using the Kotlin simplifier: ${it}") }
                    .isSuccess
                loaded = ok
                return ok
            }
        }

    /** For tests: pretend the library is (not) there. */
    internal fun forceAvailable(value: Boolean?) { loaded = value }

    @JvmStatic external fun version(): Int

    /**
     * meshopt_simplifyWithUpdate: [indices], [positions] and [attributes] (attributeCount floats per
     * vertex, attributeCount = weights.size; both may be null) are updated in place. Returns the new
     * index count, -1 on bad input or -2 when native memory ran out. [resultError] (size ≥ 1, may be
     * null) gets the error reached, relative to the mesh extents.
     */
    @JvmStatic external fun simplify(indices: IntArray, positions: FloatArray, attributes: FloatArray?, weights: FloatArray?,
                                     targetIndexCount: Int, targetError: Float, options: Int, resultError: FloatArray?): Int
}
