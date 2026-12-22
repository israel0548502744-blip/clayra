package com.triposr.mobile.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.Height
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Weekend
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.triposr.mobile.AppState
import com.triposr.mobile.CaptureTilt
import com.triposr.mobile.CrashLog
import com.triposr.mobile.ExportFormat
import com.triposr.mobile.Limits
import com.triposr.mobile.Mesh
import com.triposr.mobile.PlaceOnFace
import com.triposr.mobile.PrintFix
import com.triposr.mobile.PrintModel
import com.triposr.mobile.PrintPrefs
import com.triposr.mobile.PrintProcess
import com.triposr.mobile.Printability
import com.triposr.mobile.Solidify
import com.triposr.mobile.Upright
import com.triposr.mobile.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** The print wizard's rebuild works on at most this many triangles (as the print check reads them in full). */
private const val WIZARD_MAX_TRIANGLES = 300_000

/**
 * "Prepare for print", starting from the height (ui report 4, plan items 8-9): (a) the height in mm
 * and the process, (b) a traffic light with the thin-wall map at that size, (c) "make printable" in one
 * tap with a receipt and undo, (d) loose parts to join or delete, (e) the smallest size where the walls
 * pass, (f) ways to stand it and a base, (g) 3MF in mm to a slicer app.
 *
 * [onReplace]: the model changed (new mesh, a line for the user). [onPreview]: show this mesh in the
 * viewer instead of the model (the thickness map, a way to stand), null = the model again.
 * [pitchDeg]: the photo's camera angle when it was measured (CaptureTilt).
 */
