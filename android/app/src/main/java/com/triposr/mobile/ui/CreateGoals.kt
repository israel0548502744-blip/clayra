package com.triposr.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Print
import androidx.compose.material.icons.rounded.Thermostat
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.ZoomIn
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.triposr.mobile.AppState
import com.triposr.mobile.CrashLog
import com.triposr.mobile.Engines
import com.triposr.mobile.Generator
import com.triposr.mobile.Goal
import com.triposr.mobile.GoalPlan
import com.triposr.mobile.Goals
import com.triposr.mobile.JobState
import com.triposr.mobile.RunTimes
import com.triposr.mobile.Screen
import com.triposr.mobile.tr
import kotlinx.coroutines.delay

/** How a goal card stands on this phone: ready to run, its model still to download, or not offered at all. */
enum class GoalState { READY, DOWNLOAD, HIDDEN }

/** One goal as the create screen shows it. */
class GoalOption(val plan: GoalPlan, val state: GoalState, val seconds: Double)

/** The three goals for this phone: each one's model, state and this phone's time for it. */
fun goalOptions(ctx: android.content.Context): List<GoalOption> {
    val runs = RunTimes.parseAll(Engines.recentRuns(ctx))
    return Goal.entries.map { goal ->
        val plan = Goals.plan(goal) { Goals.usable(ctx, it) }
        val g = plan.model
        val state = when {
            Goals.usable(ctx, g) -> GoalState.READY
            // Not downloaded but this phone could run it: offered for download.
            !g.ready(ctx) && g.offered(ctx) -> GoalState.DOWNLOAD
            else -> GoalState.HIDDEN
        }
        GoalOption(plan, state, RunTimes.estimate(runs, g, plan.steps))
    }
}

private fun goalTitle(g: Goal) = when (g) { Goal.FAST -> tr("מהיר"); Goal.PRINT -> tr("להדפסה"); Goal.ACCURATE -> tr("הכי מדויק") }
private fun goalWhat(g: Goal) = when (g) { Goal.FAST -> tr("צורה עם צבעים"); Goal.PRINT -> tr("גוף סגור וחלק"); Goal.ACCURATE -> tr("פרטים חדים") }
private fun goalIcon(g: Goal): ImageVector = when (g) { Goal.FAST -> Icons.Rounded.Bolt; Goal.PRINT -> Icons.Rounded.Print; Goal.ACCURATE -> Icons.Rounded.ZoomIn }

/**
 * The create screen's first choice: three big cards by what the model is for ("מהיר", "להדפסה", "הכי מדויק"),
 * each with this phone's own time. A goal whose model isn't downloaded says "להורדה" and opens the models screen;
 * one this phone can't run isn't shown. [selected] null = the user's own settings (under "advanced").
 */
