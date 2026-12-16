package com.triposr.mobile.ui

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.imePadding
import androidx.compose.material.icons.rounded.Key
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.remember
import com.triposr.mobile.DeviceTier
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import com.triposr.mobile.AppState
import com.triposr.mobile.Screen
import com.triposr.mobile.tr
import com.triposr.mobile.APP_NAME

/** The first-run walk through the app: a card that moves between the areas and says what each one is for. */
object Tour {
    /** The stop being shown; -1 when the tour is off. */
    var step by mutableIntStateOf(-1)

    /**
     * [target]: the part of the screen to light up (see [tourTarget]); null = nothing in particular.
     * [icon]: the picture at the top of the card.
     */
    class Stop(val screen: Screen, val target: String?, val icon: ImageVector, val title: String, val text: String,
               val tryNow: Boolean = false)

    /** Where each markable part is on screen right now. */
    val bounds = mutableStateMapOf<String, Rect>()

    /** The last stop's words: what to download on this phone (see [DeviceTier]). */
    private fun modelsText(ctx: Context): String {
        if (com.triposr.mobile.BuildConfig.LAB) return tr("כאן יש משבצת לכל מודל. בוחרים מודל ולוחצים \"הורד\", וזה ממשיך לבד ברקע.")
        val a = DeviceTier.advice(ctx)
        return when {
            a.tier == DeviceTier.Tier.STRONG -> tr("הטלפון שלך חזק, אז מומלץ המודל המדויק TripoSG. בכרטיס המואר לוחצים \"הורד\", וזה ממשיך לבד ברקע.")
            a.tier == DeviceTier.Tier.MEDIUM && a.sgPossible -> tr("שני המודלים יעבדו אצלך: TripoSG מדויק יותר, TripoSR מהיר יותר. בחר בכרטיס המואר ולחץ \"הורד\".")
            else -> tr("לטלפון שלך מתאים המודל המהיר TripoSR. בכרטיס המואר לוחצים \"הורד\", וזה ממשיך לבד ברקע.")
        }
    }

    /**
     * The tour: hello, then the model download first (it takes minutes), then something made in
     * seconds while it downloads (a key ring with the user's name: print products need no model),
     * then where everything is.
     */
    fun stops(ctx: Context) = listOf(
        Stop(Screen.Home, null, Icons.Rounded.AutoAwesome, tr("היי, ברוך הבא ל־{0}!", APP_NAME),
            tr("כאן הופכים תמונה לדגם תלת־ממד ויוצרים דברים להדפסה. הכול קורה בטלפון: התמונות שלך לא עולות לשום שרת.")),
        Stop(Screen.Models, "models_rec", Icons.Rounded.CloudDownload, tr("קודם, נוריד מודל"),
            tr("כדי להפוך תמונות לתלת־ממד צריך להוריד מודל פעם אחת. זה לוקח כמה דקות, אז נתחיל עכשיו.") + " " + modelsText(ctx)),
        Stop(Screen.Home, null, Icons.Rounded.Key, tr("בוא ננסה עכשיו!"),
            tr("בזמן שהמודל יורד: כתוב את השם שלך, ותוך כמה שניות יהיה לך מחזיק מפתחות מוכן להדפסה."), tryNow = true),
        Stop(Screen.Home, "hero", Icons.Rounded.ViewInAr, tr("הקסם המרכזי"),
            tr("בוחרים תמונה אחת, והטלפון בונה ממנה דגם תלת־ממד שאפשר לסובב, לערוך ולהדפיס. הכול בטלפון, בלי אינטרנט.")),
        Stop(Screen.Home, "cards", Icons.Rounded.GridView, tr("יצירות להדפסה"),
            tr("מחזיק מפתחות עם שם, מגנט מתמונה, תבנית לנר ועוד הרבה. לחיצה על משבצת פותחת את כל מה שבה.")),
        Stop(Screen.Make, "nav_make", Icons.Rounded.Add, tr("יצירה"),
            tr("כל מה שאפשר ליצור במקום אחד, עם חיפוש. יש גם ציור ופיסול מאפס.")),
        Stop(Screen.Projects, "project", Icons.Rounded.Favorite, tr("הפרויקטים שלך"),
            tr("כל מה שיצרת נשמר כאן. לב שומר פרויקט לתמיד. פותחים פרויקט כדי לערוך אותו באצבע, לבדוק שהוא תקין ולייצא למדפסת.")),
        Stop(Screen.More, "nav_more", Icons.Rounded.MoreHoriz, tr("עוד"),
            tr("הגדרות, מראה כהה או בהיר, שפה ודיווח על בעיה. גם הסיור הזה מחכה שם אם תרצה לראות אותו שוב.")),
    )

