package com.triposr.mobile

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.StatFs

/**
 * Fills [DeviceInfo] from the real phone (the pure logic is in DeviceProfile.kt). Untested on the
 * JVM: only reads Build, ActivityManager, Runtime and StatFs.
 */
object DeviceReader {
    init {
        DeviceProfile.translate = { he, args -> tr(he, *args) }
    }

    /** The chip alone, without a Context (NpuPack.chip). */
    val soc: SocTable.Detected by lazy {
        SocTable.detect(socManufacturer(), socModel(), Build.HARDWARE.orEmpty(), Build.BOARD.orEmpty())
    }

    private fun socModel() = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL.orEmpty() else ""
    private fun socManufacturer() = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER.orEmpty() else ""

    fun info(ctx: Context, gc: Boolean = false): DeviceInfo {
        val am = ctx.getSystemService(ActivityManager::class.java)
        val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        if (gc) System.gc()
        val rt = Runtime.getRuntime()
        val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        return DeviceInfo(
            manufacturer = Build.MANUFACTURER.orEmpty(), model = Build.MODEL.orEmpty(),
            sdk = Build.VERSION.SDK_INT, release = Build.VERSION.RELEASE.orEmpty(),
            socManufacturer = socManufacturer(), socModel = socModel(),
            hardware = Build.HARDWARE.orEmpty(), board = Build.BOARD.orEmpty(),
            totalRamMb = mem.totalMem shr 20, availRamMb = mem.availMem shr 20, lowRamDevice = am.isLowRamDevice,
            heapMaxMb = rt.maxMemory() shr 20, heapUsedMb = (rt.totalMemory() - rt.freeMemory()) shr 20,
            largeHeap = (ctx.applicationInfo.flags and ApplicationInfo.FLAG_LARGE_HEAP) != 0,
            cores = rt.availableProcessors(),
            freeStorageMb = runCatching { StatFs(dir.path).availableBytes shr 20 }.getOrDefault(0L),
        )
    }

    fun profile(ctx: Context, gc: Boolean = false) = DeviceProfile(info(ctx, gc))

    fun spec(g: Generator): ModelSpec? = ModelSpecs.byId(g.id)

    /** The biggest installed NPU graph of [g] (MB), from the files on disk; the release value when not installed. */
    fun largestGraphMb(ctx: Context, g: Generator): Int {
        val spec = spec(g) ?: return 0
        val sizes = g.pack.files().filter { it.endsWith("_qnn.bin") }.map { (ModelStore.file(ctx, g.pack, it).length() shr 20).toInt() }
        return sizes.maxOrNull()?.takeIf { it > 0 } ?: spec.largestGraphMb
    }

    /** The profile and every model's settings, for the report. */
    fun describe(ctx: Context): String = runCatching { profile(ctx).describe().trimEnd() }.getOrElse { "profile failed: ${it}" }
}
