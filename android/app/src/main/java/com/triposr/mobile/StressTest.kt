package com.triposr.mobile

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Stress test that runs on the phone itself: opens every saved project again and again (slowly,
 * then as fast as a finger can tap), turns the view options on and off, and logs memory after
 * each step. A crash or a kill shows up as the next launch's report, with the last step logged.
 * With a model (intent extra "model" in test builds, or "compare models" in the reports screen) it
 * also makes a model from one picture and logs which engine and processor ran and each stage's time.
 */
object StressTest {
    var running by mutableStateOf(false); private set
    var status by mutableStateOf(""); private set
    private var job: Job? = null

    fun stop() { job?.cancel() }

    /** [model]: first make a model with it (see [runModel]), then the open/close rounds. */
    fun start(rounds: Int = 3, model: Generator? = null, onDone: (String) -> Unit = {}) {
        if (running) return
        job = AppState.scope.launch(Dispatchers.Main) {
            running = true
            var modelLine: String? = null
            var steps = 0
            var summary = ""
            try {
                if (model != null) modelLine = runModel(model)
            } catch (e: kotlinx.coroutines.CancellationException) {
                running = false; status = tr("הבדיקה נעצרה אחרי {0} פתיחות", 0); onDone(status); return@launch
            }
            val list = AppState.projects.toList()
            val t0 = System.currentTimeMillis()
            CrashLog.log("STRESS start: ${list.size} projects × ${rounds} rounds · ${memFull()}")
            try {
                if (list.isEmpty()) { summary = tr("אין פרויקטים לבדיקה"); return@launch }
                for (r in 1..rounds) {
                    val rapid = r == rounds
                    for ((i, p) in list.withIndex()) {
                        status = tr("סבב {0}/{1} · פרויקט {2}/{3}", r, rounds, i + 1, list.size) + if (rapid) " ⚡" else ""
                        AppState.open(p)
                        if (rapid) delay(300) else {
                            waitFor { AppState.screen == Screen.Result && AppState.project?.id == p.id }
                            delay(3000) // the print check runs meanwhile
                            AppState.back()
                            delay(600)
                        }
                        steps++
                        CrashLog.log("STRESS ${r}.${i + 1} ${p.id} (${p.triangles} tri): ${memFull()}")
                    }
                    if (rapid) {
                        waitFor { AppState.screen == Screen.Result }
                        delay(3000)
                        while (AppState.screen == Screen.Result && AppState.back()) delay(100)
                    }
                    // What a collection gives back was only waiting for Java; what stays is a real leak.
                    delay(1000)
                    withContext(Dispatchers.IO) { System.gc(); System.runFinalization(); System.gc() }
                    delay(1000)
                    CrashLog.log("STRESS round ${r} after GC: ${memFull()}")
                }
                System.gc()
                delay(1500)
                summary = tr("עבר: {0} פתיחות ב־{1} שניות, בלי קריסה.", steps, (System.currentTimeMillis() - t0) / 1000) + "\n" +
                    tr("שיא זיכרון: Java {0} MB · native {1} MB · סה״כ {2} MB", CrashLog.peakHeap, CrashLog.peakNative, CrashLog.peakPss) +
                    "\n" + tr("עכשיו: {0}", memFull())
                CrashLog.log("STRESS done: ${steps} opens, peak heap ${CrashLog.peakHeap} MB, native ${CrashLog.peakNative} MB, pss ${CrashLog.peakPss} MB")
            } catch (e: kotlinx.coroutines.CancellationException) {
                summary = tr("הבדיקה נעצרה אחרי {0} פתיחות", steps)
                CrashLog.log("STRESS stopped after ${steps} opens")
            } catch (e: Throwable) {
                summary = tr("שגיאה: {0}", e.toString())
                CrashLog.error("stress test", e)
            } finally {
                running = false
                if (modelLine != null) summary = modelLine + "\n" + summary
                status = summary
                onDone(summary)
            }
        }
    }

