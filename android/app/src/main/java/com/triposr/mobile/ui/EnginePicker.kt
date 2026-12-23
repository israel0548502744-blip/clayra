package com.triposr.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.triposr.mobile.AppState
import com.triposr.mobile.Backend
import com.triposr.mobile.TurboProcessor
import com.triposr.mobile.CrashLog
import com.triposr.mobile.Family
import com.triposr.mobile.Generator
import com.triposr.mobile.ModelStore
import com.triposr.mobile.Settings
import com.triposr.mobile.BuildConfig
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.rounded.Info
import com.triposr.mobile.tr
import kotlinx.coroutines.launch

/** Megabytes or gigabytes, for pack sizes. */
private fun sizeText(bytes: Long): String =
    if (bytes >= (1L shl 30)) "%.1f GB".format(bytes / (1024.0 * 1024.0 * 1024.0)) else "${maxOf(1L, bytes shr 20)} MB"

/**
 * Settings > models: every image-to-3D model this phone can run, whether its pack is installed
 * and how big it is, and which one "create" uses. The experimental ones are downloaded from here;
 * TripoSR's and TripoSG's downloads stay in their own sections below.
 */
@Composable
fun EnginePickerSection(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    // The lab app shows a tile for each of its models, also one this phone can't run or whose
    // weights we don't have yet, with the reason on it.
    val models = remember { Generator.entries.filter { if (BuildConfig.LAB) it.inThisApp else it.offered(ctx) } }
    var selected by remember { mutableStateOf(Settings.generator(ctx)) }
    Section(modifier, title = tr("מודל ליצירה")) {
        Text(tr("איזה מודל בונה את התלת־ממד מהתמונה. אפשר להחליף בכל רגע, והפרויקטים שכבר נוצרו נשארים."),
            color = C.Sub, fontSize = 12.sp)
        for (g in models) EngineRow(g, g == selected) {
            Settings.setGenerator(ctx, g)
            selected = Settings.generator(ctx)
        }
    }
}

@Composable
private fun EngineRow(g: Generator, selected: Boolean, onSelect: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val status = rememberModelStatus(g.pack)
    var size by remember { mutableStateOf<Long?>(null) }
    var looked by remember { mutableStateOf(false) }
    // The release list couldn't be read (no internet): that says nothing about the weights.
    var lookFailed by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf<String?>(null) }
    val blocked = remember { if (BuildConfig.LAB) g.unavailableReason(ctx) else null }
    LaunchedEffect(g.pack) {
        size = null; looked = false; lookFailed = false; err = null
        runCatching { ModelStore.availableSize(g.pack) }
            // No release at all (404) means nothing is published yet, not a connection problem.
            .onSuccess { size = it }.onFailure { lookFailed = "GitHub API 404" !in (it.message ?: "") }
        looked = true
    }
    val ready = status is ModelStore.Status.Ready
    // Published nowhere yet: no release of this model's pack was found.
    val noWeights = blocked == null && !ready && status !is ModelStore.Status.Downloading && looked && !lookFailed && size == null
    val shape = RoundedCornerShape(18.dp)
    Column(Modifier.fillMaxWidth().clip(shape).background(C.veil(0x14))
        .then(if (selected) Modifier.border(1.6.dp, C.Violet, shape) else Modifier).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconTile(if (g.family == Family.TRIPLANE) Icons.Rounded.Bolt else Icons.Rounded.ViewInAr, 36.dp, C.Accent)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(g.displayName, color = C.Text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Text(g.hint, color = C.Sub, fontSize = 12.sp)
            }
            // In the lab app "create" may point at a model not downloaded yet: marked only once it can run.
            if (selected && (ready || !BuildConfig.LAB)) Chip(tr("בשימוש"), C.Green)
        }
        val state = when (status) {
            ModelStore.Status.Ready -> tr("מותקן · {0}", sizeText(ModelStore.fullSize(ctx, g.pack)))
            is ModelStore.Status.Downloading -> tr("מוריד… {0}%", (status.done * 100 / status.total.coerceAtLeast(1)).toInt())
            is ModelStore.Status.Failed -> status.message
            ModelStore.Status.Missing -> size?.let { tr("לא מותקן · {0}", sizeText(it)) }
                ?: if (lookFailed) tr("לא מותקן · אין חיבור לבדוק את הגודל") else tr("לא מותקן")
        }
        if (g == Generator.HUNYUAN_TURBO && blocked == null) TurboProcessorPicker()
        if (!noWeights) Text(state, color = if (status is ModelStore.Status.Failed) C.Red else C.Faint, fontSize = 12.sp)
        if (noWeights) Notice(tr("עוד לא השגנו את המשקלים של המודל הזה לטלפון הזה."))
        else if (blocked != null && !ready) Notice(blocked)
        when {
            noWeights || (blocked != null && !ready) -> {}
            ready && !selected -> SoftButton(tr("השתמש במודל הזה"), Modifier.fillMaxWidth(), Icons.Rounded.CheckCircle) { onSelect() }
            status is ModelStore.Status.Downloading -> {
                GlowBar(status.done.toFloat() / status.total, Modifier.fillMaxWidth(), C.Primary)
                WifiWait(status, g.pack)
                if (g.experimental) SoftButton(tr("בטל"), Modifier.fillMaxWidth()) { ModelStore.cancel(ctx, g.pack) }
            }
            !ready && g.experimental -> SoftButton(tr("הורד") + (size?.let { " · ${sizeText(it)}" } ?: ""), Modifier.fillMaxWidth(),
                Icons.Rounded.CloudDownload, enabled = size != null) {
                err = null
                scope.launch {
                    runCatching { ModelStore.startDownload(ctx, g.pack) }
                        .onFailure { CrashLog.error("model download ${g.id}", it); err = it.message }
                }
            }
            !ready -> Text(tr("ההורדה בהמשך המסך"), color = C.Faint, fontSize = 12.sp)
        }
        // Hunyuan and its Turbo share the image part: deleting one keeps it while the other is installed.
        val keptBy = if (ready) ModelStore.keptBy(ctx, g.pack) else emptyList()
        if (ready && keptBy.isNotEmpty()) Text(tr("חלק מהקבצים משותפים עם {0} ונשארים במחיקה, כדי שהוא ימשיך לעבוד.",
            keptBy.joinToString { p -> Generator.entries.firstOrNull { it.pack === p }?.label ?: p.title }), color = C.Faint, fontSize = 12.sp)
        if (ready && g.experimental && !AppState.isRunning) SoftButton(tr("מחק · {0}", sizeText(ModelStore.freedByDelete(ctx, g.pack))),
            Modifier.fillMaxWidth(), Icons.Rounded.Delete, color = C.Red) {
            // The lab app has no TripoSR: Settings.generator falls back to another installed model by itself.
            if (!BuildConfig.LAB && Settings.generator(ctx) == g) Settings.setGenerator(ctx, Generator.TRIPOSR)
            AppState.resetEngine()
            ModelStore.delete(ctx, g.pack)
        }
        err?.let { Text(it, color = C.Red, fontSize = 12.sp) }
        Text(tr("רישיון: {0}", g.license), color = C.Faint, fontSize = 11.sp)
    }
}

