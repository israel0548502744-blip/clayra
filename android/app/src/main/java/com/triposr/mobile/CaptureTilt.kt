package com.triposr.mobile

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.lang.ref.WeakReference
import kotlin.math.asin
import kotlin.math.sqrt

/**
 * How far down the camera looked when the photo was taken (quality report א5). Models that rebuild
 * the object as the camera saw it (Stable Fast 3D, SPAR3D) lean it by about that angle; a photo
 * from the object's height avoids it, and a known angle helps stand the result up (Upright, PlaceOnFace).
 *
 * The app takes photos through the phone's camera app, which gives no angle and stops our sensors
 * while it is open. So the angle is read from the gravity sensor for a moment right after the photo
 * comes back (the phone is usually still held as it was). Gallery photos have none (EXIF has no
 * tilt), and nothing is shown for them.
 */
object CaptureTilt {
    /** Pointing down more than this: the hint "photograph at the object's height". */
    const val HINT_DEG = 25f

    /**
     * Degrees the back camera points below the horizon, from the gravity reading (device axes:
     * x right, y up the screen, z out of the screen; at rest the reading points up). Flat on a table
     * face up = 90, upright = 0, pointing up = negative.
     */
    fun pitchDown(ax: Float, ay: Float, az: Float): Float {
        val l = sqrt(ax * ax + ay * ay + az * az)
        if (l < 1e-3f) return 0f
        return Math.toDegrees(asin((az / l).coerceIn(-1f, 1f).toDouble())).toFloat()
    }

    private var image: WeakReference<Any>? = null
    /** The angle of the picture now on the create screen (state, so the hint follows it). */
    var current by mutableStateOf<Float?>(null); private set

    fun set(forImage: Any?, pitch: Float?) {
        image = forImage?.let { WeakReference(it) }
        current = if (forImage != null) pitch else null
        if (pitch != null) CrashLog.log("Capture tilt: camera %.0f deg below the horizon".format(java.util.Locale.US, pitch))
    }

    /** The angle measured for [forImage] (the very bitmap), or null. */
    fun pitchFor(forImage: Any?): Float? = if (forImage != null && image?.get() === forImage) current else null

    /** Kept with the project (a small file beside its picture). */
    fun save(dir: File, pitch: Float?) {
        val f = File(dir, "capture_tilt.txt")
        runCatching { if (pitch != null) f.writeText("%.1f".format(java.util.Locale.US, pitch)) else f.delete() }
    }

    fun load(dir: File): Float? = runCatching { File(dir, "capture_tilt.txt").takeIf { it.exists() }?.readText()?.trim()?.toFloat() }.getOrNull()

    /**
     * Reads gravity for [ms] and gives the average angle on the main thread (null without a sensor
     * or a reading). Called when the camera app returns a photo.
     */
    fun measure(ctx: Context, ms: Long = 700, done: (Float?) -> Unit) {
        val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val sensor = sm?.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (sm == null || sensor == null) { done(null); return }
        val sum = FloatArray(3); var n = 0
        val listener = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) { for (k in 0..2) sum[k] += e.values[k]; n++ }
            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        runCatching { sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME, main) }
            .onFailure { done(null); return }
        main.postDelayed({
            sm.unregisterListener(listener)
            done(if (n == 0) null else pitchDown(sum[0] / n, sum[1] / n, sum[2] / n))
        }, ms)
    }
}
