package com.triposr.mobile.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallSplit
import androidx.compose.material.icons.rounded.CenterFocusStrong
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import com.triposr.mobile.CrashLog
import com.triposr.mobile.ExportFormat
import com.triposr.mobile.Mesh
import com.triposr.mobile.MeshTools
import com.triposr.mobile.MeshView
import com.triposr.mobile.Parts
import com.triposr.mobile.PrintModel
import com.triposr.mobile.Project
import com.triposr.mobile.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/** What a cut or a split gave: the parts set out on the plate, a picture for the viewer, and what to say about it. */
private class PartsResult(val laid: List<Parts.Part>, val kinds: List<String>, val preview: Mesh, val lines: List<Pair<Boolean, String>>)

/**
 * Cuts the print model ([print], from the result screen's print check) into parts: a plane cut with
 * dowel pins, or the separate bodies one by one. The parts are exported together (one 3MF, laid out
 * on the plate) or one by one (STL), and can be kept in the project's parts/ folder; the model itself
 * is never changed.
 */
@Composable
internal fun PartsScreen(project: Project, print: PrintModel, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val src = print.mesh
    var mode by remember { mutableIntStateOf(0) }           // 0 plane cut, 1 separate bodies
    var axis by remember { mutableIntStateOf(2) }
    var tilt by remember { mutableFloatStateOf(0f) }
    var turn by remember { mutableFloatStateOf(0f) }
    var frac by remember { mutableFloatStateOf(0.5f) }
    var pins by remember { mutableIntStateOf(-1) }           // 0 none, -1 automatic, 1..3
    var busy by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<PartsResult?>(null) }
    var preview by remember { mutableStateOf<Mesh?>(null) }
    var view by remember { mutableStateOf<MeshView?>(null) }
    var saved by remember { mutableStateOf(readSaved(ctx, project)) }
    var note by remember { mutableStateOf<String?>(null) }
    androidx.activity.compose.BackHandler { if (result != null) result = null else onClose() }

    val normal = remember(axis, tilt, turn) { Parts.normal(axis, tilt, turn) }
    val range = remember(normal) { Parts.range(src, normal) }
    // The plane in the viewer, redrawn a moment after the sliders stop (two colours, a white frame).
    LaunchedEffect(normal, frac, mode, result) {
        val r = result
        if (r != null) { preview = r.preview; return@LaunchedEffect }
        if (mode == 1) { preview = src.let { Parts.platePreview(listOf(Parts.Part("", it))) }; return@LaunchedEffect }
        delay(40)
        preview = withContext(Dispatchers.Default) { Parts.planePreview(src, Parts.planeAt(src, normal, frac)) }
    }

    fun names(): Pair<String, String> = when (axis) {
        0 -> tr("חלק ימני") to tr("חלק שמאלי")
        1 -> tr("חלק אחורי") to tr("חלק קדמי")
        else -> tr("חלק תחתון") to tr("חלק עליון")
    }

    fun doCut() {
        busy = tr("חותך…")
        scope.launch {
            runCatching {
                withContext(Dispatchers.Default) {
                    val t0 = System.nanoTime()
                    val plane = Parts.planeAt(src, normal, frac)
                    val c = Parts.cut(src, plane, pins)
                    val (lowName, highName) = names()
                    val list = ArrayList<Parts.Part>()
                    list += Parts.Part(lowName, c.below, c.normal)
                    list += Parts.Part(highName, c.above, DoubleArray(3) { -c.normal[it] })
                    c.pins.forEachIndexed { i, p -> list += Parts.Part(tr("פין {0}", i + 1), Parts.pinMesh(p)) }
                    val kinds = list.indices.map { if (it < 2) Parts.KIND_HALF else Parts.KIND_PIN }
                    val laid = Parts.layout(list)
                    CrashLog.log(("Parts cut: %d tris, axis=%d tilt=%.0f turn=%.0f at=%.2f pins=%d->%d r=%.2fmm skipped=%d " +
                        "loops=%d areas=%d watertight=%s in %.2fs (%s) · %s").format(src.triangleCount, axis, tilt, turn, frac, pins,
                        c.pins.size, c.pinRadius, c.pinsSkipped, c.loops, c.regions, c.watertight, (System.nanoTime() - t0) / 1e9,
                        c.timing, CrashLog.mem()))
                    val lines = ArrayList<Pair<Boolean, String>>()
                    lines += c.watertight to (if (c.watertight) tr("שני החלקים אטומים, החתך נסגר במשטח שטוח")
                        else tr("החתך לא נסגר לגמרי: כדאי קודם \"תיקון להדפסה\" בלשונית בדיקה"))
                    if (c.pins.isNotEmpty()) lines += true to tr("{0} פינים בקוטר {1} מ״מ, חור בעומק {2} מ״מ בכל חצי, מרווח {3} מ״מ",
                        c.pins.size, "%.1f".format(c.pinRadius * 2), "%.1f".format(c.pins.minOf { it.depth }), "%.1f".format(Parts.TOLERANCE_MM))
                    if (pins != 0 && c.pinsSkipped > 0) lines += false to
                        (if (c.pins.isEmpty()) tr("החתך צר מדי לפינים: אפשר להדביק את החלקים") else tr("באזורים צרים לא היה מקום לפין"))
                    if (c.regions > 1) lines += true to tr("החתך עובר ב-{0} אזורים נפרדים", c.regions)
                    PartsResult(laid, kinds, Parts.cutPreview(c), lines)
                }
            }.onSuccess { result = it }
                .onFailure { CrashLog.error("parts cut", it); note = tr("החיתוך נכשל: {0}", it.message) }
            busy = null
        }
    }

    fun doSplit() {
        busy = tr("מחפש חלקים נפרדים…")
        scope.launch {
            runCatching {
                withContext(Dispatchers.Default) {
                    val t0 = System.nanoTime()
                    val bodies = Parts.components(src)
                    CrashLog.log("Parts split: %d tris -> %d bodies in %.2fs · %s".format(src.triangleCount, bodies.size,
                        (System.nanoTime() - t0) / 1e9, CrashLog.mem()))
                    if (bodies.size <= 1) null
                    else {
                        val list = bodies.mapIndexed { i, m -> Parts.Part(tr("חלק {0}", i + 1), m) }
                        PartsResult(Parts.layout(list), list.map { Parts.KIND_PIECE }, Parts.platePreview(list),
                            listOf(true to tr("נמצאו {0} גופים נפרדים, כל אחד יודפס לבד", bodies.size)))
                    }
                }
            }.onSuccess { r ->
                if (r == null) note = tr("הדגם הוא גוף אחד, אין מה לפצל. אפשר לחתוך אותו במישור.") else result = r
            }.onFailure { CrashLog.error("parts split", it); note = tr("הפיצול נכשל: {0}", it.message) }
            busy = null
        }
    }

    fun share(parts: List<Parts.Part>, fmt: ExportFormat, name: String) {
        busy = tr("מכין קובץ…")
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val dir = File(ctx.cacheDir, "export").apply { mkdirs() }
                    dir.listFiles()?.forEach { it.delete() }
                    val f = File(dir, "${fileName(name)}.${fmt.ext}")
                    f.outputStream().buffered(1 shl 20).use {
                        if (fmt == ExportFormat.STL) Parts.writeStl(parts[0].mesh, it) else Parts.write3mf(parts, it)
                    }
                    CrashLog.log("Parts export ${fmt.name}: ${parts.size} parts, ${f.length() / 1024} KB")
                    FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
                }
            }.onSuccess { Actions.share(ctx, it, fmt) }
                .onFailure { CrashLog.error("parts export", it); note = tr("הייצוא נכשל: {0}", it.message) }
            busy = null
        }
    }

    fun save(r: PartsResult) {
        busy = tr("שומר…")
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { writeSaved(ctx, project, r) } }
                .onSuccess { saved = it; note = tr("נשמרו {0} חלקים בפרויקט. המודל עצמו לא השתנה.", it.size) }
                .onFailure { CrashLog.error("parts save", it); note = tr("השמירה נכשלה: {0}", it.message) }
            busy = null
        }
    }

    Column(Modifier.fillMaxSize()) {
        TopBar(tr("חיתוך לחלקים"), onBack = { if (result != null) result = null else onClose() })
        Box(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 20.dp).glass(RoundedCornerShape(28.dp))) {
            if (androidx.compose.ui.platform.LocalInspectionMode.current) {
                Text(tr("תצוגת החיתוך"), color = C.Sub, modifier = Modifier.align(Alignment.Center))
            } else AndroidView(
                factory = { MeshView(it).also { v -> view = v } },
                modifier = Modifier.fillMaxSize(),
                update = { v -> v.setMesh(preview); v.setOptions(true, false, true, false, false) },
                onRelease = { it.onPause() },
            )
            // Drag along this strip to move the plane (up and down the model's extent).
            if (mode == 0 && result == null) {
                var stripH by remember { mutableFloatStateOf(1f) }
                Box(Modifier.align(Alignment.CenterEnd).padding(8.dp).width(40.dp).fillMaxHeight(0.8f)
                    .clip(RoundedCornerShape(20.dp)).background(Color(0x55000000))
                    .pointerInput(Unit) {
                        stripH = size.height.toFloat()
                        detectVerticalDragGestures { change, dy ->
                            change.consume()
                            frac = (frac - dy / stripH).coerceIn(0.02f, 0.98f)
                        }
                    }, contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.SwapVert, tr("גרור להזזת החיתוך"), tint = Color.White, modifier = Modifier.size(22.dp))
                }
            }
            Box(Modifier.align(Alignment.TopStart).padding(12.dp).size(38.dp).clip(CircleShape).background(Color(0x55000000))
                .pressable { view?.resetView() }, contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.CenterFocusStrong, tr("איפוס"), tint = Color.White, modifier = Modifier.size(20.dp))
            }
            busy?.let { b ->
                Row(Modifier.align(Alignment.BottomCenter).padding(12.dp).clip(RoundedCornerShape(12.dp)).background(C.Card.copy(alpha = 0.9f))
                    .padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), color = C.Violet, strokeWidth = 2.dp)
                    Text("  $b", color = C.Text, fontSize = 13.sp)
                }
            }
        }
        Column(Modifier.weight(1.1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            note?.let { Text(it, color = C.Amber, fontSize = 13.sp, modifier = Modifier.pressable { note = null }) }
            val r = result
            if (r == null) {
                Segmented(listOf(0, 1), mode, { if (it == 0) tr("חיתוך במישור") else tr("פצל לחלקים נפרדים") }, { mode = it; note = null })
                if (mode == 0) PlaneControls(axis, { axis = it }, tilt, { tilt = it }, turn, { turn = it }, frac, { frac = it },
                    range, pins, { pins = it })
                else Text(tr("מודל שבנוי מכמה גופים שלא נוגעים זה בזה (למשל דמות ובסיס נפרד) מתפצל לחלקים, וכל אחד מודפס לבד."),
                    color = C.Sub, fontSize = 13.sp)
                GradientButton(if (mode == 0) tr("חתוך") else tr("פצל"), Modifier.fillMaxWidth(),
                    if (mode == 0) Icons.Rounded.ContentCut else Icons.AutoMirrored.Rounded.CallSplit, enabled = busy == null) {
                    note = null
                    if (mode == 0) doCut() else doSplit()
                }
                if (saved.isNotEmpty()) SavedParts(saved, busy == null,
                    onExport = {
                        busy = tr("טוען…")
                        scope.launch {
                            runCatching { withContext(Dispatchers.IO) { loadSaved(ctx, project, saved) } }
                                .onSuccess { busy = null; share(it, ExportFormat.THREE_MF, project.name + "_parts") }
                                .onFailure { busy = null; CrashLog.error("parts load", it); note = tr("לא הצלחתי לטעון את החלקים: {0}", it.message) }
                        }
                    },
                    onDelete = {
                        File(project.dir(ctx), "parts").deleteRecursively(); saved = emptyList()
                        CrashLog.log("Parts: saved parts deleted from ${project.id}")
                    })
            } else {
                Section(title = tr("{0} חלקים", r.laid.size)) {
                    for ((ok, line) in r.lines) Row(verticalAlignment = Alignment.Top) {
                        Icon(if (ok) Icons.Rounded.CheckCircle else Icons.Rounded.Warning, null, tint = if (ok) C.Green else C.Amber,
                            modifier = Modifier.size(18.dp))
                        Text("  $line", color = C.Text, fontSize = 13.sp)
                    }
                    for ((i, p) in r.laid.withIndex()) {
                        val sz = Parts.size(p.mesh)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val c = Parts.PALETTE[i % Parts.PALETTE.size]
                            Box(Modifier.size(12.dp).clip(CircleShape).background(Color(c[0], c[1], c[2])))
                            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                Text(p.name, color = C.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                Text(tr("{0} × {1} × {2} מ״מ", mm(sz[0]), mm(sz[1]), mm(sz[2])), color = C.Sub, fontSize = 12.sp)
                            }
                            SoftButton("STL", Modifier.width(96.dp), Icons.Rounded.Share, enabled = busy == null) {
                                share(listOf(p), ExportFormat.STL, project.name + "_" + p.name)
                            }
                        }
                    }
                }
                GradientButton(tr("3MF עם כל החלקים"), Modifier.fillMaxWidth(), Icons.Rounded.Share, enabled = busy == null) {
                    share(r.laid, ExportFormat.THREE_MF, project.name + "_parts")
                }
                Text(tr("כל החלקים מסודרים על המגש, משטח החיתוך למטה, במילימטרים. נפתח ב-Bambu Studio, PrusaSlicer ו-Cura."),
                    color = C.Sub, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SoftButton(tr("שמור בפרויקט"), Modifier.weight(1f), Icons.Rounded.Save, enabled = busy == null) { save(r) }
                    SoftButton(tr("חתוך מחדש"), Modifier.weight(1f), Icons.AutoMirrored.Rounded.Undo, enabled = busy == null) { result = null }
                }
            }
        }
    }
}