@Composable
fun GoalCards(options: List<GoalOption>, selected: Goal?, enabled: Boolean, onSelect: (GoalOption) -> Unit) {
    val shown = options.filter { it.state != GoalState.HIDDEN }
    if (shown.isEmpty()) return
    Section(title = tr("מה המטרה?")) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (o in shown) {
                val g = o.plan.goal
                val on = g == selected && o.state == GoalState.READY
                val ready = o.state == GoalState.READY
                Column(Modifier.weight(1f).clip(RoundedCornerShape(18.dp))
                    .background(if (on) C.Violet.copy(alpha = 0.22f) else C.veil(0x0F))
                    .border(if (on) 2.dp else 1.dp, if (on) C.Violet else C.veil(0x1F), RoundedCornerShape(18.dp))
                    .pressable(enabled || !ready) {
                        if (ready) onSelect(o) else { CrashLog.log("Create goal ${g.name}: model to download"); AppState.navigate(Screen.Models) }
                    }
                    .padding(horizontal = 8.dp, vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(if (on) Icons.Rounded.CheckCircle else goalIcon(g), null, tint = if (ready) C.Violet else C.Faint, modifier = Modifier.size(22.dp))
                    Text(goalTitle(g), color = if (ready) C.Text else C.Sub, fontWeight = FontWeight.Bold, fontSize = 15.sp, textAlign = TextAlign.Center)
                    Text(goalWhat(g), color = C.Sub, fontSize = 11.sp, textAlign = TextAlign.Center, lineHeight = 14.sp)
                    if (ready) Text(RunTimes.formatAbout(o.seconds), color = C.Violet, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
                    else Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Download, null, tint = C.Amber, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(3.dp))
                        Text(tr("להורדה"), color = C.Amber, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

/** The small line under the goals: which model runs, and where. */
@Composable
fun RunsOnLine(model: Generator, steps: Int?) {
    Text(tr("רץ על: {0}", model.label) + (steps?.let { tr(" · {0} צעדים", it) } ?: "") + " · ${Engines.backendOf(model).short}",
        color = C.Faint, fontSize = 12.sp, modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp))
}

/** Next to the create button: what no cloud app can say. */
@Composable
fun PrivacyBadge(modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center) {
        Icon(Icons.Rounded.Lock, null, tint = C.Sub, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(6.dp))
        Text(tr("בלי אינטרנט · בלי קרדיטים · התמונה נשארת בטלפון"), color = C.Sub, fontSize = 12.sp, textAlign = TextAlign.Center)
    }
}

/**
 * The progress screen's time left, from this phone's own past runs of the model (per stage), and where it runs.
 * A warm phone stretches the estimate and says so.
 */
@Composable
fun ProcessingEta(job: JobState) {
    val ctx = LocalContext.current
    val model = remember(job.model) { Generator.entries.firstOrNull { it.label == job.model } }
    val perStage = remember(model, job.plan) {
        model?.let { RunTimes.stageSeconds(RunTimes.parseAll(Engines.recentRuns(ctx)), it, Goals.stepsFor(ctx, it), job.plan,
            fastPoints = if (it == Generator.SPAR3D) com.triposr.mobile.PointSampler.fast(ctx) else null) }
    }
    var warm by remember { mutableStateOf(false) }
    // Re-read the heat every few seconds; the estimate follows the progress on its own. Screenshot tests
    // (no animations) read it once, so the frame settles.
    val live = LocalAnimations.current
    LaunchedEffect(Unit) {
        var was = false
        while (true) {
            warm = RunTimes.warm(ctx)
            if (warm && !was) CrashLog.log("Phone is warm: time estimate stretched x${RunTimes.WARM_FACTOR}")
            was = warm
            if (!live) break
            delay(5000)
        }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.padding(top = 6.dp)) {
        if (perStage != null && !job.done) {
            val left = RunTimes.remaining(perStage, job.plan, job.stage, job.stageProgress, if (warm) RunTimes.WARM_FACTOR else 1.0) +
                (job.batch?.let { b -> (b.total - b.index - 1).coerceAtLeast(0) * perStage.values.sum() } ?: 0.0)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Timer, null, tint = C.Violet, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(5.dp))
                Text(RunTimes.formatRemaining(left), color = C.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        Text(tr("רץ על המאיץ העצבי · בלי אינטרנט"), color = C.Sub, fontSize = 12.sp, textAlign = TextAlign.Center)
        if (warm) Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Thermostat, null, tint = C.Amber, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(4.dp))
            Text(tr("הטלפון חם, הפעם ייקח קצת יותר"), color = C.Amber, fontSize = 12.sp, textAlign = TextAlign.Center)
        }
    }
}

/** The result viewer's look: the model's colors, plain clay (how it prints), or its triangles. */
enum class ViewMode {
    COLOR, CLAY, WIRE;

    /** (colors, wireframe) for MeshView.setOptions. */
    val colors get() = this == COLOR
    val wire get() = this == WIRE

    companion object {
        fun of(colors: Boolean, wire: Boolean) = when { wire -> WIRE; colors -> COLOR; else -> CLAY }
    }
}

/** A small צבע / חימר / רשת switch over the result viewer. */
@Composable
fun ViewModeBar(colors: Boolean, wire: Boolean, modifier: Modifier = Modifier, onChange: (colors: Boolean, wire: Boolean) -> Unit) {
    val now = ViewMode.of(colors, wire)
    Row(modifier.clip(CircleShape).background(if (C.lab) Color(0xAA1E0F06) else Color(0xAA120B2A))
        .border(1.dp, Color(0x33FFFFFF), CircleShape).padding(3.dp)) {
        for ((mode, label) in listOf(ViewMode.COLOR to tr("צבע"), ViewMode.CLAY to tr("חימר"), ViewMode.WIRE to tr("רשת"))) {
            val on = mode == now
            Text(label, color = if (on) Color.White else Color(0xCCFFFFFF), fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(CircleShape).then(if (on) Modifier.background(C.Primary) else Modifier)
                    .clickable { if (!on) { CrashLog.log("Viewer mode: ${mode.name.lowercase()}"); onChange(mode.colors, mode.wire) } }
                    .padding(horizontal = 11.dp, vertical = 5.dp))
        }
    }
}
