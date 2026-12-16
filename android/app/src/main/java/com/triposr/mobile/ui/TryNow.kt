package com.triposr.mobile.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.triposr.mobile.ModelStore
import com.triposr.mobile.Templates
import com.triposr.mobile.tr
import kotlin.math.hypot
import kotlin.math.min

/**
 * The tour's "try it now" stop, on the whole screen: a key ring with the user's name, made in
 * seconds while the model downloads. The picture follows the name and the shape as they change.
 */
@Composable
fun TryNowPanel(onSkip: () -> Unit, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var name by remember { mutableStateOf("") }
    var style by remember { mutableStateOf(Templates.TagStyle.OUTLINE) }
    val sg = rememberModelStatus(ModelStore.TRIPOSG)
    val sr = rememberModelStatus(ModelStore.MAIN)
    val (packName, loading) = when {
        sg is ModelStore.Status.Downloading -> "TripoSG" to sg
        sr is ModelStore.Status.Downloading -> "TripoSR" to sr
        else -> null to null
    }
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(C.SheetTop, C.Bg)))) {
        Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(if (loading != null) tr("המודל יורד ברקע, בינתיים…") else tr("משהו מהיר לפני שמתחילים"),
                color = C.Violet, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(tr("מחזיק מפתחות עם השם שלך, תוך שניות"), color = C.Text, fontSize = 26.sp,
                fontWeight = FontWeight.Bold, lineHeight = 32.sp)
            Box(Modifier.fillMaxWidth().height(200.dp).clip(RoundedCornerShape(24.dp)).background(C.Card)
                .border(1.dp, C.Stroke, RoundedCornerShape(24.dp)), contentAlignment = Alignment.Center) {
                KeyringPicture(name.ifBlank { tr("השם שלך") }, style, Modifier.fillMaxSize().padding(22.dp))
            }
            OutlinedTextField(name, { name = it.take(16) }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text(tr("השם")) }, shape = RoundedCornerShape(16.dp), colors = fieldColors())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (s in listOf(Templates.TagStyle.OUTLINE, Templates.TagStyle.PLATE, Templates.TagStyle.ROUND)) {
                    val on = s == style
                    Text(when (s) { Templates.TagStyle.OUTLINE -> tr("לפי האותיות"); Templates.TagStyle.PLATE -> tr("מלבן"); Templates.TagStyle.ROUND -> tr("עגול") },
                        color = if (on) Color.White else C.Sub, fontSize = 14.sp,
                        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier.weight(1f).clip(RoundedCornerShape(50))
                            .background(if (on) C.Violet else C.veil(0x10)).border(1.dp, if (on) C.Violet else C.Stroke, RoundedCornerShape(50))
                            .pressable { style = s }.padding(vertical = 11.dp),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                }
            }
            Spacer(Modifier.height(4.dp))
            if (loading is ModelStore.Status.Downloading && loading.total > 0) {
                val f = (loading.done.toFloat() / loading.total).coerceIn(0f, 1f)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.weight(1f).height(6.dp).clip(RoundedCornerShape(50)).background(C.veil(0x18))) {
                        Box(Modifier.fillMaxWidth(f).height(6.dp).clip(RoundedCornerShape(50)).background(C.Violet))
                    }
                    Text(if (loading.waitingForWifi) "$packName · " + tr("מחכה לוויי־פיי") else "$packName · ${(f * 100).toInt()}%",
                        color = C.Sub, fontSize = 12.sp)
                }
            }
            GradientButton(tr("צור את המחזיק"), Modifier.fillMaxWidth(), Icons.Rounded.Key, enabled = name.isNotBlank()) {
                Tour.tryNow(ctx, name, style)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(tr("הקודם"), color = C.Sub, fontSize = 14.sp,
                    modifier = Modifier.clip(RoundedCornerShape(50)).pressable(onClick = onBack).padding(horizontal = 12.dp, vertical = 10.dp))
                Text(tr("דלג"), color = C.Sub, fontSize = 14.sp,
                    modifier = Modifier.clip(RoundedCornerShape(50)).pressable(onClick = onSkip).padding(horizontal = 12.dp, vertical = 10.dp))
            }
        }
    }
}

/** A flat drawing of the key ring as it will print: the base, the raised letters and the ring on the left. */
@Composable
fun KeyringPicture(name: String, style: Templates.TagStyle, modifier: Modifier = Modifier) {
    val measurer = rememberTextMeasurer()
    val letters = Color(0xFF2A2D3D)
    Canvas(modifier) {
        val text = measurer.measure(name, TextStyle(fontSize = 44.sp, fontWeight = FontWeight.ExtraBold))
        val tw = text.size.width.toFloat(); val th = text.size.height.toFloat()
        val pad = th * 0.22f
        val ringR = th * 0.32f; val holeR = ringR * 0.5f
        // The base around the letters, in the picture's own units (letters at the origin).
        val baseW: Float; val baseH: Float
        when (style) {
            Templates.TagStyle.ROUND -> { val d = hypot(tw, th) + pad; baseW = d; baseH = d }
            else -> { baseW = tw + 2 * pad; baseH = th + 2 * pad }
        }
        val totalW = baseW + ringR * 1.6f
        val k = min(1f, min(size.width / totalW, size.height / (baseH + 10f)))
        val left = (size.width - totalW * k) / 2; val top = (size.height - baseH * k) / 2
        translate(left, top) {
            scale(k, k, pivot = Offset.Zero) {
                val baseLeft = ringR * 1.6f
                val cy = baseH / 2
                val textAt = Offset(baseLeft + (baseW - tw) / 2, (baseH - th) / 2)
                fun DrawScope.shape(color: Brush, dx: Float, dy: Float) {
                    val ringCenter = Offset(ringR + dx, cy + dy)
                    drawCircle(color, ringR, ringCenter)
                    drawRect(color, Offset(ringR + dx, cy - ringR * 0.7f + dy), Size(baseLeft - ringR + pad * 1.2f, ringR * 1.4f))
                    when (style) {
                        Templates.TagStyle.PLATE -> drawRoundRect(color, Offset(baseLeft + dx, dy), Size(baseW, baseH), CornerRadius(pad * 1.4f))
                        Templates.TagStyle.ROUND -> drawCircle(color, baseW / 2, Offset(baseLeft + baseW / 2 + dx, cy + dy))
                        Templates.TagStyle.OUTLINE -> drawText(text, brush = color, topLeft = textAt + Offset(dx, dy),
                            drawStyle = Stroke(pad * 2.2f, join = StrokeJoin.Round))
                    }
                    if (style == Templates.TagStyle.OUTLINE) drawText(text, brush = color, topLeft = textAt + Offset(dx, dy), drawStyle = Fill)
                }
                // A darker copy under it for depth, then the light top.
                shape(Brush.linearGradient(listOf(Color(0xFF6B6F88), Color(0xFF4A4E64))), pad * 0.25f, pad * 0.45f)
                shape(Brush.verticalGradient(listOf(Color(0xFFD7DAEA), Color(0xFF9CA1BC)), 0f, baseH), 0f, 0f)
                drawCircle(Color(0xFF0B0820), holeR, Offset(ringR, cy))
                drawText(text, color = letters, topLeft = textAt, drawStyle = Fill)
            }
        }
    }
}