/**
 * Where Turbo runs: automatic, or one processor by name, so the same picture can be tried on each. The NPU
 * and the GPU + CPU have separate packs; the tile around it shows the state of the chosen one's.
 */
@Composable
fun TurboProcessorPicker() {
    val ctx = LocalContext.current
    val running = AppState.isRunning
    val choice = TurboProcessor.choice
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("על איזה מעבד לרוץ"), color = C.Text, fontSize = 14.sp)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (b in listOf(null, Backend.NPU, Backend.GPU, Backend.CPU)) {
                val can = when (b) { Backend.NPU -> TurboProcessor.hasNpu; Backend.GPU -> TurboProcessor.hasGpu; else -> true }
                val on = choice == b
                Text(b?.short ?: tr("אוטומטי"), color = if (on) Color.White else if (can) C.Sub else C.Faint.copy(alpha = 0.5f), fontSize = 13.sp,
                    maxLines = 1, textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f).clip(RoundedCornerShape(50)).background(if (on) C.Violet else C.veil(0x14))
                        .testTag("turbo_on_${b?.short ?: "AUTO"}")
                        .pressable(can && !running) { TurboProcessor.choose(ctx, b) }
                        .padding(horizontal = 6.dp, vertical = 9.dp))
            }
        }
        val now = TurboProcessor.current
        Text(when {
            choice == null -> tr("אוטומטי בחר בטלפון הזה: {0}.", now.short)
            now == Backend.NPU -> tr("ה-NPU משתמש בקבצים שנבנו במיוחד למעבד של הטלפון הזה.")
            now == Backend.GPU -> tr("ה-GPU מתאים לרוב הטלפונים החדשים.")
            else -> tr("ה-CPU רץ בכל טלפון.")
        } + (if (!TurboProcessor.hasNpu) " " + tr("למעבד של הטלפון הזה אין גרסת NPU.") else "") +
            (if (now != Backend.NPU) " " + tr("GPU ו-CPU משתמשים באותה חבילה להורדה.") else ""),
            color = C.Sub, fontSize = 12.sp)
    }
}

/** A note on a model's tile that says why it can't be downloaded or used yet. */
@Composable
private fun Notice(text: String) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(C.Amber.copy(alpha = 0.14f))
        .border(1.dp, C.Amber.copy(alpha = 0.5f), RoundedCornerShape(12.dp)).padding(10.dp), verticalAlignment = Alignment.Top) {
        Icon(Icons.Rounded.Info, null, tint = C.Amber, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(text, color = C.Amber, fontSize = 13.sp, lineHeight = 18.sp)
    }
}
