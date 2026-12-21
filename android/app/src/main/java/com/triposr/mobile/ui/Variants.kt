package com.triposr.mobile.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Casino
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CompareArrows
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.triposr.mobile.AppState
import com.triposr.mobile.Backend
import com.triposr.mobile.Batch
import com.triposr.mobile.Engines
import com.triposr.mobile.Generator
import com.triposr.mobile.Project
import com.triposr.mobile.Quality
import com.triposr.mobile.Variants
import com.triposr.mobile.allVariants
import com.triposr.mobile.tr
import com.triposr.mobile.variantCount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** "How many versions" on the create screen (1, 2 or 4), kept between launches. */
object VariantChoice {
    private var loaded = false
    private val state = mutableIntStateOf(1)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("variants", Context.MODE_PRIVATE)

    fun count(ctx: Context): Int {
        if (!loaded) { state.intValue = prefs(ctx).getInt("count", 1).takeIf { it in Variants.COUNTS } ?: 1; loaded = true }
        return state.intValue
    }

    fun set(ctx: Context, n: Int) {
        state.intValue = n; loaded = true
        prefs(ctx).edit().putInt("count", n).apply()
    }

    /** The versions this create button makes for [g]: the choice, or 1 for a model whose result never changes. */
    fun versions(ctx: Context, g: Generator) = if (Variants.seedable(g)) count(ctx) else 1
}

/** The create button's action: one model, or several versions of it in one project. */
fun startCreate(ctx: Context, g: Generator, backend: Backend?, quality: Quality, removeBg: Boolean, smooth: Boolean): String? {
    val n = VariantChoice.versions(ctx, g)
    return if (n > 1) AppState.startVersions(g, n, backend, quality, removeBg, smooth)
    else AppState.start(backend, quality, removeBg, smooth)
}

/** The create button's words: "צור מודל 3D", or "צור 4 גרסאות · כ-2 דק׳". */
@Composable
fun createLabel(g: Generator): String {
    val ctx = LocalContext.current
    val n = VariantChoice.versions(ctx, g)
    if (n <= 1) return tr("צור מודל 3D")
    val runs = remember { Engines.recentRuns(ctx) }
    return tr("צור {0} גרסאות · {1}", n, Variants.formatEstimate(Variants.estimateSeconds(runs, g) * n))
}

/**
 * Next to the create button: how many versions of the chosen model (each from another seed; hidden for a
 * model that always gives the same result), and "compare all models" with this phone's estimated time.
 */
@Composable
fun VariantOptions(generator: Generator, canStart: Boolean, canCompare: Boolean, onCompare: () -> Unit) {
    val ctx = LocalContext.current
    val models = remember(generator) { AppState.compareModels() }
    val runs = remember { Engines.recentRuns(ctx) }
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (Variants.seedable(generator)) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(tr("כמה גרסאות"), color = C.Sub, fontSize = 13.sp, modifier = Modifier.weight(1f))
            val n = VariantChoice.count(ctx)
            for (c in Variants.COUNTS) {
                val on = n == c
                Text(c.toString(), color = if (on) Color.White else C.Sub, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.width(44.dp).clip(RoundedCornerShape(50)).background(if (on) C.Violet else C.veil(0x14))
                        .pressable(canStart) { VariantChoice.set(ctx, c) }.padding(vertical = 6.dp))
            }
        }
        if (models.size >= 2) {
            val plan = remember(models) { Variants.comparePlan(models, false) }
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).pressable(canCompare) { onCompare() }.padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.CompareArrows, null, tint = if (canCompare) C.Violet else C.Faint, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(tr("השווה את כל המודלים ({0}) · {1}", models.size, Variants.formatEstimate(Variants.estimateSeconds(runs, plan))),
                    color = if (canCompare) C.Violet else C.Faint, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            }
        }
    }
}

/** The processing screen's batch line: "גרסה 2 מתוך 4", and the results already made. */
@Composable
fun BatchLine(batch: Batch) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(top = 6.dp)) {
        Text(batch.line, color = C.Violet, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        if (batch.done.isNotEmpty()) Text(tr("מוכנות: {0}", batch.done.joinToString(" | ")), color = C.Sub, fontSize = 12.sp,
            textAlign = TextAlign.Center)
    }
}

/** "4 גרסאות" on a project card. */
@Composable
fun VariantsBadge(p: Project, modifier: Modifier = Modifier) {
    if (p.variantCount <= 1) return
    Text(tr("{0} גרסאות", p.variantCount), color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
        modifier = modifier.clip(CircleShape).background(if (C.lab) Color(0xCC1E0F06) else Color(0xCC120B2A))
            .border(1.dp, Color(0x33FFFFFF), CircleShape).padding(horizontal = 8.dp, vertical = 3.dp))
}