@Composable
internal fun PrintWizard(
    mesh: Mesh, print: PrintModel?, busy: Boolean, baseCut: Float, onBaseCut: (Float) -> Unit,
    onBusy: (Boolean) -> Unit, onReplace: (Mesh, String) -> Unit, onPreview: (Mesh?) -> Unit,
    onExport: (ExportFormat, Boolean) -> Unit, pitchDeg: Float? = null, onParts: (() -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var process by remember { mutableStateOf(PrintPrefs.process(ctx)) }
    Section(title = tr("הכנה להדפסה")) {
        if (print == null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(16.dp), color = C.Violet, strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text(tr("בודק את המודל להדפסה…"), color = C.Sub, fontSize = 13.sp)
            }
            return@Section
        }
        val r = print.report
        val measuredH = r.sizeMm[2].coerceAtLeast(1e-3f)
        // (a) The height, and the process.
        var heightText by remember(print) { mutableStateOf(measuredH.roundToInt().toString()) }
        val height = heightText.toFloatOrNull()?.takeIf { it in 5f..1000f }
        val scale = (height ?: measuredH) / measuredH
        StepTitle(1, tr("מה הגובה?"))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(heightText, { t ->
                heightText = t.filter { it.isDigit() || it == '.' }.take(5)
                heightText.toFloatOrNull()?.takeIf { it in 5f..1000f }?.let { h ->
                    // Exports and the next check use this size (the longest side, as the mesh keeps it).
                    mesh.sizeMm = h * r.sizeMm.max() / measuredH
                    PrintPrefs.setHeightMm(ctx, h)
                }
            }, singleLine = true, colors = fieldColors(), shape = RoundedCornerShape(16.dp),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                suffix = { Text(tr("מ״מ"), color = C.Sub) }, modifier = Modifier.width(140.dp),
                leadingIcon = { Icon(Icons.Rounded.Height, null, tint = C.Sub) })
            Text(tr("{0} × {1} מ״מ ברוחב ובעומק", (r.sizeMm[0] * scale).roundToInt(), (r.sizeMm[1] * scale).roundToInt()),
                color = C.Sub, fontSize = 12.sp, modifier = Modifier.weight(1f))
        }
        if (height == null) Text(tr("גובה בין 5 ל-1000 מ״מ"), color = C.Amber, fontSize = 12.sp)
        ChoiceChips(PrintProcess.entries, process, { processLabel(it) }, { process = it; PrintPrefs.setProcess(ctx, it) })

        // (b) Traffic light at that size, with the thickness map.
        val check = remember(print, scale, process) { PrintFix.check(print.thickness, scale, process.wallMm, r.watertight) }
        var heat by remember { mutableStateOf(false) }
        LaunchedEffect(print, scale, process, heat) {
            onPreview(if (heat) withContext(Dispatchers.Default) { Printability.thicknessPreview(print, process.wallMm, scale) } else null)
        }
        StepTitle(2, tr("אפשר להדפיס?"))
        TrafficLight(check, process)
        ToggleRow(tr("הצג מפת עובי"), tr("אדום: דק מ-{0} מ״מ · כתום: עד פי 2", fmt(process.wallMm)), heat) { heat = it }

        // (e) The smallest size where every wall passes.
        if (check.light != PrintFix.Light.GREEN && height != null) {
            val suggest = remember(print, scale, process) {
                PrintFix.suggestHeight(FloatArray(print.thickness.size) { print.thickness[it] * scale }, height, process.wallMm)
            }
            var shown by remember(print, process) { mutableStateOf(false) }
            if (!shown) SoftButton(tr("הצע לי גודל"), Modifier.fillMaxWidth(), Icons.Rounded.Height) { shown = true }
            else if (suggest != null && suggest > height) Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("בגובה {0} מ״מ הדפנות יוצאות תקינות", suggest.roundToInt()), color = C.Text, fontSize = 13.sp, modifier = Modifier.weight(1f))
                TextButton({ heightText = suggest.roundToInt().toString(); mesh.sizeMm = suggest * r.sizeMm.max() / measuredH
                    PrintPrefs.setHeightMm(ctx, suggest) }) { Text(tr("קבע"), color = C.Violet) }
            } else Text(tr("גם בגובה 400 מ״מ יש דפנות דקות מדי. \"הפוך להדפסה\" מעבה אותן."), color = C.Sub, fontSize = 12.sp)
        }

        // (d) Loose parts.
        var parts by remember(mesh) { mutableStateOf<List<PrintFix.Part>?>(null) }
        val decide = remember(mesh) { androidx.compose.runtime.mutableStateMapOf<Int, Boolean>() }  // id -> join
        LaunchedEffect(mesh) {
            parts = runCatching { withContext(Dispatchers.Default) { PrintFix.parts(mesh) } }
                .onFailure { CrashLog.error("print parts", it) }.getOrNull() ?: emptyList()
        }
        parts?.takeIf { it.isNotEmpty() }?.let { list ->
            StepTitle(3, tr("חלקים צפים: {0}", list.size))
            for ((n, part) in list.withIndex()) {
                val join = decide[part.id] ?: part.connectByDefault
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(tr("חלק {0}", n + 1), color = C.Text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text(tr("{0}% מהגוף · במרחק {1} מ״מ", pct(part.share),
                            fmt(part.gapShare * r.sizeMm.max() * scale)), color = C.Sub, fontSize = 12.sp)
                    }
                    for ((value, label) in listOf(true to tr("חבר"), false to tr("מחק"))) {
                        val on = join == value
                        Text(label, color = if (on) Color.White else C.Sub, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(start = 6.dp).clip(CircleShape).background(if (on) C.Violet else C.veil(0x14))
                                .pressable { decide[part.id] = value }.padding(horizontal = 14.dp, vertical = 7.dp))
                    }
                }
            }
        }

        // (c) Make printable: one rebuild with everything above, then a receipt and undo.
        var confirm by remember { mutableStateOf(false) }
        var receipt by remember { mutableStateOf<String?>(null) }
        var undo by remember { mutableStateOf<Mesh?>(null) }
        var progress by remember { mutableStateOf<Float?>(null) }
        fun makePrintable() {
            val h = height ?: measuredH
            val list = parts.orEmpty()
            val connect = list.filter { decide[it.id] ?: it.connectByDefault }.map { it.id }.toSet()
            val delete = list.map { it.id }.toSet() - connect
            val before = mesh
            onBusy(true); progress = 0f; onPreview(null); heat = false
            scope.launch {
                runCatching {
                    withContext(Dispatchers.Default) {
                        val longest = h * r.sizeMm.max() / measuredH
                        val (lo, hi) = PrintFix.bounds(before.positions)
                        val mmPerUnit = longest / (0..2).maxOf { hi[it] - lo[it] }.coerceAtLeast(1e-6f)
                        val rod = maxOf(1.5f, process.wallMm * 1.5f) / mmPerUnit
                        val joined = if (connect.isEmpty() && delete.isEmpty()) before else PrintFix.applyParts(before, delete, connect, rod)
                        val limit = minOf(WIZARD_MAX_TRIANGLES, Limits.maxTriangles(Runtime.getRuntime().maxMemory() shr 20))
                        val s = Solidify.run(joined, longest, wallMm = process.wallMm, maxTriangles = limit, progress = { p -> progress = p })
                        s.mesh.sizeMm = longest
                        val fixed = PrintFix.Fixed(holes = r.holesFilled, connected = connect.size, deleted = delete.size,
                            specks = PrintFix.specks(before), wallBeforeMm = check.minWallMm, wallAfterMm = s.wallMm,
                            wallMm = process.wallMm, hadTexture = before.texture != null)
                        CrashLog.log("Print wizard: height %.0f mm, ${process.name}, joined ${connect.size}, deleted ${delete.size}, wall %.2f mm, %d triangles"
                            .format(java.util.Locale.US, h, s.wallMm, s.mesh.triangleCount))
                        s.mesh to PrintFix.receipt(fixed)
                    }
                }.onSuccess { (m, text) ->
                    undo = before; receipt = text
                    onReplace(m, text)
                }.onFailure {
                    CrashLog.error("print wizard", it)
                    Actions.toast(ctx, tr("התיקון להדפסה נכשל: {0}", it.message))
                }
                onBusy(false); progress = null
            }
        }
        StepTitle(if (parts.isNullOrEmpty()) 3 else 4, tr("הפוך להדפסה"))
        GradientButton(progress?.let { tr("מתקן להדפסה… {0}%", (it * 100).toInt()) } ?: tr("הפוך להדפסה"),
            Modifier.fillMaxWidth(), Icons.Rounded.AutoFixHigh, enabled = !busy && height != null) {
            if (mesh.texture != null) confirm = true else makePrintable()
        }
        Text(tr("סוגר חורים, מטפל בחלקים הצפים ומעבה דפנות ל-{0} מ״מ לפחות, בגובה שבחרת.", fmt(process.wallMm)),
            color = C.Sub, fontSize = 12.sp)
        receipt?.let { text ->
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(C.veil(0x10)).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("✓ " + text, color = C.Green, fontSize = 13.sp, modifier = Modifier.weight(1f))
                undo?.let { prev ->
                    TextButton({ onReplace(prev, tr("התיקון בוטל")); undo = null; receipt = null }) {
                        Icon(Icons.AutoMirrored.Rounded.Undo, null, tint = C.Violet, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(tr("בטל"), color = C.Violet)
                    }
                }
            }
        }
        if (confirm) AlertDialog(
            onDismissRequest = { confirm = false }, containerColor = C.CardHigh,
            title = { Text(tr("להחליף את הטקסטורה בצבעים?"), color = C.Text) },
            text = { Text(tr("התיקון בונה את המודל מחדש. הצבעים נשמרים, אבל הטקסטורה החדה מתחלפת בצבע לכל נקודה. אפשר לבטל אחר כך."), color = C.Sub) },
            confirmButton = { TextButton({ confirm = false; makePrintable() }) { Text(tr("הפוך להדפסה"), color = C.Violet) } },
            dismissButton = { TextButton({ confirm = false }) { Text(tr("ביטול"), color = C.Sub) } },
        )

        // (f) Standing: on which face, a base, a flat cut.
        StepTitle(if (parts.isNullOrEmpty()) 4 else 5, tr("עמידה"))
        var stands by remember(mesh) { mutableStateOf<List<PlaceOnFace.Stand>?>(null) }
        var picked by remember(mesh) { mutableStateOf<Int?>(null) }
        fun turned(s: PlaceOnFace.Stand) = Mesh(PlaceOnFace.apply(mesh.positions, s), Upright.apply(s.rotation, mesh.normals), mesh.colors, mesh.indices)
            .withTextureOf(mesh).also { it.sizeMm = mesh.sizeMm }
        val list = stands
        if (list == null) SoftButton(tr("הצע איך להעמיד"), Modifier.fillMaxWidth(), Icons.Rounded.Weekend, enabled = !busy) {
            scope.launch {
                stands = runCatching { withContext(Dispatchers.Default) { PlaceOnFace.stands(mesh.positions, mesh.indices, 3, pitchDeg) } }
                    .onFailure { CrashLog.error("place on face", it) }.getOrNull() ?: emptyList()
                CrashLog.log("Place on face: " + stands.orEmpty().joinToString { "area %.1f%% tilt %.0f margin %.2f".format(java.util.Locale.US, it.areaShare * 100, it.tiltDeg, it.margin) })
            }
        } else if (list.isEmpty()) Text(tr("לא נמצאה פאה יציבה לעמידה. אפשר להוסיף בסיס."), color = C.Sub, fontSize = 12.sp)
        else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((i, s) in list.withIndex()) {
                    val on = picked == i
                    Text(if (s.tiltDeg < 2f) tr("כמו עכשיו") else tr("עמידה {0}", i + 1), color = if (on) Color.White else C.Sub,
                        fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clip(CircleShape).background(if (on) C.Violet else C.veil(0x14))
                            .pressable { picked = i; heat = false; onPreview(turned(s)) }.padding(horizontal = 14.dp, vertical = 8.dp))
                }
            }
            picked?.let { i ->
                val s = list[i]
                Text(tr("משטח עמידה {0}% · {1}", pct(s.areaShare), if (s.margin > 0.08f) tr("יציב מאוד") else tr("יציב")),
                    color = C.Sub, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GradientButton(tr("העמד כך"), Modifier.weight(1f), enabled = !busy && s.tiltDeg >= 2f) {
                        onPreview(null); onReplace(turned(s), tr("המודל הועמד על הפאה שבחרת")); stands = null; picked = null
                    }
                    SoftButton(tr("בטל"), Modifier.weight(0.6f)) { picked = null; onPreview(null) }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((round, label) in listOf(true to tr("בסיס עגול"), false to tr("בסיס מרובע"))) {
                SoftButton(label, Modifier.weight(1f), enabled = !busy) {
                    val h = height ?: measuredH
                    val longest = h * r.sizeMm.max() / measuredH
                    scope.launch {
                        val m = withContext(Dispatchers.Default) {
                            val (lo, hi) = PrintFix.bounds(mesh.positions)
                            val mmPerUnit = longest / (0..2).maxOf { hi[it] - lo[it] }.coerceAtLeast(1e-6f)
                            PrintFix.addBase(mesh, round, thickness = 3f / mmPerUnit, margin = 3f / mmPerUnit).also { it.sizeMm = null }
                        }
                        // The base adds to the height: the longest side is worked out again from the new shape.
                        m.sizeMm = PrintFix.longestForHeight(m, h + 2f)
                        onPreview(null)
                        onReplace(m, tr("נוסף בסיס של 3 מ״מ. \"הפוך להדפסה\" מאחד אותו עם המודל לגוף אחד."))
                    }
                }
            }
        }
        ToggleRow(tr("חיתוך תחתית שטוחה"), tr("חותך את התחתית כדי שהמודל יעמוד יציב על המגש"), baseCut > 0f) { on -> onBaseCut(if (on) 3f else 0f) }
        if (baseCut > 0f) {
            var cutDraft by remember(baseCut) { mutableFloatStateOf(baseCut) }
            Text(tr("גובה החיתוך: %.0f מ״מ").format(cutDraft), color = C.Text, fontSize = 13.sp)
            Slider(cutDraft, { cutDraft = it.roundToInt().toFloat() }, valueRange = 1f..20f,
                onValueChangeFinished = { onBaseCut(cutDraft) }, colors = sliderColors())
        }

        // (g) To the slicer.
        StepTitle(if (parts.isNullOrEmpty()) 5 else 6, tr("שלח למדפסת"))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GradientButton(tr("פתח ב…"), Modifier.weight(1f), Icons.AutoMirrored.Rounded.OpenInNew, enabled = !busy) { onExport(ExportFormat.THREE_MF, true) }
            SoftButton(tr("שתף STL"), Modifier.weight(0.8f), Icons.Rounded.Share, enabled = !busy) { onExport(ExportFormat.STL, false) }
        }
        Text(tr("3MF במילימטרים, ציר Z למעלה, בגובה {0} מ״מ. נפתח ב-Bambu Handy, OrcaSlicer, PrusaSlicer ו-Cura.", (height ?: measuredH).roundToInt()),
            color = C.Sub, fontSize = 12.sp)
        // Too big for the printer, or easier in pieces: cut it, with pins to join the parts (ui/PartsScreen.kt).
        if (onParts != null) SoftButton(tr("חיתוך לחלקים ופינים"), Modifier.fillMaxWidth(), Icons.Rounded.ContentCut, enabled = !busy) { onParts() }
    }
}

