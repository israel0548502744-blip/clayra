package com.triposr.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.triposr.mobile.Filaments
import com.triposr.mobile.tr

/** What the filament card shows once the colours are reduced: the filaments and their share of the surface. */
class FilamentPick(val count: Int, val palette: FloatArray, val shares: FloatArray)

/**
 * Multi-colour printing (Filaments): how many filaments to reduce the model's colours to. The
 * viewer shows the reduced model at once; the 3MF export then carries one filament per triangle.
 * [chosen] 0 = the model's own colours.
 */
@Composable
fun FilamentCard(chosen: Int, pick: FilamentPick?, working: Boolean, enabled: Boolean, onChoose: (Int) -> Unit) {
    Section(title = tr("הדפסה בכמה צבעים")) {
        Text(tr("מצמצם את צבעי המודל למספר הגלילים שלך. התצוגה מתעדכנת, וה-3MF יוצא עם צבע לכל חלק."),
            color = C.Sub, fontSize = 12.sp)
        Segmented(listOf(0) + Filaments.COUNTS.toList(), chosen,
            { if (it == 0) tr("מקורי") else if (it == 1) tr("צבע אחד") else tr("{0} צבעים", it) },
            { if (enabled && !working) onChoose(it) }, disabled = { !enabled || working })
        if (working) Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(16.dp), color = C.Violet, strokeWidth = 2.dp)
            Spacer(Modifier.width(8.dp))
            Text(tr("מצמצם צבעים…"), color = C.Sub, fontSize = 13.sp)
        }
        if (pick != null && chosen > 0 && !working) {
            // One dot per filament, numbered as the slicer numbers them, with its share of the surface.
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                for (i in 0 until pick.palette.size / 3) Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    val r = pick.palette[i * 3]; val g = pick.palette[i * 3 + 1]; val b = pick.palette[i * 3 + 2]
                    Box(Modifier.size(30.dp).clip(CircleShape).background(Color(r, g, b)).border(1.dp, C.Stroke, CircleShape),
                        contentAlignment = Alignment.Center) {
                        Text("${i + 1}", color = if (0.299f * r + 0.587f * g + 0.114f * b > 0.55f) Color.Black else Color.White,
                            fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    Text("${(pick.shares.getOrElse(i) { 0f } * 100).toInt()}%", color = C.Faint, fontSize = 10.sp)
                }
            }
            if (pick.count < chosen) Text(tr("למודל יש רק {0} צבעים שונים.", pick.count), color = C.Faint, fontSize = 11.sp)
            Text(tr("פילמנט 1 הוא הצבע הנפוץ. ב-Bambu Studio, OrcaSlicer ו-PrusaSlicer הצבעים נטענים כצביעה; התאם את פילמנטים 1–{0} לגלילים שלך.",
                pick.count), color = C.Sub, fontSize = 12.sp)
        }
    }
}