/** A variant's picture: its model drawn ([MeshRender]), else the photo. Decoded off the main thread. */
@Composable
private fun rememberVariantPicture(p: Project, file: String): Bitmap? {
    val ctx = LocalContext.current
    val tick = AppState.renders
    return produceState<Bitmap?>(null, p.id, file, tick) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                (File(p.dir(ctx), file).takeIf { it.exists() } ?: File(p.dir(ctx), "thumb.png").takeIf { it.exists() })
                    ?.let { BitmapFactory.decodeFile(it.path) }
            }.getOrNull()
        }
    }.value
}

/**
 * The result screen's strip for a project made from one photo several times: a tab per result (same camera
 * angle when switching), a 2x2 grid to pick from, "keep this one" and "another version". Acts on
 * AppState.variantIndex; export, print and edit then act on the result shown.
 */
@Composable
fun VariantBar(project: Project, enabled: Boolean) {
    val ctx = LocalContext.current
    val list = project.allVariants
    val index = AppState.variantIndex.coerceIn(0, list.lastIndex)
    val current = list[index]
    val more = Generator.ofKind(current.kind)?.let { Variants.seedable(it) } == true && project.group != "craft"
    if (list.size <= 1 && !more) return
    var grid by remember { mutableStateOf(false) }
    var keep by remember { mutableStateOf(false) }
    val labels = Variants.labels(list)
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (list.size > 1) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                labels.forEachIndexed { i, label ->
                    val on = i == index
                    Row(Modifier.clip(RoundedCornerShape(50)).background(if (on) C.Violet else C.veil(0x14))
                        .pressable(enabled) { AppState.selectVariant(i) }.padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (i == 0) {
                            Icon(Icons.Rounded.PushPin, tr("ראשית"), tint = if (on) Color.White else C.Sub, modifier = Modifier.size(13.dp))
                            Spacer(Modifier.width(4.dp))
                        }
                        Text(label, color = if (on) Color.White else C.Sub, fontSize = 13.sp,
                            fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1)
                    }
                }
            }
            Box(Modifier.size(34.dp).clip(CircleShape).background(C.veil(0x14)).pressable(enabled) { grid = true },
                contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.GridView, tr("כל הגרסאות"), tint = C.Text, modifier = Modifier.size(18.dp))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (list.size > 1) SoftButton(tr("שמור את זו"), Modifier.weight(1f), Icons.Rounded.CheckCircle, enabled = enabled) { keep = true }
            if (more) SoftButton(tr("עוד גרסה"), Modifier.weight(1f), Icons.Rounded.Casino, enabled = enabled && !AppState.isRunning) {
                AppState.moreVariant { Actions.toast(ctx, it) }
            }
        }
    }
    if (grid) VariantGrid(project, labels, index) { i -> grid = false; if (i != null) AppState.selectVariant(i) }
    if (keep) AlertDialog(
        onDismissRequest = { keep = false }, containerColor = C.CardHigh,
        title = { Text(tr("להשאיר את \"{0}\"?", labels[index].substringBefore(" · ")), color = C.Text) },
        text = {
            Text(if (index == 0) tr("זו כבר הגרסה הראשית של הפרויקט. אפשר למחוק את {0} האחרות.", list.size - 1)
                else tr("היא תהיה הגרסה הראשית: בכרטיס הפרויקט, ובפתיחה שלו. אפשר גם למחוק את {0} האחרות.", list.size - 1),
                color = C.Sub, fontSize = 14.sp)
        },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                TextButton({ keep = false; AppState.keepVariant(index, dropOthers = true) }) { Text(tr("שמור ומחק את האחרות"), color = C.Red) }
                if (index != 0) TextButton({ keep = false; AppState.keepVariant(index, dropOthers = false) }) { Text(tr("שמור והשאר את כולן"), color = C.Violet) }
            }
        },
        dismissButton = { TextButton({ keep = false }) { Text(tr("ביטול"), color = C.Sub) } },
    )
}

/** Every result of the project, two by two, to pick from quickly. [onPick] gets null when closed. */
@Composable
private fun VariantGrid(project: Project, labels: List<String>, selected: Int, onPick: (Int?) -> Unit) {
    val list = project.allVariants
    Dialog(onDismissRequest = { onPick(null) }) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(C.CardHigh).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(tr("בחר גרסה"), color = C.Text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            for (row in list.indices.chunked(2)) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (i in row) {
                    val pic = rememberVariantPicture(project, list[i].renderFile)
                    val on = i == selected
                    Column(Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).background(C.Sink)
                        .border(if (on) 2.dp else 1.dp, if (on) C.Violet else C.Stroke, RoundedCornerShape(16.dp))
                        .pressable { onPick(i) }.padding(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(Modifier.fillMaxWidth().aspectRatio(1f), contentAlignment = Alignment.Center) {
                            if (pic != null) Image(pic.asImageBitmap(), null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                        }
                        Text(labels[i], color = if (on) C.Violet else C.Text, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}
