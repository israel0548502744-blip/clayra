package com.triposr.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Failures: each known failure gets its plain sentence and the button that fits it. */
class FailuresTest {
    private fun kind(error: String?, tech: String? = null) = Failures.classify(error, tech)

    @Test fun outOfMemoryByClass() {
        val e = Failures.explain(null, "OutOfMemoryError")
        assertEquals(Failures.Kind.OUT_OF_MEMORY, e.kind)
        assertEquals("לא היה מספיק זיכרון כי מודל קודם עדיין טעון. שחררתי אותו, אפשר לנסות שוב.", e.message)
        assertEquals(Failures.Action.RETRY_FREED, e.action)
        assertEquals("נסה שוב", e.actionLabel)
        assertFalse(e.report)
    }

    @Test fun outOfMemoryByMessage() {
        // The SF3D-after-Turbo crash (build 145): Java heap ran out inside the encoder.
        val msg = "Failed to allocate a 268435472 byte allocation with 25165824 free bytes and 190MB until OOM, target footprint 536870912"
        assertEquals(Failures.Kind.OUT_OF_MEMORY, kind(msg, "OutOfMemoryError"))
        assertEquals(Failures.Kind.OUT_OF_MEMORY, kind(msg))
        assertEquals(Failures.Kind.OUT_OF_MEMORY, kind("std::bad_alloc", "OrtException"))
    }

    @Test fun npuContextLoad() {
        val e = Failures.explain("Error code - ORT_FAIL - message: QNN failed to create context from binary", "OrtException")
        assertEquals(Failures.Kind.NPU_LOAD, e.kind)
        assertEquals(Failures.Action.RETRY_FREED, e.action)
        assertTrue(e.report)
        assertEquals(Failures.Kind.NPU_LOAD, kind("לא הצלחתי לטעון את המודל על אף מעבד: graph finalize failed"))
    }

    @Test fun missingOrPartialFiles() {
        val e = Failures.explain("חבילת Hunyuan3D-2mini לא הורדה (hn_dit0_sm8750_ctx.onnx)", "IllegalStateException")
        assertEquals(Failures.Kind.MISSING_FILES, e.kind)
        assertEquals(Failures.Action.OPEN_MODELS, e.action)
        assertEquals(Failures.Kind.MISSING_FILES, kind("צריך להוריד קודם את SPAR3D (הגדרות › מודלים ומעבדים)"))
        // A half-downloaded graph: the load fails to parse it, even when wrapped by "no processor could load it".
        assertEquals(Failures.Kind.MISSING_FILES,
            kind("לא הצלחתי לטעון את המודל על אף מעבד: Load model from /data/x.onnx failed:Protobuf parsing failed."))
        assertEquals(Failures.Kind.MISSING_FILES, kind("/data/user/0/x/hn_vae_kv.onnx", "FileNotFoundException"))
        assertEquals(Failures.Kind.MISSING_FILES, kind("SPAR3D pack not downloaded (x.onnx)"))
    }

    @Test fun storageFull() {
        val e = Failures.explain("write failed: ENOSPC (No space left on device)", "IOException")
        assertEquals(Failures.Kind.STORAGE_FULL, e.kind)
        assertEquals(Failures.Action.RETRY, e.action)
    }

    @Test fun startCheckKeepsItsOwnWords() {
        val msg = "אין כרגע מספיק זיכרון פנוי בטלפון ל-Hunyuan (פנוי 900 MB, צריך 2100 MB). סגור אפליקציות אחרות ונסה שוב."
        val e = Failures.explain(msg, Failures.START_CHECK)
        assertEquals(Failures.Kind.START_CHECK, e.kind)
        assertEquals(msg, e.message)
        assertEquals(Failures.Action.RETRY, e.action)
        // The marker is not shown as a detail.
        assertEquals(msg, e.details)
    }

    @Test fun noShapeOffersAnotherPicture() {
        val msg = "Hunyuan3D-2mini לא מצא צורה. נסה תמונה אחרת."
        val e = Failures.explain(msg, "IllegalStateException")
        assertEquals(Failures.Kind.NO_SHAPE, e.kind)
        assertEquals(msg, e.message)
        assertEquals(Failures.Action.NEW_PHOTO, e.action)
    }

    @Test fun cancelled() {
        assertEquals(Failures.Kind.CANCELLED, kind(null, "CancellationException"))
        assertEquals(Failures.Action.RETRY, Failures.explain(null, "CancellationException").action)
    }

    @Test fun unknownIsShortWithReportAndDetailsHidden() {
        val e = Failures.explain("index 7 out of bounds for length 7", "ArrayIndexOutOfBoundsException")
        assertEquals(Failures.Kind.UNKNOWN, e.kind)
        assertEquals("משהו השתבש ביצירת המודל. אפשר לנסות שוב, ואם זה חוזר, שלח לנו דוח.", e.message)
        assertTrue(e.report)
        assertTrue(e.details.contains("ArrayIndexOutOfBoundsException"))
        assertTrue(e.details.contains("out of bounds"))
        assertFalse(e.message.contains("bounds"))
    }

    @Test fun unknownHebrewReasonIsShownAsIs() {
        val msg = "המודל הזה רץ רק על ה-NPU"
        val e = Failures.explain(msg, "IllegalStateException")
        assertEquals(Failures.Kind.UNKNOWN, e.kind)
        assertEquals(msg, e.message)
    }

    @Test fun techOfListsCauses() {
        val e = IllegalStateException("outer", OutOfMemoryError("Failed to allocate 10 bytes"))
        val t = Failures.techOf(e)
        assertTrue(t, t.startsWith("IllegalStateException"))
        assertTrue(t, t.contains("OutOfMemoryError: Failed to allocate 10 bytes"))
        assertEquals(Failures.Kind.OUT_OF_MEMORY, kind(e.message, t))
    }
}