    /** Makes the key ring with [name] and ends the tour on it; the model keeps downloading. */
    fun tryNow(ctx: Context, name: String, style: com.triposr.mobile.Templates.TagStyle) {
        finish(ctx, stay = true)
        com.triposr.mobile.Creations.create(com.triposr.mobile.Creations.Kind.NAME, null, name.trim(),
            com.triposr.mobile.Creations.Options(tagStyle = style))
        Actions.toast(ctx, tr("הנה המחזיק שלך! המודל ממשיך לרדת ברקע."))
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun start() { step = 0 }

    /** Starts the tour the first time the app is used. */
    fun startOnce(ctx: Context) { if (!prefs(ctx).getBoolean("tour_done", false)) start() }

    /** Ends the tour; [stay] keeps the screen on show (the models, at the end), else back home. */
    fun finish(ctx: Context, stay: Boolean = false) {
        step = -1
        prefs(ctx).edit().putBoolean("tour_done", true).apply()
        if (!stay) AppState.navigateRoot(Screen.Home)
    }

    /** Shows [screen]: the models screen opens from "More", so the back button leads there. */
    fun show(screen: Screen) {
        if (AppState.screen == screen) return
        if (screen == Screen.Models) { AppState.navigateRoot(Screen.More); AppState.navigate(Screen.Models) }
        else AppState.navigateRoot(screen)
    }
}

/** Marks a part of the screen the tour can point at. */
fun Modifier.tourTarget(id: String): Modifier = composed {
    DisposableEffect(id) { onDispose { Tour.bounds.remove(id) } }
    onGloballyPositioned { c ->
        val r = c.boundsInRoot()
        if (Tour.bounds[id] != r) Tour.bounds[id] = r
    }
}

@Composable
fun TourOverlay() {
    val ctx = LocalContext.current
    val stops = remember { Tour.stops(ctx) }
    val i = Tour.step
    if (i !in stops.indices) return
    val stop = stops[i]
    LaunchedEffect(i) { Tour.show(stop.screen) }
    BackHandler { Tour.finish(ctx) }
    // "Try it now" has the whole screen: a picture of the key ring, the name and the shape.
    if (stop.tryNow) {
        TryNowPanel(onSkip = { Tour.step = i + 1 }, onBack = { Tour.step = i - 1 })
        return
    }
    // Only point at something once its screen is the one on show.
    val spot = if (AppState.screen == stop.screen) stop.target?.let { Tour.bounds[it] } else null
    // The screen behind is dimmed and does not take taps; the part being explained stays lit, with a bright ring.
    BoxWithConstraints(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { } }) {
        Canvas(Modifier.fillMaxSize().graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }) {
            drawRect(Color(0x99000000))
            if (spot != null) {
                val pad = 8.dp.toPx()
                val at = Offset(spot.left - pad, spot.top - pad)
                val size = Size(spot.width + 2 * pad, spot.height + 2 * pad)
                val round = CornerRadius(minOf(26.dp.toPx(), size.minDimension / 2))
                drawRoundRect(Color.Black, at, size, round, blendMode = BlendMode.Clear)
                drawRoundRect(Color(0x55FFFFFF), at, size, round, style = Stroke(9.dp.toPx()))
                drawRoundRect(Color.White, at, size, round, style = Stroke(3.dp.toPx()))
            }
        }
        // The card keeps out of the way: at the top when the lit part is in the lower half.
        val low = spot != null && spot.center.y > constraints.maxHeight / 2f
        Column(Modifier.align(if (low) Alignment.TopCenter else Alignment.BottomCenter).systemBarsPadding().imePadding()
            .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = if (spot == null) 104.dp else 16.dp)
            .fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(C.CardHigh)
            .border(1.dp, C.Violet, RoundedCornerShape(24.dp)).padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(stop.icon, 40.dp, if (i % 2 == 0) C.Accent else C.Primary)
                Spacer(Modifier.width(12.dp))
                Text(stop.title, color = C.Text, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.height(8.dp))
            Text(stop.text, color = C.Text, fontSize = 15.sp, lineHeight = 22.sp)
            Spacer(Modifier.height(12.dp))
            // Where we are: one dot per stop, the current one long.
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                for (k in stops.indices) Box(Modifier.height(6.dp).width(if (k == i) 18.dp else 6.dp).clip(RoundedCornerShape(50))
                    .background(if (k <= i) C.Violet else C.veil(0x22)))
            }
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (i < stops.size - 1) Text(tr("דלג"), color = C.Sub, fontSize = 14.sp,
                    modifier = Modifier.clip(RoundedCornerShape(50)).pressable { Tour.finish(ctx) }.padding(horizontal = 10.dp, vertical = 10.dp))
                Spacer(Modifier.weight(1f))
                if (i > 0) SoftButton(tr("הקודם")) { Tour.step = i - 1 }
                val last = i == stops.size - 1
                val label = when { i == 0 -> tr("יאללה!"); last -> tr("סיום"); else -> tr("הבא") }
                GradientButton(label) { if (last) Tour.finish(ctx) else Tour.step = i + 1 }
            }
        }
    }
}
