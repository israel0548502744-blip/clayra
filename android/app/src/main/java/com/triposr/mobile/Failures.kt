package com.triposr.mobile

/**
 * Why a generation failed, in plain Hebrew, and what the button under it does. Pure (no Android),
 * so the mapping is unit-tested on the JVM (FailuresTest).
 *
 * [explain] takes the job's error text (the exception's message) and [JobState.errorTech]
 * (the exception classes and the messages of their causes), and picks the first kind that fits.
 */
object Failures {
    enum class Kind { OUT_OF_MEMORY, NPU_LOAD, MISSING_FILES, STORAGE_FULL, START_CHECK, NO_SHAPE, CANCELLED, UNKNOWN }

    /** What the main button does. */
    enum class Action {
        /** Close every open model session first, then run the same job again. */
        RETRY_FREED,
        /** Run the same job again (same picture and settings). */
        RETRY,
        /** Open the models screen, where the files are downloaded again. */
        OPEN_MODELS,
        /** Back to the create screen to pick another picture. */
        NEW_PHOTO,
    }

    class Explained(
        val kind: Kind,
        /** One or two plain sentences for the user. */
        val message: String,
        val action: Action,
        val actionLabel: String,
        /** Offer "send a report" beside the main button. */
        val report: Boolean,
        /** The technical text, shown only under "details". */
        val details: String,
    )

    /** [JobState.errorTech] for the lab app's start check refusing a retry (its message is already for the user). */
    const val START_CHECK = "StartCheck"

    private val OOM = listOf("outofmemoryerror", "failed to allocate", "bad_alloc", "out of memory")
    private val STORAGE = listOf("enospc", "no space left", "not enough space", "disk full")
    private val MISSING = listOf("filenotfoundexception", "no such file", "enoent", "protobuf parsing failed",
        "is not a valid onnx", "file doesn't exist", "unexpected end of", "truncated",
        "לא הורד", "להוריד", "לא תואמת לגרסת",
        // The same messages in the English UI.
        "not downloaded", "hasn't been downloaded", "download the model", "download ", "doesn't match this app version")
    private val NPU = listOf("qnn", "htp", "context binary", "ctx_qnn", "rpcmem", "graph finalize", "על אף מעבד", "on any processor")
    private val NO_SHAPE = listOf("לא נמצא אובייקט", "לא מצא צורה", "no object found", "didn't find a shape")
    private val CANCEL = listOf("cancellationexception", "interruptedexception", "cancelled", "canceled")

    fun classify(error: String?, tech: String?): Kind {
        if (tech == START_CHECK) return Kind.START_CHECK
        val all = "${error.orEmpty()} ${tech.orEmpty()}".lowercase()
        fun has(words: List<String>) = words.any { it in all }
        return when {
            has(OOM) -> Kind.OUT_OF_MEMORY
            has(STORAGE) -> Kind.STORAGE_FULL
            has(NO_SHAPE) -> Kind.NO_SHAPE
            has(MISSING) -> Kind.MISSING_FILES
            has(NPU) -> Kind.NPU_LOAD
            has(CANCEL) -> Kind.CANCELLED
            else -> Kind.UNKNOWN
        }
    }

    /** Hebrew letters: the text was written for the user (a model's own explanation), not a stack message. */
    private fun forUser(s: String?) = s != null && s.any { it in '\u05D0'..'\u05EA' }

    fun explain(error: String?, tech: String?): Explained {
        val kind = classify(error, tech)
        val details = listOfNotNull(error?.takeIf { it.isNotBlank() }, tech?.takeIf { it.isNotBlank() && it != START_CHECK })
            .joinToString("\n")
        val retry = tr("נסה שוב")
        return when (kind) {
            Kind.OUT_OF_MEMORY -> Explained(kind,
                tr("לא היה מספיק זיכרון כי מודל קודם עדיין טעון. שחררתי אותו, אפשר לנסות שוב."),
                Action.RETRY_FREED, retry, false, details)
            Kind.NPU_LOAD -> Explained(kind,
                tr("שבב הבינה המלאכותית (NPU) לא הצליח לטעון את המודל. שחררתי את מה שהיה טעון, אפשר לנסות שוב. אם זה חוזר, סגור את האפליקציה ופתח אותה מחדש."),
                Action.RETRY_FREED, retry, true, details)
            Kind.MISSING_FILES -> Explained(kind,
                tr("חלק מקבצי המודל חסרים או שההורדה לא הושלמה. צריך להוריד אותם שוב."),
                Action.OPEN_MODELS, tr("למסך ההורדות"), false, details)
            Kind.STORAGE_FULL -> Explained(kind,
                tr("אין מספיק מקום פנוי בטלפון. פנה מקום (תמונות, סרטונים או מודלים שלא צריך) ונסה שוב."),
                Action.RETRY, retry, false, details)
            Kind.START_CHECK -> Explained(kind,
                error?.takeIf { forUser(it) } ?: tr("אי אפשר להתחיל עכשיו. סגור אפליקציות אחרות ונסה שוב."),
                Action.RETRY, retry, false, details)
            Kind.NO_SHAPE -> Explained(kind,
                error?.takeIf { forUser(it) } ?: tr("לא נמצאה צורה בתמונה. נסה תמונה אחרת."),
                Action.NEW_PHOTO, tr("בחר תמונה אחרת"), false, details)
            Kind.CANCELLED -> Explained(kind, tr("היצירה בוטלה."), Action.RETRY, tr("התחל שוב"), false, details)
            Kind.UNKNOWN -> Explained(kind,
                // A model's own Hebrew explanation (e.g. "this model runs only on the NPU") says more than a generic line.
                error?.takeIf { forUser(it) } ?: tr("משהו השתבש ביצירת המודל. אפשר לנסות שוב, ואם זה חוזר, שלח לנו דוח."),
                Action.RETRY, retry, true, details)
        }
    }

    /** [JobState.errorTech] for [e]: its class and the classes and messages of its causes. */
    fun techOf(e: Throwable): String =
        generateSequence(e) { it.cause }.take(4).mapIndexed { i, t ->
            if (i == 0) t.javaClass.simpleName else "${t.javaClass.simpleName}: ${t.message.orEmpty().take(160)}"
        }.joinToString(" <- ")
}

/** Small checks for the result screen, pure for the JVM tests (ResultHintsTest). */
object ResultHints {
    /** Below this a diffusion model's surface is thin: half-made parts and holes (45K and 65K seen at 20 steps). */
    const val WEAK_TRIANGLES = 100_000

    /**
     * Whether a diffusion model's result looks thin. [maxTriangles] is this phone's cap (smaller
     * heaps cap lower): the limit scales with it, so a phone that caps at 300K isn't always told "thin".
     */
    fun weak(diffusion: Boolean, triangles: Int, maxTriangles: Int = Limits.REF_MAX_TRIANGLES): Boolean =
        diffusion && triangles in 1 until minOf(WEAK_TRIANGLES, maxTriangles / 6)

    /** The welcome turn: 0..1 time to 0..1 of a full turn, slow at both ends. */
    fun spinEase(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return ((1 - kotlin.math.cos(Math.PI * x)) / 2).toFloat()
    }
}
