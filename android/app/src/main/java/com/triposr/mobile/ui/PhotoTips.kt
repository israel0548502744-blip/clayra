package com.triposr.mobile.ui

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.triposr.mobile.tr

/**
 * Four tips before the first photo: the camera angle and the picture decide how good the model
 * and its colors come out (measured: a level or slightly-above photo colors far better). Shown
 * once on the photo-to-3D screen, and again from its "tips" link.
 */
object PhotoTips {
    var show by mutableStateOf(false)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Opens the tips the first time the photo screen is used. */
    fun showOnce(ctx: Context) { if (!prefs(ctx).getBoolean("photo_tips_seen", false) && Tour.step < 0) show = true }

    fun close(ctx: Context) {
        show = false
        prefs(ctx).edit().putBoolean("photo_tips_seen", true).apply()
    }
}

@Composable
fun PhotoTipsOverlay() {
    if (!PhotoTips.show) return
    val ctx = LocalContext.current
    BackHandler { PhotoTips.close(ctx) }
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(C.SheetTop, C.Bg))).pointerInput(Unit) { detectTapGestures { } }) {
        Column(Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(tr("לפני הצילום הראשון"), color = C.Violet, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(tr("4 טיפים לדגם מושלם"), color = C.Text, fontSize = 28.sp, fontWeight = FontWeight.Bold)
            Text(tr("ככה הטלפון רואה את החפץ הכי טוב, והדגם יוצא חד ובצבעים הנכונים."), color = C.Sub, fontSize = 15.sp, lineHeight = 21.sp)
            Spacer(Modifier.height(4.dp))
            Tip(Icons.Rounded.ViewInAr, C.Accent, tr("חפץ אחד במרכז"), tr("שימלא את רוב התמונה, בלי שום דבר שמסתיר אותו"))
            Tip(Icons.Rounded.Image, C.Primary, tr("רקע פשוט"), tr("קיר או שולחן חלק. את הרקע האפליקציה מורידה לבד"))
            Tip(Icons.Rounded.Lightbulb, C.Accent, tr("הרבה אור"), tr("ליד חלון ביום. בלי צללים חזקים ובלי פלאש"))
            Tip(Icons.Rounded.PhoneAndroid, C.Primary, tr("ישר או קצת מלמעלה"), tr("מגובה החפץ או מעט מעליו, לא מלמטה"))
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(C.Violet.copy(alpha = 0.14f)).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Rounded.Info, null, tint = C.Violet, modifier = Modifier.size(20.dp))
                Text(tr("אם התמונה כהה או מטושטשת, נגיד לך מיד, לפני שמתחילים."), color = C.Text, fontSize = 13.sp, modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.height(8.dp))
            GradientButton(tr("הבנתי, בוא נצלם"), Modifier.fillMaxWidth()) { PhotoTips.close(ctx) }
        }
    }
}

@Composable
private fun Tip(icon: ImageVector, brush: Brush, title: String, text: String) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(C.Card).border(1.dp, C.Stroke, RoundedCornerShape(20.dp)).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconTile(icon, 46.dp, brush)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = C.Text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Text(text, color = C.Sub, fontSize = 13.sp)
        }
    }
}