@Composable
private fun StepTitle(n: Int, title: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(22.dp).clip(CircleShape).background(C.veil(0x22)), contentAlignment = Alignment.Center) {
            Text("$n", color = C.Text, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.width(8.dp))
        Text(title, color = C.Text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun TrafficLight(c: PrintFix.Check, process: PrintProcess) {
    val (color, title) = when (c.light) {
        PrintFix.Light.GREEN -> C.Green to tr("מוכן להדפסה")
        PrintFix.Light.ORANGE -> C.Amber to tr("עדין במקומות")
        PrintFix.Light.RED -> C.Red to tr("לא יודפס כמו שהוא")
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        for (l in PrintFix.Light.entries) {
            val lit = l == c.light
            Box(Modifier.padding(end = 4.dp).size(14.dp).clip(CircleShape).background(
                if (!lit) C.veil(0x1A) else when (l) { PrintFix.Light.GREEN -> C.Green; PrintFix.Light.ORANGE -> C.Amber; else -> C.Red }))
        }
        Spacer(Modifier.width(8.dp))
        Column {
            Text(title, color = color, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(if (c.minWallMm.isNaN()) tr("עובי הדפנות לא נמדד")
                else tr("הדופן הדקה ביותר {0} מ״מ · {1}% מהמשטח דק מ-{2} מ״מ", fmt(c.minWallMm), pct(c.thinShare), fmt(process.wallMm)),
                color = C.Sub, fontSize = 12.sp)
        }
    }
}

private fun processLabel(p: PrintProcess) = when (p) {
    PrintProcess.FDM -> tr("FDM (פיה 0.4)")
    PrintProcess.RESIN -> tr("שרף")
}

private fun fmt(x: Float) = "%.1f".format(java.util.Locale.US, x)
private fun pct(x: Float) = if (x * 100 < 1f) "%.1f".format(java.util.Locale.US, x * 100) else (x * 100).roundToInt().toString()

/** "Open in…": the 3MF to an app that opens it (Bambu Handy, OrcaSlicer), or any app it can be sent to. */
internal fun openIn(ctx: Context, uri: Uri, format: ExportFormat) {
    val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, format.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    val send = Intent(Intent.ACTION_SEND).setType(format.mime).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    val chooser = Intent.createChooser(view, tr("פתח ב…")).putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(send))
    runCatching { ctx.startActivity(chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        .onFailure { Actions.share(ctx, uri, format) }
}

/** Create screen: the print-mode switch (FieldRepair runs inside the engines when it is on). */
@Composable
internal fun PrintModeRow() {
    val ctx = LocalContext.current
    var on by remember { mutableStateOf(PrintPrefs.printMode(ctx)) }
    ToggleRow(tr("מצב הדפסה"), tr("סוגר חללים, מסיר חלקים צפים ומעבה דפנות דקות כבר בזמן היצירה"), on) {
        on = it; PrintPrefs.setPrintMode(ctx, it)
    }
}

/** Create screen: the photo was taken pointing down (CaptureTilt); a side view gives a straighter model. */
@Composable
internal fun CameraAngleHint(onRetake: () -> Unit) {
    val pitch = CaptureTilt.pitchFor(AppState.input) ?: return
    if (pitch <= CaptureTilt.HINT_DEG) return
    Row(Modifier.fillMaxWidth().glass(RoundedCornerShape(18.dp)).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Rounded.CameraAlt, null, tint = C.Amber, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(tr("צלם בגובה האובייקט"), color = C.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(tr("הטלפון היה מופנה {0}° למטה. צילום מהצד, בגובה האובייקט, נותן מודל ישר ומדויק יותר.", pitch.roundToInt()),
                color = C.Sub, fontSize = 12.sp)
        }
        TextButton(onRetake) { Text(tr("צלם שוב"), color = C.Violet) }
    }
}