private fun mm(x: Float) = x.roundToInt().toString()

@Composable
private fun PlaneControls(axis: Int, onAxis: (Int) -> Unit, tilt: Float, onTilt: (Float) -> Unit, turn: Float, onTurn: (Float) -> Unit,
                          frac: Float, onFrac: (Float) -> Unit, range: DoubleArray, pins: Int, onPins: (Int) -> Unit) {
    Section {
        Text(tr("כיוון החיתוך"), color = C.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        ChoiceChips(listOf(2, 0, 1), axis, {
            when (it) { 2 -> tr("אופקי"); 0 -> tr("שמאל-ימין"); else -> tr("קדימה-אחורה") }
        }, onAxis)
        val along = (range[1] - range[0]) * frac
        Text(tr("מיקום: {0} מ״מ מתוך {1}", "%.1f".format(along), mm((range[1] - range[0]).toFloat())), color = C.Sub, fontSize = 13.sp)
        Slider(frac, onFrac, valueRange = 0.02f..0.98f, colors = sliderColors())
        Text(tr("הטיה: {0}°", tilt.roundToInt()), color = C.Sub, fontSize = 13.sp)
        Slider(tilt, { onTilt((it / 5f).roundToInt() * 5f) }, valueRange = -60f..60f, colors = sliderColors())
        if (tilt != 0f) {
            Text(tr("כיוון ההטיה: {0}°", turn.roundToInt()), color = C.Sub, fontSize = 13.sp)
            Slider(turn, { onTurn((it / 15f).roundToInt() * 15f) }, valueRange = 0f..345f, colors = sliderColors())
        }
        Text(tr("אפשר גם לגרור את הפס שליד הדגם כדי להזיז את החיתוך."), color = C.Faint, fontSize = 12.sp)
    }
    Section {
        Text(tr("פינים לחיבור"), color = C.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        ChoiceChips(listOf(-1, 0, 1, 2, 3), pins, {
            when (it) { -1 -> tr("אוטומטי"); 0 -> tr("ללא פינים"); else -> it.toString() }
        }, onPins)
        Text(if (pins == 0) tr("החלקים יודבקו בלי פינים.")
            else tr("בכל חצי נקדח חור, והפין מודפס כחלק נפרד ונכנס לשני החורים. הקוטר נקבע לפי עובי החתך (3–6 מ״מ), עם מרווח של {0} מ״מ.",
                "%.1f".format(Parts.TOLERANCE_MM)), color = C.Sub, fontSize = 12.sp)
    }
}

@Composable
private fun SavedParts(saved: List<Parts.Saved>, enabled: Boolean, onExport: () -> Unit, onDelete: () -> Unit) {
    Section(title = tr("חלקים שמורים בפרויקט")) {
        Text(saved.joinToString(" · ") { it.name }, color = C.Sub, fontSize = 13.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GradientButton(tr("3MF של החלקים"), Modifier.weight(1f), Icons.Rounded.Share, enabled = enabled, onClick = onExport)
            SoftButton(tr("מחק"), Modifier.width(110.dp), Icons.Rounded.Delete, enabled = enabled, onClick = onDelete)
        }
    }
}

private fun fileName(name: String) = name.replace(Regex("[^\\p{L}\\p{N}_-]+"), "_").trim('_').ifEmpty { "parts" }

private fun partsDir(ctx: Context, p: Project) = File(p.dir(ctx), "parts")

/** The parts kept in [p]'s parts/ folder (empty when none). */
private fun readSaved(ctx: Context, p: Project): List<Parts.Saved> = runCatching {
    File(partsDir(ctx, p), "parts.txt").takeIf { it.exists() }?.readText()?.let(Parts::decode) ?: emptyList()
}.getOrDefault(emptyList())

/** Replaces the project's saved parts with [r]'s (laid out as exported). The model's own files are not touched. */
private fun writeSaved(ctx: Context, p: Project, r: PartsResult): List<Parts.Saved> {
    val dir = partsDir(ctx, p)
    dir.deleteRecursively(); dir.mkdirs()
    val list = r.laid.mapIndexed { i, part ->
        val file = "part_${i + 1}.bin"
        MeshTools.save(part.mesh, File(dir, file))
        Parts.Saved(file, r.kinds[i], part.name)
    }
    File(dir, "parts.txt").writeText(Parts.encode(list))
    CrashLog.log("Parts: ${list.size} parts saved in ${p.id}/parts")
    return list
}

private fun loadSaved(ctx: Context, p: Project, saved: List<Parts.Saved>): List<Parts.Part> =
    saved.map { Parts.Part(it.name, MeshTools.load(File(partsDir(ctx, p), it.file))) }