    /** Makes a model from the same picture with each of [models] in turn (the reports screen's comparison). */
    fun benchmark(models: List<Generator>, onDone: (String) -> Unit = {}) {
        if (running) return
        job = AppState.scope.launch(Dispatchers.Main) {
            running = true
            val lines = ArrayList<String>()
            try {
                for (g in models) lines += runModel(g)
            } catch (e: kotlinx.coroutines.CancellationException) {
                lines += tr("הבדיקה נעצרה")
            } catch (e: Throwable) {
                lines += tr("שגיאה: {0}", e.toString())
                CrashLog.error("model comparison", e)
            } finally {
                running = false
                status = lines.joinToString("\n")
                CrashLog.log("QA bench done: ${lines.size} models")
                onDone(status)
            }
        }
    }

    /**
     * One generation with [g] from [sampleImage], with today's settings. Returns (and logs as
     * "QA bench: …") the run's line from [Engines.record]: engine, processor, seconds per stage.
     */
    private suspend fun runModel(g: Generator): String {
        val ctx = AppState.app
        if (!g.ready(ctx)) {
            val line = "engine=${g.id} SKIPPED: model pack not installed"
            CrashLog.log("QA bench: ${line}")
            return line
        }
        status = tr("יוצר מודל עם {0}…", g.displayName)
        CrashLog.log("STRESS model ${g.id} start · ${memFull()}")
        // Wait for a generation that is already running (e.g. started by the user) to end first.
        while (AppState.isRunning) delay(500)
        val image = withContext(Dispatchers.IO) { sampleImage() }
        val lastRun = Engines.recentRuns(ctx).lastOrNull()
        AppState.setImage(image)
        AppState.start(Settings.backendChoice(ctx), Settings.quality(ctx), Settings.removeBackground(ctx), Settings.smooth(ctx), model = g)
        val end = System.currentTimeMillis() + 30 * 60_000L
        try {
            while (AppState.isRunning && System.currentTimeMillis() < end) delay(500)
        } catch (e: kotlinx.coroutines.CancellationException) {
            AppState.cancel()
            throw e
        }
        if (AppState.isRunning) AppState.cancel()
        val run = Engines.recentRuns(ctx).lastOrNull()?.takeIf { it != lastRun && "engine=${g.id} " in it }
        val line = run ?: "engine=${g.id} FAILED: ${AppState.job?.error ?: "cancelled or timed out"}"
        CrashLog.log("QA bench: ${line} · ${memFull()}")
        return line
    }

    /** The newest photo project's picture, else a drawn mug-like object on white. */
    private fun sampleImage(): Bitmap {
        val ctx = AppState.app
        AppState.projects.toList().firstOrNull { it.group != "craft" && java.io.File(it.dir(ctx), "source.jpg").exists() }
            ?.let { p -> p.source(ctx)?.let { return it } }
        val b = Bitmap.createBitmap(768, 768, Bitmap.Config.ARGB_8888)
        Canvas(b).apply {
            drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            paint.color = Color.rgb(200, 60, 50)
            drawRoundRect(RectF(230f, 220f, 500f, 580f), 40f, 40f, paint)
            paint.style = Paint.Style.STROKE; paint.strokeWidth = 40f
            drawArc(RectF(440f, 300f, 600f, 480f), -90f, 180f, false, paint)
        }
        return b
    }

    private suspend fun memFull() = withContext(Dispatchers.IO) { CrashLog.memFull() }

    private suspend fun waitFor(timeoutMs: Long = 20_000, test: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!test()) {
            if (System.currentTimeMillis() > end) { CrashLog.log("STRESS: step timed out (screen ${AppState.screen})"); return }
            delay(100)
        }
    }

    /** Test builds only (CI): saves [count] sculpted shapes, from light to very dense like TripoSG's. */
    fun seed(count: Int) {
        AppState.scope.launch {
            CrashLog.log("QA seed: making ${count} projects")
            val shapes = Sculpt.Shape.entries
            for (i in 0 until count) {
                runCatching {
                    val levels = listOf(6, 7, 8)[i % 3]
                    val (m, icon) = Sculpt.shape(shapes[i % shapes.size], 60f, levels)
                    AppState.saveProject(m, icon, "sculpt", "", 0.0, emptyMap(), name = "QA ${i + 1}", kind = "sculpt")
                }.onFailure { CrashLog.error("QA seed", it) }
                delay(20)
            }
            CrashLog.log("QA seed done · ${CrashLog.memFull()}")
        }
    }
}
