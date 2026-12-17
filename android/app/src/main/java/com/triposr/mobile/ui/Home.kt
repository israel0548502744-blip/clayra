package com.triposr.mobile.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.AddAPhoto
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.triposr.mobile.AppState
import com.triposr.mobile.Capabilities
import com.triposr.mobile.Creations
import com.triposr.mobile.ModelStore
import com.triposr.mobile.Project
import com.triposr.mobile.Screen
import com.triposr.mobile.Settings
import com.triposr.mobile.tr
import com.triposr.mobile.APP_NAME
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Home, laid out like an AI product's start page: who we are, one glowing "create" bar,
 * shortcuts, a swipeable showcase, the creation tools in a row, and the latest projects.
 * Each block has one job, and the order goes from "start something" to "continue something".
 */
@Composable
fun HomeScreen() {
    val ctx = LocalContext.current
    val status = rememberModelStatus()
    val npuStatus = rememberModelStatus(ModelStore.NPU)
    LaunchedEffect(status, npuStatus) {
        if (!com.triposr.mobile.BuildConfig.LAB && status is ModelStore.Status.Ready && npuStatus !is ModelStore.Status.Downloading && !Capabilities.probed(ctx)) startProbe(ctx)
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Spacer(Modifier.height(6.dp))
        HomeHeader(Modifier.padding(horizontal = 20.dp))
        Text(tr("מה ניצור היום? ✨"), color = C.Text, fontSize = 26.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 20.dp))

        // Things that need attention come first, and only when there is something to say.
        Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CrashCard()
            AppState.notice?.let { NoticeCard(it) { AppState.notice = null } }
            UpdateCard()
            // Only while no model is downloaded: after that the model is picked on the create screen.
            if (com.triposr.mobile.BuildConfig.LAB) { if (com.triposr.mobile.Generator.available(LocalContext.current).isEmpty()) LabModelsCard() }
            else if (status !is ModelStore.Status.Ready) ModelCard(status)
            JobCard()
        }

        CreateBar(Modifier.padding(horizontal = 20.dp).tourTarget("hero"))
        Shortcuts()
        Showcase()

        SectionTitle(tr("כלי יצירה"), tr("הכל ({0})", Catalog.all().size)) { AppState.navigateRoot(Screen.Make) }
        LazyRow(Modifier.fillMaxWidth().tourTarget("cards"), contentPadding = PaddingValues(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            item { ToolCard(Icons.Rounded.Edit, tr("ציור ופיסול"), tr("מאפס, באצבע"), true) { Catalog.sculpt.open() } }
            items(Category.entries.toList()) { c ->
                ToolCard(c.icon, c.label, tr("{0} יצירות", Catalog.entries(c).size), c.warm) { AppState.openCategory(c.name) }
            }
        }

        if (AppState.projects.isNotEmpty()) {
            SectionTitle(tr("המשך מאיפה שעצרת"), tr("כל הפרויקטים ({0})", AppState.projects.size)) { AppState.navigateRoot(Screen.Projects) }
            LazyRow(Modifier.fillMaxWidth().tourTarget("recent"), contentPadding = PaddingValues(horizontal = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                items(AppState.projects.take(10), key = { it.id }) { p -> ProjectThumb(p, Modifier.width(188.dp)) }
            }
            val keep = Settings.keepProjects(ctx)
            Text(if (keep > 0) tr("נשמרים {0} הפרויקטים האחרונים. ישנים יותר נמחקים לבד, חוץ מאלה שסימנת בלב. אפשר לשנות בהגדרות.", keep)
                else tr("כל הפרויקטים נשמרים. אפשר לשנות בהגדרות."), color = C.Faint, fontSize = 12.sp, lineHeight = 17.sp,
                modifier = Modifier.padding(horizontal = 20.dp))
        }
        Spacer(Modifier.height(20.dp))
    }
}

/**
 * The lab app's way to its models: a tile per model is on the models screen, one tap away, and
 * this card opens it (and says so when no model is installed yet).
 */
