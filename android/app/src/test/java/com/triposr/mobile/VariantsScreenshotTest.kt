package com.triposr.mobile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import com.triposr.mobile.ui.CreateScreen
import com.triposr.mobile.ui.ProcessingScreen
import com.triposr.mobile.ui.ProjectsScreen
import com.triposr.mobile.ui.ResultScreen
import com.triposr.mobile.ui.SpaceBackground
import com.triposr.mobile.ui.TripoTheme
import com.triposr.mobile.ui.VariantChoice
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import java.io.File
import kotlin.math.sqrt

/** The screens of "several results of one photo" render, with a project of three results (build/screenshots/variants_*). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w412dp-h915dp-xxhdpi")
class VariantsScreenshotTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun shot(name: String, content: @Composable () -> Unit) {
        captureRoboImage("build/screenshots/variants_$name.png") {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                TripoTheme(animations = false) {
                    Box(Modifier.fillMaxSize()) { SpaceBackground(); Column(Modifier.fillMaxSize()) { content() } }
                }
            }
        }
    }

    private fun picture(color: Int): Bitmap = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).also {
        val c = Canvas(it)
        c.drawColor(0xFFDDE6F0.toInt())
        c.drawCircle(128f, 128f, 80f, Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color })
    }

    private fun sphere(): Mesh {
        val res = 32; val r = TripoEngine.RADIUS; val step = 2 * r / (res - 1)
        val f = FloatArray(res * res * res) { idx ->
            val x = -r + idx / (res * res) * step; val y = -r + idx / res % res * step; val z = -r + idx % res * step
            0.5f - sqrt(x * x + y * y + z * z)
        }
        return SurfaceNets.extract(f, res, r)
    }

    private lateinit var project: Project

    @Before
    fun setUp() {
        I18n.setChoice(ctx, I18n.Choice.HE); I18n.init(ctx)
        ReflectionHelpers.setStaticField(Build::class.java, "SOC_MANUFACTURER", "QTI")
        ReflectionHelpers.setStaticField(Build::class.java, "SOC_MODEL", "SM8750")
        val base = Project("v1", "ספל", 1_766_000_000_000, "NPU", "SF3D", 19.6, 34000, 68000, kind = "SF3D")
        project = base.withVariants(listOf(
            Variant(Variants.MAIN_FILE, "SF3D", 0, 19.6, 68000, 34000, "Stable Fast 3D", "NPU"),
            Variant("variant_2.bin", "HUNYUAN_TURBO", 0, 22.3, 571000, 285000, "Turbo", "NPU"),
            Variant("variant_3.bin", "SPAR3D", 0, 31.0, 90000, 45000, "SPAR3D", "NPU"),
        ))
        val dir = project.dir(ctx).apply { mkdirs() }
        File(dir, "thumb.png").outputStream().use { picture(0xFF7C5CFF.toInt()).compress(Bitmap.CompressFormat.PNG, 100, it) }
        for ((i, v) in project.allVariants.withIndex())
            File(dir, v.renderFile).outputStream().use { picture(listOf(0xFFE07A3F, 0xFF2EB88A, 0xFFE0457B)[i].toInt()).compress(Bitmap.CompressFormat.PNG, 100, it) }
        File(dir, "meta.json").writeText(Variants.toJson(project).toString())
        AppState.reloadProjects()
        AppState.job = null
    }

    @Test fun projectsListShowsOneCardWithABadge() {
        assertEquals(3, AppState.projects.single { it.id == "v1" }.variantCount)
        shot("projects") { ProjectsScreen() }
    }

    @Test fun resultShowsTheVariants() {
        val m = sphere()
        AppState.mesh = m; AppState.originalMesh = m
        AppState.project = AppState.projects.single { it.id == "v1" }
        AppState.variantIndex = 1
        shot("result") { ResultScreen() }
        AppState.variantIndex = 0
    }

    @Test fun processingShowsTheBatch() {
        AppState.framed = picture(0xFF7C5CFF.toInt())
        AppState.job = JobState(stage = Stage.DENOISE, stageProgress = 0.4f, status = "בניית הצורה", backend = Backend.NPU,
            plan = Generator.HUNYUAN_TURBO.stages, model = "Turbo", batch = Batch(1, 4, "גרסה 2 מתוך 4", listOf("גרסה 1 · 22 שנ׳")))
        shot("processing") { ProcessingScreen() }
        AppState.job = null
    }

    @Test fun createShowsTheChoice() {
        VariantChoice.set(ctx, 4)
        AppState.input = picture(0xFF2EB88A.toInt())
        shot("create") { CreateScreen({}, {}, {}) }
        AppState.input = null
        VariantChoice.set(ctx, 1)
    }
}
