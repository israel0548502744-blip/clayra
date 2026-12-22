package com.triposr.mobile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Email
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Warning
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.triposr.mobile.AppState
import com.triposr.mobile.CrashLog
import com.triposr.mobile.Failures
import com.triposr.mobile.Family
import com.triposr.mobile.Generator
import com.triposr.mobile.JobState
import com.triposr.mobile.MeshView
import com.triposr.mobile.Project
import com.triposr.mobile.ResultHints
import com.triposr.mobile.Screen
import com.triposr.mobile.tr

/**
 * A failed generation, in plain words (Failures), with one button that does what the words say,
 * "send a report" where it helps, and the technical text hidden under "details".
 */
@Composable
fun FailurePanel(job: JobState) {
    val ctx = LocalContext.current
    val why = remember(job.error, job.errorTech) { Failures.explain(job.error, job.errorTech) }
    LaunchedEffect(why.kind) { CrashLog.log("Failure shown as ${why.kind} (button: ${why.action})") }
    var details by remember { mutableStateOf(false) }
    Section {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Warning, null, tint = C.Red)
            Spacer(Modifier.width(8.dp))
            Text(tr("היצירה נכשלה"), color = C.Text, fontWeight = FontWeight.Bold)
        }
        Text(why.message, color = C.Text, fontSize = 15.sp, lineHeight = 21.sp)
        GradientButton(why.actionLabel, Modifier.fillMaxWidth(), icon = Icons.Rounded.Refresh) {
            when (why.action) {
                Failures.Action.RETRY_FREED -> AppState.retry(freeFirst = true)
                Failures.Action.RETRY -> AppState.retry(freeFirst = false)
                Failures.Action.OPEN_MODELS -> { AppState.job = null; AppState.navigateRoot(Screen.More); AppState.navigate(Screen.Models) }
                Failures.Action.NEW_PHOTO -> AppState.leaveFailed()
            }
        }
        if (why.report) SoftButton(tr("שלח דוח"), Modifier.fillMaxWidth(), Icons.Rounded.Email) {
            Actions.email(ctx, tr("היצירה נכשלה"), why.message, report = CrashLog.lastError ?: CrashLog.diagnostics())
        }
        if (why.details.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().pressable { details = !details }.padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(tr("פרטים"), color = C.Sub, fontSize = 13.sp, modifier = Modifier.weight(1f))
                Icon(if (details) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, tint = C.Sub, modifier = Modifier.size(20.dp))
            }
            if (details) {
                SelectionContainer {
                    Text(why.details, color = C.Faint, fontSize = 12.sp, fontFamily = FontFamily.Monospace, lineHeight = 16.sp)
                }
                SoftButton(tr("העתק פרטי שגיאה"), Modifier.fillMaxWidth(), Icons.Rounded.ContentCopy) {
                    Actions.copy(ctx, CrashLog.lastError ?: CrashLog.diagnostics(), tr("פרטי השגיאה"))
                }
            }
        }
    }
}

/** A freshly made model turns around once as its result opens; a touch stops it (MeshView.spinOnce). */
@Composable
fun FreshResultTurn(view: MeshView?, project: Project) {
    LaunchedEffect(view, project.id) {
        val v = view ?: return@LaunchedEffect
        if (AppState.editOnOpen || v.editor != null || !AppState.takeSpin(project.id)) return@LaunchedEffect
        CrashLog.log("Welcome turn for ${project.id}")
        v.spinOnce()
    }
}

/**
 * Under a fresh diffusion model with few triangles (a thin, half-made surface): offers to make it
 * again with another seed, for that one run.
 */
@Composable
fun WeakResultCard(project: Project) {
    val ctx = LocalContext.current
    if (AppState.freshId != project.id) return
    val g = Generator.ofKind(project.kind) ?: return
    if (g.family != Family.DIFFUSION) return
    val cap = remember(g) { runCatching { g.plan(ctx)?.maxTriangles }.getOrNull() ?: com.triposr.mobile.Limits.REF_MAX_TRIANGLES }
    if (!ResultHints.weak(true, project.triangles, cap)) return
    var hidden by remember(project.id) { mutableStateOf(false) }
    if (hidden) return
    LaunchedEffect(project.id) { CrashLog.log("Thin result card: ${project.triangles} triangles (cap ${cap})") }
    Column(Modifier.fillMaxWidth().glass(RoundedCornerShape(22.dp)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Warning, null, tint = C.Amber, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(tr("התוצאה יצאה דלה. לנסות עם זרע אחר?"), color = C.Text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
                modifier = Modifier.weight(1f))
            Icon(Icons.Rounded.Close, tr("סגור"), tint = C.Sub, modifier = Modifier.size(22.dp).pressable { hidden = true })
        }
        Text(tr("{0} משולשים בלבד. זרע אחר נותן צורה אחרת מאותה תמונה, רק בריצה הזאת.", "%,d".format(project.triangles)),
            color = C.Sub, fontSize = 12.sp)
        SoftButton(tr("נסה עם זרע אחר"), Modifier.fillMaxWidth(), Icons.Rounded.Refresh) {
            AppState.rerunWithNewSeed(project) { Actions.toast(ctx, it) }
        }
    }
}