@Composable
private fun LabModelsCard() {
    val ctx = LocalContext.current
    val installed = remember(AppState.screen) { com.triposr.mobile.Generator.available(ctx) }
    Row(Modifier.fillMaxWidth().glass().pressable { AppState.navigateRoot(Screen.More); AppState.navigate(Screen.Models) }.padding(16.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Rounded.Memory, null, tint = C.Violet, modifier = Modifier.size(26.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(tr("המודלים ({0})", com.triposr.mobile.Generator.entries.count { it.inThisApp }), color = C.Text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            // The model is picked on the create screen now, so only a missing model needs a line here.
            // On a phone that can run none of them (no matching NPU, too little memory), say why instead of "download".
            val why = remember { com.triposr.mobile.Generator.entries.filter { it.inThisApp }
                .takeIf { gs -> gs.none { it.offered(ctx) } }?.firstNotNullOfOrNull { it.unavailableReason(ctx) } }
            if (installed.isEmpty()) Text(why ?: tr("עוד לא הורדת מודל. לחץ כאן כדי לבחור ולהוריד."), color = if (why != null) C.Amber else C.Sub, fontSize = 12.sp)
        }
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = C.Sub)
    }
}

/** The logo and name, with search and settings one tap away. */
@Composable
private fun HomeHeader(modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Logo(44)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(APP_NAME, color = C.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Lock, null, tint = C.Green, modifier = Modifier.size(12.dp))
                Spacer(Modifier.width(4.dp))
                Text(tr("בינה מלאכותית שרצה בטלפון שלך"), color = C.Sub, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        RoundIcon(Icons.Rounded.Search, tr("חיפוש")) { AppState.navigateRoot(Screen.Make) }
        Spacer(Modifier.width(8.dp))
        RoundIcon(Icons.Rounded.Settings, tr("הגדרות")) { AppState.navigateRoot(Screen.More); AppState.navigate(Screen.Settings) }
    }
}

@Composable
private fun RoundIcon(icon: ImageVector, label: String, onClick: () -> Unit) {
    Box(Modifier.size(42.dp).glass(CircleShape).pressable(onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, label, tint = C.Text, modifier = Modifier.size(21.dp))
    }
}

/** The glowing "create" bar: the one obvious place to start. */
@Composable
private fun CreateBar(modifier: Modifier = Modifier) {
    val border = Brush.horizontalGradient(if (C.lab) listOf(Color(0xFFFF4D1F), Color(0xFFFF8A1F), Color(0xFFFFC14D)) else listOf(Color(0xFF7C5CFF), Color(0xFFD946EF), Color(0xFFFB923C)))
    Box(modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(border).padding(1.5.dp)) {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(21.dp)).background(C.Card).pressable { AppState.startNew() }
            .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.AddAPhoto, null, tint = C.Violet, modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(10.dp))
            Text(tr("בחר תמונה, ונהפוך אותה לדגם תלת־ממד…"), color = C.Sub, fontSize = 14.sp, maxLines = 2,
                lineHeight = 18.sp, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            Row(Modifier.clip(RoundedCornerShape(16.dp)).background(C.Primary).padding(horizontal = 14.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Bolt, null, tint = Color.White, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text(tr("צור"), color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

/** Shortcuts under the bar, the way AI sites list what they can do. */
@Composable
private fun Shortcuts() {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Pill(Icons.Rounded.AutoAwesome, tr("תמונה לתלת־ממד"), true) { AppState.startNew() }
        Pill(Icons.Rounded.Edit, tr("ציור ופיסול")) { Catalog.sculpt.open() }
        for (c in Category.entries) Pill(c.icon, c.label) { AppState.openCategory(c.name) }
    }
}

@Composable
private fun Pill(icon: ImageVector, label: String, lit: Boolean = false, onClick: () -> Unit) {
    Row(Modifier.clip(CircleShape).background(if (lit) C.Purple.copy(alpha = 0.22f) else C.veil(0x0F))
        .border(1.dp, if (lit) C.Violet.copy(alpha = 0.7f) else C.Stroke, CircleShape)
        .pressable(onClick = onClick).padding(horizontal = 14.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = C.Violet, modifier = Modifier.size(17.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, color = C.Text, fontSize = 14.sp, maxLines = 1)
    }
}

private class Slide(val eyebrow: String, val badge: String, val title: String, val text: String, val button: String,
                    val art: Int, val open: () -> Unit)

/** A few big cards to swipe through: what the app does best. */
@Composable
private fun Showcase() {
    val slides = remember {
        listOf(
            Slide(tr("תמונה לתלת־ממד"), tr("רץ בטלפון, בלי ענן"), tr("דגם תלת־ממד מלא מתמונה אחת"),
                tr("מצלמים חפץ, והבינה המלאכותית בונה אותו מכל הצדדים."), tr("העלה וצור"), 0) { AppState.startNew() },
            Slide(tr("ציור ופיסול"), tr("חדש"), tr("מפסלים באצבע, כמו בחימר"),
                tr("מתחילים מקובייה, כדור או ציור, ומעצבים במגע."), tr("התחל לפסל"), 1) { Catalog.sculpt.open() },
            Slide(tr("שם וטקסט"), tr("מוכן תוך שניות"), tr("מחזיק מפתחות עם השם שלך"),
                tr("כותבים שם, בוחרים צורה, ומדפיסים."), tr("צור מחזיק"), 2) { AppState.openExtra(Creations.Kind.NAME) },
        )
    }
    val pager = rememberPagerState { slides.size }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        HorizontalPager(pager, contentPadding = PaddingValues(horizontal = 20.dp), pageSpacing = 12.dp) { i ->
            SlideCard(slides[i])
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
            for (k in slides.indices) Box(Modifier.padding(horizontal = 3.dp).height(6.dp).width(if (k == pager.currentPage) 18.dp else 6.dp)
                .clip(CircleShape).background(if (k == pager.currentPage) C.Violet else C.veil(0x26)))
        }
    }
}

@Composable
private fun SlideCard(s: Slide) {
    val glow = Brush.linearGradient(if (C.lab) listOf(Color(0xCCF97316), Color(0x55FFB238), Color(0x33F97316)) else listOf(Color(0xCC7C5CFF), Color(0x55D946EF), Color(0x337C5CFF)))
    Box(Modifier.fillMaxWidth().height(250.dp).clip(RoundedCornerShape(26.dp)).background(glow).padding(1.dp)) {
        Box(Modifier.fillMaxSize().clip(RoundedCornerShape(25.dp))
            .background(Brush.linearGradient(listOf(C.CardHigh, C.Card)))) {
            // The picture sits on the far side, behind the words.
            Box(Modifier.align(Alignment.CenterEnd).fillMaxWidth(0.5f).fillMaxSize()) {
                when (s.art) {
                    0 -> WireModel(Modifier.fillMaxSize().padding(10.dp))
                    1 -> WireModel(Modifier.fillMaxSize().padding(14.dp), cube = true)
                    else -> KeyringPicture(APP_NAME, com.triposr.mobile.Templates.TagStyle.OUTLINE,
                        Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 50.dp))
                }
            }
            Column(Modifier.fillMaxWidth(0.62f).fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(s.eyebrow, color = C.Violet, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                Text(s.badge, color = C.Text, fontSize = 11.sp, maxLines = 1,
                    modifier = Modifier.clip(CircleShape).background(C.veil(0x14)).border(1.dp, C.Stroke, CircleShape)
                        .padding(horizontal = 9.dp, vertical = 3.dp))
                Text(s.title, color = C.Text, fontSize = 19.sp, fontWeight = FontWeight.Bold, lineHeight = 23.sp, maxLines = 2)
                Text(s.text, color = C.Sub, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 2)
                Spacer(Modifier.weight(1f).height(4.dp))
                Row(Modifier.clip(CircleShape).background(C.Accent).pressable(onClick = s.open)
                    .padding(horizontal = 16.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.AutoAwesome, null, tint = Color.White, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(s.button, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

/**
 * A slowly turning glowing wireframe (a geodesic ball or a cube) on a floor of light: the
 * "a model is being built" picture of the showcase.
 */
@Composable
private fun WireModel(modifier: Modifier, cube: Boolean = false) {
    val angle = if (LocalAnimations.current) {
        val t = rememberInfiniteTransition(label = "wire")
        val a by t.animateFloat(0f, (2 * Math.PI).toFloat(), infiniteRepeatable(tween(14000, easing = LinearEasing), RepeatMode.Restart), label = "turn")
        a
    } else 0.6f
    val (verts, edges) = remember(cube) { if (cube) cubeShape() else ballShape() }
    val lineA = if (C.lab) Color(0xFFFF8A3D) else Color(0xFF8B7CFF); val lineB = if (C.lab) Color(0xFFFFC46B) else Color(0xFFE879F9)
    Canvas(modifier) {
        val c = Offset(size.width / 2, size.height * 0.46f)
        val r = size.minDimension * 0.36f
        // Floor: a glowing ellipse and a few rings.
        drawOval(Brush.radialGradient(listOf(if (C.lab) Color(0x66F97316) else Color(0x667C5CFF), Color.Transparent), Offset(c.x, c.y + r * 1.15f), r * 1.3f),
            Offset(c.x - r * 1.3f, c.y + r * 0.85f), Size(r * 2.6f, r * 0.6f))
        val ca = cos(angle); val sa = sin(angle); val tilt = 0.42f; val ct = cos(tilt); val st = sin(tilt)
        val pts = verts.map { v ->
            val x = v[0] * ca + v[2] * sa; val z = -v[0] * sa + v[2] * ca
            val y = v[1] * ct - z * st; val zz = v[1] * st + z * ct
            Triple(c.x + x * r, c.y - y * r, zz)
        }
        for ((a, b) in edges) {
            val p = pts[a]; val q = pts[b]
            val front = ((p.third + q.third) / 2 + 1f) / 2f  // 0 back .. 1 front
            val col = if (front > 0.5f) lineB else lineA
            drawLine(col.copy(alpha = 0.16f * (0.4f + front)), Offset(p.first, p.second), Offset(q.first, q.second), 6f, StrokeCap.Round)
            drawLine(col.copy(alpha = 0.35f + 0.6f * front), Offset(p.first, p.second), Offset(q.first, q.second), 2.2f, StrokeCap.Round)
        }
        for (p in pts) drawCircle(Color.White.copy(alpha = 0.35f + 0.5f * ((p.third + 1f) / 2f)), 3.2f, Offset(p.first, p.second))
    }
}

/** An icosahedron split once: a round, even net of lines. */
private fun ballShape(): Pair<List<FloatArray>, List<Pair<Int, Int>>> {
    val g = ((1 + sqrt(5.0)) / 2).toFloat()
    val base = listOf(floatArrayOf(-1f, g, 0f), floatArrayOf(1f, g, 0f), floatArrayOf(-1f, -g, 0f), floatArrayOf(1f, -g, 0f),
        floatArrayOf(0f, -1f, g), floatArrayOf(0f, 1f, g), floatArrayOf(0f, -1f, -g), floatArrayOf(0f, 1f, -g),
        floatArrayOf(g, 0f, -1f), floatArrayOf(g, 0f, 1f), floatArrayOf(-g, 0f, -1f), floatArrayOf(-g, 0f, 1f))
    val faces = listOf(intArrayOf(0, 11, 5), intArrayOf(0, 5, 1), intArrayOf(0, 1, 7), intArrayOf(0, 7, 10), intArrayOf(0, 10, 11),
        intArrayOf(1, 5, 9), intArrayOf(5, 11, 4), intArrayOf(11, 10, 2), intArrayOf(10, 7, 6), intArrayOf(7, 1, 8),
        intArrayOf(3, 9, 4), intArrayOf(3, 4, 2), intArrayOf(3, 2, 6), intArrayOf(3, 6, 8), intArrayOf(3, 8, 9),
        intArrayOf(4, 9, 5), intArrayOf(2, 4, 11), intArrayOf(6, 2, 10), intArrayOf(8, 6, 7), intArrayOf(9, 8, 1))
    val verts = base.map { norm(it) }.toMutableList()
    val mid = HashMap<Long, Int>()
    fun middle(a: Int, b: Int): Int {
        val key = minOf(a, b).toLong() * 1000 + maxOf(a, b)
        return mid.getOrPut(key) {
            val p = verts[a]; val q = verts[b]
            verts.add(norm(floatArrayOf((p[0] + q[0]) / 2, (p[1] + q[1]) / 2, (p[2] + q[2]) / 2))); verts.size - 1
        }
    }
    val edges = HashSet<Pair<Int, Int>>()
    fun edge(a: Int, b: Int) { edges.add(minOf(a, b) to maxOf(a, b)) }
    for (f in faces) {
        val ab = middle(f[0], f[1]); val bc = middle(f[1], f[2]); val ca = middle(f[2], f[0])
        for (t in listOf(intArrayOf(f[0], ab, ca), intArrayOf(f[1], bc, ab), intArrayOf(f[2], ca, bc), intArrayOf(ab, bc, ca))) {
            edge(t[0], t[1]); edge(t[1], t[2]); edge(t[2], t[0])
        }
    }
    return verts to edges.toList()
}

/** A cube with each face split in a 3×3 grid, like a block of clay ready to shape. */
private fun cubeShape(): Pair<List<FloatArray>, List<Pair<Int, Int>>> {
    val s = 0.72f
    val verts = ArrayList<FloatArray>(); val edges = ArrayList<Pair<Int, Int>>()
    val steps = listOf(-s, -s / 3, s / 3, s)
    // Lines along each axis on the cube's surface.
    for (axis in 0..2) for (u in steps) for (v in steps) {
        if (u != -s && u != s && v != -s && v != s) continue
        val a = FloatArray(3); val b = FloatArray(3)
        val o1 = (axis + 1) % 3; val o2 = (axis + 2) % 3
        a[axis] = -s; b[axis] = s; a[o1] = u; b[o1] = u; a[o2] = v; b[o2] = v
        verts.add(a); verts.add(b); edges.add(verts.size - 2 to verts.size - 1)
    }
    return verts to edges
}

private fun norm(v: FloatArray): FloatArray {
    val l = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
    return floatArrayOf(v[0] / l, v[1] / l, v[2] / l)
}

/** A tool in the row: a big icon, its name and how many things it makes. */
@Composable
private fun ToolCard(icon: ImageVector, label: String, sub: String, warm: Boolean, onClick: () -> Unit) {
    Column(Modifier.width(124.dp).glass(RoundedCornerShape(22.dp)).pressable(onClick = onClick).padding(vertical = 16.dp, horizontal = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        IconTile(icon, 54.dp, if (warm) C.Primary else C.Accent)
        Spacer(Modifier.height(12.dp))
        Text(label, color = C.Text, fontSize = 14.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center,
            maxLines = 2, lineHeight = 18.sp, modifier = Modifier.height(36.dp))
        Text(sub, color = C.Sub, fontSize = 12.sp, maxLines = 1)
    }
}

/** A section's name, with a link to all of it. */
@Composable
private fun SectionTitle(title: String, more: String, onMore: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = C.Text, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        Row(Modifier.clip(CircleShape).pressable(onClick = onMore).padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(more, color = C.Violet, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(4.dp))
            Icon(Icons.AutoMirrored.Rounded.ArrowForward, null, tint = C.Violet, modifier = Modifier.size(16.dp))
        }
    }
}

/** A model being made, or one that just finished, one tap away. */
@Composable
private fun JobCard() {
    val job = AppState.job ?: return
    val running = AppState.isRunning
    if (!running && !(job.done && AppState.mesh != null)) return
    Row(Modifier.fillMaxWidth().glass(RoundedCornerShape(22.dp))
        .pressable { if (running) AppState.navigate(Screen.Processing) else AppState.showResult() }.padding(12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(56.dp).clip(RoundedCornerShape(16.dp)).background(C.Sink)) {
            (AppState.framed ?: AppState.input)?.let {
                Image(it.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(if (running) Icons.Rounded.ViewInAr else Icons.Rounded.CheckCircle, null,
                    tint = if (running) C.Violet else C.Green, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (running) tr("יוצר מודל…") else tr("המודל מוכן!"), color = C.Text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
            if (running) GlowBar(job.overall, Modifier.fillMaxWidth())
            Text(if (running) job.status else tr("לחץ לצפייה"), color = C.Sub, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** What kind of thing a project is, for its card. */
fun projectKind(p: Project): String = when {
    p.kind == "SCULPT" -> tr("ציור ופיסול")
    p.group != "craft" -> tr("תמונה לתלת־ממד")
    else -> runCatching { Creations.Kind.valueOf(p.kind).label }.getOrDefault(tr("יצירה"))
}

/** "130K" style counts. */
fun shortCount(n: Int): String = when {
    n >= 1_000_000 -> "%.1fM".format(n / 1_000_000f)
    n >= 1_000 -> "${n / 1000}K"
    else -> n.toString()
}

/** The faint floor grid behind a model's picture on its card. */
@Composable
fun FloorGrid(modifier: Modifier) {
    val line = C.veil(0x16)
    Canvas(modifier) {
        val w = size.width; val h = size.height
        val horizon = h * 0.42f
        for (i in 0..7) {
            val t = i / 7f
            val y = horizon + (h - horizon) * t * t
            drawLine(line, Offset(0f, y), Offset(w, y), 1.5f)
        }
        for (i in -6..6) {
            val x = w / 2 + i * w / 10f
            drawLine(line, Offset(w / 2 + i * w / 40f, horizon), Offset(x + i * w / 6f, h), 1.5f)
        }
    }
}
