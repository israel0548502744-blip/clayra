package com.triposr.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResultHintsTest {
    @Test fun thinDiffusionResults() {
        // Runs from the user's log: 45K and 65K at 20 steps were thin, 463K and 571K were fine.
        assertTrue(ResultHints.weak(true, 45_000))
        assertTrue(ResultHints.weak(true, 65_000))
        assertTrue(ResultHints.weak(true, 99_999))
        assertFalse(ResultHints.weak(true, 100_000))
        assertFalse(ResultHints.weak(true, 463_000))
        assertFalse(ResultHints.weak(true, 571_000))
    }

    @Test fun onlyDiffusionAndNotEmpty() {
        assertFalse(ResultHints.weak(false, 45_000))
        assertFalse(ResultHints.weak(true, 0))
    }

    @Test fun limitFollowsThePhonesCap() {
        // A phone capped at 300K: thin below 50K.
        assertTrue(ResultHints.weak(true, 45_000, 300_000))
        assertFalse(ResultHints.weak(true, 65_000, 300_000))
    }

    @Test fun spinEaseIsAFullSmoothTurn() {
        assertEquals(0f, ResultHints.spinEase(0f), 1e-6f)
        assertEquals(0.5f, ResultHints.spinEase(0.5f), 1e-6f)
        assertEquals(1f, ResultHints.spinEase(1f), 1e-6f)
        assertEquals(1f, ResultHints.spinEase(1.7f), 1e-6f)
        assertEquals(0f, ResultHints.spinEase(-1f), 1e-6f)
        var last = -1f
        for (i in 0..100) { val v = ResultHints.spinEase(i / 100f); assertTrue(v >= last); last = v }
        // Slow at the ends: the first tenth of the time turns much less than a tenth of the way.
        assertTrue(ResultHints.spinEase(0.1f) < 0.05f)
    }
}
