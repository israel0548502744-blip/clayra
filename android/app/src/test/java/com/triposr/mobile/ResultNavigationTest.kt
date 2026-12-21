package com.triposr.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Build 146: a fresh model's result closed at once ("Screen: Result" then "Back to Projects" 48 ms later).
 * The processing screen's old copy stays composed while the screen change fades it out; when
 * [AppState.showResult] cleared the job it went "back" from the new screen. These steps replay
 * what the screens do, in the order they do it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ResultNavigationTest {
    private val mesh = Mesh(FloatArray(9), FloatArray(9), FloatArray(9), intArrayOf(0, 1, 2))
    private val project = Project("t1", "מודל", 0L, "NPU", "", 20.0, 3, 1, kind = "HUNYUAN_TURBO")

    private fun stack(vararg s: Screen) { AppState.backStack.clear(); AppState.backStack.addAll(s) }

    @Before fun setUp() {
        AppState.job = null
        AppState.mesh = null
        AppState.project = null
        AppState.editOnOpen = false
    }

    @Test fun freshResultStaysOpen() {
        stack(Screen.Home, Screen.Create, Screen.Processing)
        AppState.job = JobState(done = true)
        AppState.mesh = mesh; AppState.project = project
        AppState.showResult()
        assertEquals(null, AppState.job)
        // The fading processing screen now sees no job.
        AppState.processingWithoutJob()
        assertEquals(listOf(Screen.Home, Screen.Projects, Screen.Result), AppState.backStack.toList())
        // Back from the fresh model goes to the gallery.
        assertTrue(AppState.back())
        assertEquals(Screen.Projects, AppState.screen)
    }

    @Test fun backAfterFailureGoesBackOnce() {
        stack(Screen.Home, Screen.Create, Screen.Processing)
        AppState.job = JobState(error = "x")
        AppState.leaveFailed()
        AppState.processingWithoutJob()
        assertEquals(Screen.Create, AppState.screen)
        assertEquals(null, AppState.job)
    }

    @Test fun processingWithoutJobLeavesWhenShown() {
        stack(Screen.Home, Screen.Processing)
        AppState.processingWithoutJob()
        assertEquals(Screen.Home, AppState.screen)
    }

    @Test fun freshModelTurnsOnceOnly() {
        stack(Screen.Home)
        AppState.showNew(mesh, project)
        assertEquals(Screen.Result, AppState.screen)
        assertFalse(AppState.takeSpin("other"))
        assertTrue(AppState.takeSpin(project.id))
        assertFalse(AppState.takeSpin(project.id))
    }

    @Test fun noTurnWhenOpeningForEditing() {
        stack(Screen.Home)
        AppState.editOnOpen = true
        AppState.showNew(mesh, project)
        assertFalse(AppState.takeSpin(project.id))
        AppState.editOnOpen = false
    }
}
