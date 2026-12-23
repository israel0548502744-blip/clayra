package com.triposr.mobile.ui

import com.triposr.mobile.tr
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.AddPhotoAlternate
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Home
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.triposr.mobile.BuildConfig
import com.triposr.mobile.AppState
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.Terrain
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import com.triposr.mobile.Extras
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Slider
import kotlin.math.roundToInt
import com.triposr.mobile.TripoEngine
import com.triposr.mobile.Backend
import com.triposr.mobile.Capabilities
import com.triposr.mobile.CrashLog
import com.triposr.mobile.Generator
import com.triposr.mobile.ImageIssue
import com.triposr.mobile.ModelStore
import com.triposr.mobile.Project
import com.triposr.mobile.Quality
import com.triposr.mobile.Screen
import com.triposr.mobile.Settings
import com.triposr.mobile.Stage
import com.triposr.mobile.Support
import com.triposr.mobile.Updater
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Polls DownloadManager while visible. */
@Composable
fun rememberModelStatus(pack: com.triposr.mobile.Pack = ModelStore.MAIN): ModelStore.Status {
    val ctx = LocalContext.current
    // Per pack: Turbo's changes with the chosen processor.
    var status by remember(pack) { mutableStateOf(runCatching { ModelStore.status(ctx, pack) }.getOrDefault(ModelStore.Status.Missing)) }
    LaunchedEffect(pack) {
        while (true) {
            status = runCatching { ModelStore.status(ctx, pack) }.getOrDefault(ModelStore.Status.Missing)
            delay(if (status is ModelStore.Status.Downloading) 600 else 2000)
        }
    }
    return status
}

/** Floating glass navigation bar with a raised "create" orb in the middle. */
@Composable
fun BottomNav(current: Screen) {
    Box(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp, top = 4.dp), contentAlignment = Alignment.BottomCenter) {
        Row(
            Modifier.fillMaxWidth().height(70.dp).glass(RoundedCornerShape(35.dp), strong = true).padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.SpaceAround,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            NavItem(Icons.Rounded.Home, tr("בית"), current == Screen.Home, "nav_home") { AppState.navigateRoot(Screen.Home) }
            NavItem(Icons.Rounded.Add, tr("יצירה"), current == Screen.Make, "nav_make") { AppState.navigateRoot(Screen.Make) }
            NavItem(Icons.Rounded.GridView, tr("הפרויקטים"), current == Screen.Projects, "nav_projects") { AppState.navigateRoot(Screen.Projects) }
            val errors = remember(com.triposr.mobile.Health.tick.intValue) { com.triposr.mobile.Health.errorCount() }
            NavItem(Icons.Rounded.MoreHoriz, tr("עוד"), current == Screen.More, "nav_more", dot = errors > 0) { AppState.navigateRoot(Screen.More) }
        }
    }
}

@Composable
private fun NavItem(icon: ImageVector, label: String, selected: Boolean, mark: String, dot: Boolean = false, onClick: () -> Unit) {
    Column(
        Modifier.tourTarget(mark).clip(RoundedCornerShape(16.dp)).pressable(onClick = onClick).padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box {
            Icon(icon, label, tint = if (selected) C.Violet else C.Faint, modifier = Modifier.size(24.dp))
            if (dot) Box(Modifier.align(Alignment.TopEnd).size(8.dp).clip(CircleShape).background(C.Red))
        }
        Text(label, color = if (selected) C.Text else C.Faint, fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
        Box(Modifier.padding(top = 3.dp).size(width = 14.dp, height = 3.dp).clip(CircleShape)
            .background(if (selected) C.Violet else Color.Transparent))
    }
}

/** The app's mark, same as the launcher icon: Sculpzy's sculpted cube on violet-to-magenta, or in the
 *  LAB app (Clayra) a faceted lump of clay on amber-to-terracotta (its logo_mark paints its own tile). */
@Composable
fun Logo(size: Int = 56) {
    val shape = RoundedCornerShape((size * 40 / 176f).dp)
    val glow = if (BuildConfig.LAB) Color(0xFFEF4E2B) else C.Purple
    val tile = if (BuildConfig.LAB) listOf(Color(0xFFFFB347), Color(0xFFEF4E2B)) else listOf(Color(0xFF6D5BFF), Color(0xFFD946EF))
    Box(
        Modifier.size(size.dp).shadow(16.dp, shape, ambientColor = glow, spotColor = glow).clip(shape)
            .background(Brush.linearGradient(tile)),
    ) {
        androidx.compose.foundation.Image(androidx.compose.ui.res.painterResource(com.triposr.mobile.R.drawable.logo_mark), null,
            Modifier.fillMaxSize())
    }
}

@Composable
private fun processorSummary(ctx: android.content.Context): String {
    if (ProbeUi.running) return tr("בודק את המעבדים…")
    if (!Capabilities.probed(ctx)) return tr("ייבדק אחרי הורדת המודל")
    return tr("פועל על {0}", Capabilities.best(ctx).label)
}

@Composable
private fun StatusPill(status: ModelStore.Status, modifier: Modifier) {
    val (text, color) = when (status) {
        ModelStore.Status.Ready -> (if (ProbeUi.running) tr("בודק את המעבדים…") else tr("המודל מוכן · עובד בלי אינטרנט")) to C.Green
        is ModelStore.Status.Downloading -> tr("מוריד את המודל {0}%", (status.done * 100 / status.total)) to C.Violet
        ModelStore.Status.Missing -> tr("צריך להוריד את המודל פעם אחת") to C.Amber
        is ModelStore.Status.Failed -> tr("הורדת המודל נכשלה") to C.Red
    }
    Row(modifier.glass(CircleShape).padding(horizontal = 14.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(8.dp))
        Text(text, color = C.Text, fontSize = 13.sp)
    }
}

/** Card in the style of the reference: icon tile + title on one side, a preview panel on the other. */
@Composable
private fun FeatureCard(
    icon: ImageVector, title: String, subtitle: String, modifier: Modifier = Modifier,
    onClick: () -> Unit, preview: @Composable () -> Unit,
) {
    Row(
        modifier.fillMaxWidth().height(124.dp).glass(RoundedCornerShape(26.dp)).pressable(onClick = onClick).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(0.9f).padding(horizontal = 6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            IconTile(icon, 46.dp)
            Column {
                Text(title, color = C.Text, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                Text(subtitle, color = C.Sub, fontSize = 12.sp, maxLines = 1)
            }
        }
        Box(Modifier.weight(1.1f).fillMaxSize().clip(RoundedCornerShape(18.dp)).background(C.Sink)
            .border(1.dp, C.veil(0x14), RoundedCornerShape(18.dp))) { preview() }
    }
}

@Composable
private fun PreviewPanel(image: android.graphics.Bitmap?, progress: Float, label: String) {
    Box(Modifier.fillMaxSize()) {
        if (image != null) Image(image.asImageBitmap(), null, contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize().alpha(0.92f))
        else Icon(Icons.Rounded.AddPhotoAlternate, null, tint = C.Faint, modifier = Modifier.size(36.dp).align(Alignment.Center))
        Box(Modifier.fillMaxWidth().align(Alignment.BottomCenter)
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC0B0720)))).padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                GlowBar(progress, Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                Text(label, color = C.Text, fontSize = 11.sp, maxLines = 1)
            }
        }
    }
}

@Composable
private fun ThumbStack(projects: List<Project>) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (projects.isEmpty()) Text(tr("עוד אין מודלים"), color = C.Faint, fontSize = 12.sp)
        projects.reversed().forEachIndexed { idx, p ->
            val k = projects.size - 1 - idx
            val bmp = rememberThumb(p)
            Box(Modifier.offset(x = (k * 22 - 22).dp).size(64.dp).shadow(8.dp, RoundedCornerShape(16.dp))
                .clip(RoundedCornerShape(16.dp)).background(C.CardHigh).border(1.dp, C.veil(0x33), RoundedCornerShape(16.dp))) {
                if (bmp != null) Image(bmp.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            }
        }
    }
}

@Composable
private fun ProcessorPanel() {
    val ctx = LocalContext.current
    val results = remember(ProbeUi.tick, ProbeUi.running) { Capabilities.results(ctx) }
    Column(Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.SpaceEvenly) {
        for (b in Backend.entries) {
            val s = results[b]?.support ?: Support.UNKNOWN
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(when (s) {
                    Support.OK -> C.Green; Support.UNKNOWN -> C.Faint; else -> C.Red
                }))
                Spacer(Modifier.width(8.dp))
                Text(b.short, color = C.Text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(36.dp))
                Text(s.label, color = C.Sub, fontSize = 11.sp, maxLines = 1)
            }
        }
    }
}

/** The card picture: the model itself when drawn ([MeshRender]), else the photo it came from. */
@Composable
fun rememberThumb(p: Project): android.graphics.Bitmap? {
    val ctx = LocalContext.current
    val tick = AppState.renders
    // Keyed on this project's own picture, so drawing another project's picture reloads nothing.
    val key = remember(p.id, p.triangles, tick) {
        val f = java.io.File(p.dir(ctx), "render.png")
        "${p.id}:${p.triangles}:${if (f.exists()) f.lastModified() else 0}"
    }
    // Decoded off the main thread: a list of cards decoding PNGs while drawing froze the app (ANR).
    return androidx.compose.runtime.produceState(thumbCache.get(key), key) {
        if (value == null) value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { p.render(ctx) ?: p.thumb(ctx) }.getOrNull()?.also { thumbCache.put(key, it) }
        }
    }.value
}

private val thumbCache = object : android.util.LruCache<String, android.graphics.Bitmap>(24 * 1024) {
    override fun sizeOf(key: String, value: android.graphics.Bitmap) = value.byteCount / 1024
}

/** A project card: the model on a faint floor, its name, what it is and how detailed. */
@Composable
fun ProjectThumb(p: Project, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val bmp = rememberThumb(p)
    val drawn = remember(p.id, AppState.renders) { java.io.File(p.dir(ctx), "render.png").exists() }
    Column(modifier.glass(RoundedCornerShape(22.dp)).pressable { AppState.open(p) }.padding(8.dp)) {
        Box(Modifier.fillMaxWidth().aspectRatio(1.15f).clip(RoundedCornerShape(16.dp)).background(C.Sink)) {
            if (drawn) FloorGrid(Modifier.fillMaxSize())
            if (bmp != null) Image(bmp.asImageBitmap(), null, contentScale = if (drawn) ContentScale.Fit else ContentScale.Crop,
                modifier = Modifier.fillMaxSize().padding(if (drawn) 6.dp else 0.dp))
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                Text(p.name, color = C.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(projectKind(p) + " · " + tr("{0} פוליגונים", shortCount(p.triangles)), color = C.Faint, fontSize = 11.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(vertical = 2.dp))
            }
            HeartButton(p)
        }
    }
}

/** Like / unlike a project. Liked projects are kept for good. */
@Composable
fun HeartButton(p: Project, modifier: Modifier = Modifier) {
    Box(modifier.size(34.dp).clip(CircleShape).background((if (C.lab) Color(0xAA1E0F06) else Color(0xAA120B2A))).border(1.dp, Color(0x33FFFFFF), CircleShape)
        .pressable { AppState.toggleFavorite(p) }, contentAlignment = Alignment.Center) {
        Icon(if (p.favorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder, tr(if (p.favorite) "הסר מאהבתי" else "אהבתי"),
            tint = if (p.favorite) Color(0xFFFF5C8A) else Color.White, modifier = Modifier.size(18.dp))
    }
}

@Composable
fun NoticeCard(text: String, onDismiss: () -> Unit) {
    Section {
        Row(verticalAlignment = Alignment.Top) {
            Icon(Icons.Rounded.Warning, null, tint = C.Amber)
            Spacer(Modifier.width(10.dp))
            Text(text, color = C.Text, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Icon(Icons.Rounded.Close, tr("סגור"), tint = C.Sub, modifier = Modifier.pressable(onClick = onDismiss))
        }
    }
}

@Composable
fun CrashCard() {
    // Store users don't get a crash banner: the report waits quietly in Settings, Support.
    if (BuildConfig.STORE) return
    val ctx = LocalContext.current
    var report by remember { mutableStateOf(CrashLog.pendingReport) }
    val r = report ?: return
    Section {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.BugReport, null, tint = C.Red)
            Spacer(Modifier.width(10.dp))
            Text(tr("האפליקציה נסגרה בפעם הקודמת בגלל תקלה"), color = C.Text, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f))
        }
        Text(tr("העתק את הדוח והדבק אותו בצ'אט כדי שאוכל לתקן."), color = C.Sub, fontSize = 13.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GradientButton(tr("העתק דוח"), Modifier.weight(1f), icon = Icons.Rounded.ContentCopy) {
                Actions.copy(ctx, r, tr("דוח הקריסה"))
            }
            SoftButton(tr("סגור"), Modifier.weight(0.6f)) { CrashLog.dismissPending(); report = null }
        }
    }
}

object UpdateFlow {
    var downloadId by mutableStateOf<Long?>(null)
    var progress by mutableFloatStateOf(0f)
}

@Composable
fun UpdateCard() {
    val ctx = LocalContext.current
    val u = AppState.update ?: return
    val id = UpdateFlow.downloadId
    LaunchedEffect(id) {
        if (id == null) return@LaunchedEffect
        while (true) {
            UpdateFlow.progress = Updater.progress(ctx, id)
            if (UpdateFlow.progress >= 1f) { Updater.install(ctx, u); break }
            if (UpdateFlow.progress < 0f) break
            delay(500)
        }
    }
    Section {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconTile(Icons.Rounded.SystemUpdate, 40.dp, Brush.linearGradient(listOf(Color(0xFF22C55E), Color(0xFF14B8A6))))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(tr("גרסה חדשה זמינה"), color = C.Text, fontWeight = FontWeight.Bold)
                Text(tr("build {0} · {1} MB · המודל לא יורד שוב", u.build, u.sizeMb), color = C.Sub, fontSize = 12.sp)
            }
        }
        when {
            id == null -> GradientButton(tr("עדכן עכשיו"), Modifier.fillMaxWidth(), icon = Icons.Rounded.CloudDownload) {
                UpdateFlow.downloadId = Updater.download(ctx, u)
            }
            UpdateFlow.progress < 0f -> SoftButton(tr("ההורדה נכשלה, נסה שוב"), Modifier.fillMaxWidth()) { UpdateFlow.downloadId = null }
            UpdateFlow.progress >= 1f -> GradientButton(tr("התקן"), Modifier.fillMaxWidth()) { Updater.install(ctx, u) }
            else -> GlowBar(UpdateFlow.progress, Modifier.fillMaxWidth())
        }
    }
}

@Composable
fun ModelCard(status: ModelStore.Status, compact: Boolean = true) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    fun startDownload() {
        error = null
        scope.launch {
            runCatching { ModelStore.startDownload(ctx) }
                .onFailure { CrashLog.error("model download", it); error = if (it is ModelStore.UserError) it.message else tr("לא הצלחתי להתחיל הורדה: {0}", it.message) }
        }
    }
    when (status) {
        ModelStore.Status.Ready -> if (compact) Unit
            else Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.CheckCircle, null, tint = C.Green, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(tr("המודל מותקן · {0} MB", ModelStore.sizeOnDisk(ctx) shr 20), color = C.Green)
            }
        ModelStore.Status.Missing -> Section {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(Icons.Rounded.CloudDownload, 44.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(tr("הורדת מודל ה-AI"), color = C.Text, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text(tr("פעם אחת, כ-1.7GB. ממשיך ברקע, ובברירת מחדל מחכה לוויי־פיי"), color = C.Sub, fontSize = 12.sp)
                }
            }
            GradientButton(tr("הורד מודל"), Modifier.fillMaxWidth(), icon = Icons.Rounded.CloudDownload) { startDownload() }
            error?.let { Text(it, color = C.Red, fontSize = 13.sp) }
        }
        is ModelStore.Status.Downloading -> Section {
            val pct = status.done.toFloat() / status.total
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("מוריד את המודל"), color = C.Text, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                GradientText("${(pct * 100).toInt()}%", 20.sp, brush = C.Primary)
            }
            GlowBar(pct, Modifier.fillMaxWidth(), C.Primary)
            Text(tr("{0} / {1} MB · אפשר לצאת מהאפליקציה", status.done shr 20, status.total shr 20), color = C.Sub, fontSize = 12.sp)
            WifiWait(status, ModelStore.MAIN)
            SoftButton(tr("בטל הורדה"), Modifier.fillMaxWidth()) { ModelStore.cancel(ctx) }
        }
        is ModelStore.Status.Failed -> Section(title = tr("הורדת המודל נכשלה")) {
            Text(status.message, color = C.Red, fontSize = 13.sp)
            GradientButton(tr("נסה שוב"), Modifier.fillMaxWidth()) { startDownload() }
        }
    }
}

@Composable
fun CreateScreen(onGallery: () -> Unit, onCamera: () -> Unit, onFiles: () -> Unit) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { PhotoTips.showOnce(ctx) }
    val status = rememberModelStatus()
    var backend by remember { mutableStateOf(Settings.backendChoice(ctx)) }
    var quality by remember { mutableStateOf(Settings.quality(ctx)) }
    var removeBg by remember { mutableStateOf(Settings.removeBackground(ctx)) }
    var smooth by remember { mutableStateOf(Settings.smooth(ctx)) }
    var generator by remember { mutableStateOf(Settings.generator(ctx)) }
    var startError by remember { mutableStateOf<String?>(null) }
    // By goal first (fast / for printing / most accurate, CreateGoals.kt); the model and its settings under "advanced".
    val goals = remember(com.triposr.mobile.TurboProcessor.current) { goalOptions(ctx) }
    var goal by remember { mutableStateOf(com.triposr.mobile.Goals.current(ctx)) }
    var advanced by remember { mutableStateOf(goal == null) }
    fun pickGoal(o: GoalOption) {
        goal = o.plan.goal; com.triposr.mobile.Goals.set(ctx, o.plan.goal); startError = null
        generator = o.plan.model; Settings.setGenerator(ctx, o.plan.model)
        if (o.plan.smooth == true && !smooth) { smooth = true; Settings.setSmooth(ctx, true) }
    }
    // The remembered goal's model and smoothing (a first launch has no model chosen yet).
    LaunchedEffect(Unit) { goals.firstOrNull { it.plan.goal == goal && it.state == GoalState.READY }?.let { o ->
        if (generator != o.plan.model || (o.plan.smooth == true && !smooth)) pickGoal(o) } }
    fun custom() { if (goal != null) { goal = null; com.triposr.mobile.Goals.set(ctx, null) } }
    // The lab app shows a card for each of its models, also one not downloaded or that this phone can't
    // run (dimmed, with the reason below); Sculpzy shows the installed ones.
    val generators = remember { if (BuildConfig.LAB) Generator.entries.filter { it.inThisApp } else Generator.available(ctx) }
    var sourceMenu by remember { mutableStateOf(false) }
    var showOriginal by remember { mutableStateOf(false) }
    var tapMode by remember { mutableStateOf(false) }
    val tapAvailable = rememberModelStatus(Extras.TAP.pack) is ModelStore.Status.Ready
    val image = AppState.input
    val preview = AppState.preview?.takeIf { it.source === image }
    // Picture and model chosen: the model's first graph opens ahead (closed again if the screen is left unused).
    LaunchedEffect(preview, generator, com.triposr.mobile.TurboProcessor.current) { AppState.preload(generator) }
    DisposableEffect(Unit) { onDispose { AppState.cancelPreload() } }
    // Models other than TripoSR are only offered once installed (Settings.generator).
    val modelReady = if (BuildConfig.LAB) generator.ready(ctx) else status is ModelStore.Status.Ready || generator != Generator.TRIPOSR
    // Lab app: why this phone can't run the chosen model (no matching NPU, too little memory), in plain words.
    val blocked = remember(generator) { if (BuildConfig.LAB) generator.unavailableReason(ctx) else null }
    val canStart = image != null && modelReady && blocked == null && !AppState.isRunning
    fun create() { startError = startCreate(ctx, generator, if (BuildConfig.LAB) null else backend, quality, removeBg, smooth) }

    Column(Modifier.fillMaxSize()) {
        TopBar(tr("תמונה לתלת־ממד"), onBack = { AppState.back() })
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Box(Modifier.enter(0)) {
                Box(
                    Modifier.fillMaxWidth().height(280.dp).glass(RoundedCornerShape(28.dp))
                        .then(if (tapMode && image != null) Modifier else Modifier.pressable { sourceMenu = true }),
                    contentAlignment = Alignment.Center,
                ) {
                    if (image != null && tapMode && preview != null) {
                        // Tap-to-select: taps land on the work image; outside the selection is dimmed.
                        val shown = preview.selection ?: preview.work
                        Image(shown.asImageBitmap(), null, contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize().padding(14.dp).pointerInput(shown) {
                                detectTapGestures { o ->
                                    val sc = minOf(size.width / shown.width.toFloat(), size.height / shown.height.toFloat())
                                    val x = (o.x - (size.width - shown.width * sc) / 2) / sc
                                    val y = (o.y - (size.height - shown.height * sc) / 2) / sc
                                    if (x in 0f..shown.width.toFloat() && y in 0f..shown.height.toFloat()) AppState.tap(x, y)
                                }
                            })
                        if (AppState.tapPoints.isEmpty() && !AppState.previewBusy) Text(tr("גע באובייקט שתרצה"), color = C.Text, fontSize = 13.sp,
                            modifier = Modifier.align(Alignment.TopCenter).padding(top = 12.dp).glass(CircleShape, strong = true)
                                .padding(horizontal = 12.dp, vertical = 6.dp))
                        if (AppState.previewBusy) Row(Modifier.align(Alignment.Center).glass(CircleShape, strong = true)
                            .padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(16.dp), color = C.Violet, strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text(tr("בוחר…"), color = C.Text, fontSize = 12.sp)
                        }
                    } else if (image != null) {
                        // By default show what the model will get: the cut-out framed on grey.
                        val shown = if (showOriginal || preview == null) image else preview.framed
                        Image(shown.asImageBitmap(), null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize().padding(14.dp))
                        if (AppState.previewBusy) Row(Modifier.align(Alignment.Center).glass(CircleShape, strong = true)
                            .padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(16.dp), color = C.Violet, strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text(if (removeBg) tr("מסיר רקע…") else tr("מכין תצוגה…"), color = C.Text, fontSize = 12.sp)
                        }
                        if (preview != null) Row(Modifier.align(Alignment.BottomCenter).padding(10.dp).glass(CircleShape, strong = true)
                            .padding(3.dp)) {
                            for ((label, original) in listOf(tr("מה שהמודל רואה") to false, tr("מקור") to true)) {
                                val on = showOriginal == original
                                Text(label, color = if (on) Color.White else C.Sub, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.clip(CircleShape).then(if (on) Modifier.background(C.Primary) else Modifier)
                                        .clickable { showOriginal = original }.padding(horizontal = 12.dp, vertical = 6.dp))
                            }
                        }
                        Row(Modifier.align(Alignment.TopStart).padding(12.dp).glass(CircleShape, strong = true)
                            .padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.AddPhotoAlternate, null, tint = C.Text, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(tr("החלף"), color = C.Text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    } else Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        IconTile(Icons.Rounded.AddPhotoAlternate, 64.dp, C.Primary)
                        Spacer(Modifier.height(14.dp))
                        Text(tr("העלה תמונה"), color = C.Text, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        Text(tr("גלריה · מצלמה · קבצים"), color = C.Sub, fontSize = 13.sp)
                    }
                }
                DropdownMenu(sourceMenu, { sourceMenu = false }, containerColor = C.CardHigh,
                    shape = RoundedCornerShape(18.dp)) {
                    SourceItem(Icons.Rounded.PhotoLibrary, tr("גלריה")) { sourceMenu = false; onGallery() }
                    SourceItem(Icons.Rounded.PhotoCamera, tr("מצלמה")) { sourceMenu = false; onCamera() }
                    SourceItem(Icons.Rounded.FolderOpen, tr("קבצים")) { sourceMenu = false; onFiles() }
                }
            }

            if (tapAvailable && image != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SoftButton(if (tapMode) tr("סיום בחירה") else tr("בחר אובייקט בנגיעה"), Modifier.weight(1f), Icons.Rounded.TouchApp) {
                    tapMode = !tapMode
                }
                if (AppState.tapPoints.isNotEmpty()) SoftButton(tr("נקה"), Modifier.weight(0.5f)) { AppState.clearTaps() }
            }
            if (preview != null) PreviewNotes(preview, tapAvailable, tapMode, canStart, onCreate = { create() }, onTapOther = { tapMode = true })
            CameraAngleHint(onRetake = onCamera)  // the photo looked down at the object (ui/PrintWizard.kt)

            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).pressable { PhotoTips.show = true }.padding(vertical = 4.dp).enter(1),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Rounded.Lightbulb, null, tint = C.Violet, modifier = Modifier.size(18.dp))
                Text(tr("4 טיפים לצילום שיוצא מושלם"), color = C.Violet, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = C.Violet, modifier = Modifier.size(18.dp))
            }

            GoalCards(goals, goal, enabled = !AppState.isRunning) { pickGoal(it) }
            // Turbo's steps: the goal's, or the user's own setting.
            val goalSteps = goals.firstOrNull { it.plan.goal == goal && it.plan.model == generator }?.plan?.steps
            RunsOnLine(generator, goalSteps ?: Settings.turboSteps(ctx).takeIf { generator == Generator.HUNYUAN_TURBO })
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { advanced = !advanced }.padding(vertical = 4.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Tune, null, tint = C.Violet, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text(tr("מתקדם"), color = C.Text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, modifier = Modifier.weight(1f))
                if (goal == null) Text(tr("מותאם אישית"), color = C.Sub, fontSize = 12.sp, modifier = Modifier.padding(end = 6.dp))
                Icon(if (advanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, tint = C.Sub)
            }
            if (advanced && generators.size > 1) Section(Modifier.enter(2), title = tr("מודל")) {
                GeneratorCards(generators, generator, disabled = { BuildConfig.LAB && !it.ready(ctx) }) {
                    if (it != generator) custom()
                    generator = it; startError = null
                    if (it.ready(ctx)) Settings.setGenerator(ctx, it)
                }
                Text(generator.hint, color = C.Sub, fontSize = 12.sp)
            }
            // Processor and detail apply to the triplane models (TripoSR, Stable Fast 3D); the others run on the NPU.
            if (advanced && generator.family == com.triposr.mobile.Family.TRIPLANE) {
                // The lab app's models run only on the NPU (Stable Fast 3D's encoder is NPU graphs only), so no processor choice.
                if (!BuildConfig.LAB) Section(Modifier.enter(2), title = tr("מעבד")) {
                    BackendPicker(backend) { backend = it; Settings.setBackendChoice(ctx, it) }
                }
                Section(Modifier.enter(3), title = tr("רמת פירוט")) {
                    // Lab app: only the grids this phone's Java heap holds (DeviceProfile); all four on the S25 Ultra.
                    val grids = remember(generator) { generator.plan(ctx)?.grids }
                    QualityCards(quality, allowed = { grids == null || it.resolution in grids }) { quality = it; Settings.setQuality(ctx, it) }
                    Text("${quality.resolution}³ · ${quality.hint}", color = C.Sub, fontSize = 12.sp)
                    if (grids != null && quality.resolution !in grids) Text(tr("בטלפון הזה רמת הפירוט הגבוהה ביותר היא {0}³ (זיכרון האפליקציה).", grids.max()),
                        color = C.Amber, fontSize = 12.sp)
                }
            }
            if (advanced) Section(Modifier.enter(4)) {
                ToggleRow(tr("הסרת רקע אוטומטית"), tr("מומלץ, אלא אם התמונה כבר בלי רקע"), removeBg) {
                    removeBg = it; Settings.setRemoveBackground(ctx, it); AppState.refreshPreview(it)
                }
                ToggleRow(tr("החלקת משטח"), tr("מסיר מדרגות קטנות ושומר על הצורה"), smooth) {
                    smooth = it; Settings.setSmooth(ctx, it)
                    if (!it && goal == com.triposr.mobile.Goal.PRINT) custom()
                }
                PrintModeRow()
            }
            if (advanced) AdvancedOptions(smooth, generator, goalSteps, onCustom = { custom() })
            Spacer(Modifier.height(4.dp))
        }
        Column(Modifier.padding(horizontal = 20.dp, vertical = 14.dp)) {
            val why = startError ?: blocked ?: if (!modelReady) {
                if (generator == Generator.HUNYUAN_TURBO && com.triposr.mobile.TurboProcessor.current != Backend.NPU) tr("קודם צריך להוריד את החבילה של {0} ל-GPU ול-CPU (עוד › מודלים ומעבדים)", generator.label)
                else if (BuildConfig.LAB) tr("קודם צריך להוריד את {0} (עוד › מודלים ומעבדים)", generator.label) else tr("קודם צריך להוריד את המודל (במסך הבית)")
            } else null
            if (why != null) {
                Text(why, color = if (startError != null) C.Red else C.Amber, fontSize = 13.sp,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp), textAlign = TextAlign.Center)
            }
            // Several versions of the model, or every model, from this one photo (Variants.kt).
            VariantOptions(generator, canStart = !AppState.isRunning, canCompare = image != null && !AppState.isRunning) {
                startError = AppState.startCompare(if (BuildConfig.LAB) null else backend, quality, removeBg, smooth)
            }
            PrivacyBadge()
            GradientButton(createLabel(generator), Modifier.fillMaxWidth(), sparkles = true, enabled = canStart) { create() }
        }
    }
}

/**
 * Settings that measurably change the finish (tested on real reconstructions), hidden until
 * opened. Object ratio, grey level and mask threshold were tested too and only distorted the
 * result, so they stay at TripoSR's values.
 */
@Composable
private fun AdvancedOptions(smoothOn: Boolean, generator: Generator, goalSteps: Int? = null, onCustom: () -> Unit = {}) {
    val ctx = LocalContext.current
    // Shown under the create screen's "advanced", so already open there.
    var open by remember { mutableStateOf(true) }
    var steps by remember { mutableFloatStateOf(Settings.sgSteps(ctx).toFloat()) }
    var smartGuidance by remember { mutableStateOf(Settings.sgGuidanceInterval(ctx)) }
    var strength by remember { mutableFloatStateOf(Settings.smoothStrength(ctx).toFloat()) }
    var density by remember { mutableFloatStateOf(Settings.densityThreshold(ctx)) }
    // The goal's steps while a goal is on (CreateGoals.kt); a change here makes the settings custom.
    var turboSteps by remember(goalSteps) { mutableFloatStateOf((goalSteps ?: Settings.turboSteps(ctx)).toFloat()) }
    var fastPoints by remember { mutableStateOf(com.triposr.mobile.PointSampler.fast(ctx)) }
    var turboGuidance by remember { mutableFloatStateOf(Settings.turboGuidance(ctx)) }
    var randomSeed by remember { mutableStateOf(Settings.randomSeed(ctx)) }
    Section {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { open = !open }.padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Tune, null, tint = C.Violet, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Text(tr("הגדרות מתקדמות"), color = C.Text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, modifier = Modifier.weight(1f))
            Icon(if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, tint = C.Sub)
        }
        AnimatedVisibility(open) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(tr("עוצמת החלקה: {0}", strength.roundToInt()) + if (strength.roundToInt() == Settings.DEFAULT_SMOOTH) tr(" (ברירת מחדל)") else "",
                    color = C.Text, fontSize = 14.sp)
                Slider(strength, { strength = it }, valueRange = 1f..10f, enabled = smoothOn,
                    onValueChangeFinished = { Settings.setSmoothStrength(ctx, strength.roundToInt()) }, colors = sliderColors())
                Text(if (smoothOn) tr("גבוה מעלים את \"הטבעות\" על המשטח, שמודפסות כפסים. נמוך שומר על פרטים קטנים.")
                    else tr("מופעל רק כשהחלקת משטח דולקת."), color = C.Sub, fontSize = 12.sp)
                Spacer(Modifier.height(6.dp))
                if (generator == Generator.TRIPOSG) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for ((n, label) in listOf(Settings.DEFAULT_SG_STEPS to tr("רגיל · כ-1.5 דקות"), 25 to tr("איכות גבוהה · כ-3.5 דקות"))) {
                            val on = steps.roundToInt() == n
                            Text(label, color = if (on) Color.White else C.Sub, fontSize = 13.sp,
                                modifier = Modifier.weight(1f).clip(RoundedCornerShape(50))
                                    .background(if (on) C.Violet else C.veil(0x14))
                                    .pressable { steps = n.toFloat(); Settings.setSgSteps(ctx, n) }
                                    .padding(horizontal = 12.dp, vertical = 9.dp), textAlign = TextAlign.Center)
                        }
                    }
                    Text(tr("צעדי בנייה: {0}", steps.roundToInt()) + if (steps.roundToInt() == Settings.DEFAULT_SG_STEPS) tr(" (ברירת מחדל)") else "",
                        color = C.Text, fontSize = 14.sp)
                    Slider(steps, { steps = it.roundToInt().toFloat() }, valueRange = 10f..50f,
                        onValueChangeFinished = { Settings.setSgSteps(ctx, steps.roundToInt()) }, colors = sliderColors())
                    Text(tr("יותר צעדים: צורה נקייה יותר אבל לאט יותר. הזמן עולה בערך ביחס ישר."), color = C.Sub, fontSize = 12.sp)
                    Spacer(Modifier.height(6.dp))
                    ToggleRow(tr("הכוונה חכמה (ניסיוני)"),
                        tr("מדלג על חישוב ההשוואה בחלק מהצעדים: כ-15% מהר יותר, הצורה כמעט זהה (98–99%)."),
                        smartGuidance) { smartGuidance = it; Settings.setSgGuidanceInterval(ctx, it) }
                } else if (generator == Generator.HUNYUAN_TURBO) {
                    TurboProcessorPicker()
                    Spacer(Modifier.height(6.dp))
                    // Measured Dec 20 (hn_turbo_compare.py on the PC, timings from the S25 Ultra's log).
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for ((n, label) in listOf(Settings.DRAFT_TURBO_STEPS to tr("טיוטה מהירה"), 5 to tr("רגיל"), 10 to tr("גבוהה"), 20 to tr("מקסימלית"))) {
                            val on = turboSteps.roundToInt() == n
                            Text(label, color = if (on) Color.White else C.Sub, fontSize = 13.sp,
                                modifier = Modifier.weight(1f).clip(RoundedCornerShape(50))
                                    .background(if (on) C.Violet else C.veil(0x14))
                                    .pressable { turboSteps = n.toFloat(); Settings.setTurboSteps(ctx, n); onCustom() }
                                    .padding(horizontal = 12.dp, vertical = 9.dp), textAlign = TextAlign.Center)
                        }
                    }
                    Text(tr("צעדי בנייה: {0}", turboSteps.roundToInt()) + if (turboSteps.roundToInt() == Settings.DEFAULT_TURBO_STEPS) tr(" (ברירת מחדל)") else "",
                        color = C.Text, fontSize = 14.sp)
                    Slider(turboSteps, { turboSteps = it.roundToInt().toFloat() }, valueRange = Settings.DRAFT_TURBO_STEPS.toFloat()..20f,
                        onValueChangeFinished = { Settings.setTurboSteps(ctx, turboSteps.roundToInt()); onCustom() }, colors = sliderColors())
                    Text((if (com.triposr.mobile.TurboProcessor.current == Backend.NPU) tr("כל צעד נוסף מוסיף כחצי שנייה.") else tr("כל צעד נוסף מאריך את היצירה.")) + " " + tr("הצורה נקייה מעט יותר, והשיפור קטן מעבר ל-10 צעדים."), color = C.Sub, fontSize = 12.sp)
                    if (turboSteps.roundToInt() <= Settings.DRAFT_TURBO_STEPS) Text(tr("טיוטה מהירה: 3 צעדים, טוב לחפצים פשוטים ולבדיקה מהירה. בצורות מורכבות הפרטים גסים יותר."),
                        color = C.Amber, fontSize = 12.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(tr("חדות פרטים: {0}", "%.1f".format(java.util.Locale.US, turboGuidance)) +
                        if (turboGuidance == Settings.DEFAULT_TURBO_GUIDANCE) tr(" (ברירת מחדל)") else "", color = C.Text, fontSize = 14.sp)
                    Slider(turboGuidance, { turboGuidance = (it * 2).roundToInt() / 2f }, valueRange = 3f..8f,
                        onValueChangeFinished = { Settings.setTurboGuidance(ctx, turboGuidance) }, colors = sliderColors())
                    Text(tr("גבוה: פרטים חדים ובולטים יותר. נמוך: משטח רך וחלק יותר. לא משנה את הזמן."), color = C.Sub, fontSize = 12.sp)
                    Spacer(Modifier.height(6.dp))
                } else if (generator == Generator.SPAR3D) {
                    ToggleRow(tr("נקודות מהירות (ניסיוני)"),
                        tr("שלב הנקודות ב-12 צעדים במקום 32 (24 הרצות במקום 64): מהיר יותר בשלב הזה. כבוי עד שתשווה את התוצאות."),
                        fastPoints) { fastPoints = it; com.triposr.mobile.PointSampler.setFast(ctx, it) }
                } else if (generator == Generator.TRIPOSR) {
                    Text(tr("עובי ומילוי: %.0f").format(density) + if (density == TripoEngine.DENSITY_THRESHOLD) tr(" (ברירת מחדל)") else "",
                        color = C.Text, fontSize = 14.sp)
                    Slider(density, { density = it.roundToInt().toFloat() }, valueRange = 5f..50f,
                        onValueChangeFinished = { Settings.setDensityThreshold(ctx, density) }, colors = sliderColors())
                    Text(tr("נמוך: מודל מלא יותר וחלקים דקים עבים יותר, טוב להדפסה. גבוה: מודל רזה וחד יותר."),
                        color = C.Sub, fontSize = 12.sp)
                }
                if (generator == Generator.HUNYUAN_TURBO || generator == Generator.HUNYUAN_MINI) {
                    ToggleRow(tr("תוצאה אחרת בכל יצירה"),
                        tr("כבוי: אותה תמונה נותנת תמיד אותה צורה. דולק: כל יצירה מתחילה ממקום אחר ונותנת צורה קצת שונה, טוב לנסות שוב כשהתוצאה לא יצאה טוב."),
                        randomSeed) { randomSeed = it; Settings.setRandomSeed(ctx, it) }
                }
                SoftButton(tr("אפס לברירת מחדל"), Modifier.fillMaxWidth()) {
                    Settings.resetAdvanced(ctx)
                    strength = Settings.DEFAULT_SMOOTH.toFloat(); density = TripoEngine.DENSITY_THRESHOLD
                    steps = Settings.DEFAULT_SG_STEPS.toFloat()
                    turboSteps = Settings.DEFAULT_TURBO_STEPS.toFloat(); turboGuidance = Settings.DEFAULT_TURBO_GUIDANCE; randomSeed = false
                    if (goalSteps != null) turboSteps = goalSteps.toFloat()
                    fastPoints = false; com.triposr.mobile.PointSampler.setFast(ctx, false)
                }
            }
        }
    }
}

/** A non-blocking warning about the chosen image. */
@Composable
fun IssueCard(issue: ImageIssue) {
    // Stands out: a problem with the photo is the main reason a model comes out poor.
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(C.Amber.copy(alpha = 0.14f))
        .border(1.dp, C.Amber.copy(alpha = 0.6f), RoundedCornerShape(18.dp)).padding(14.dp), verticalAlignment = Alignment.Top) {
        Icon(Icons.Rounded.Warning, null, tint = C.Amber, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(issue.title, color = C.Amber, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Text(issue.detail, color = C.Sub, fontSize = 12.sp)
        }
    }
}

@Composable
private fun SourceItem(icon: ImageVector, label: String, onClick: () -> Unit) {
    DropdownMenuItem({ Text(label, color = C.Text, fontSize = 15.sp) }, onClick,
        leadingIcon = { Icon(icon, null, tint = C.Violet) })
}

@Composable
fun ProcessingScreen() {
    val ctx = LocalContext.current
    val job = AppState.job
    if (job == null) {
        // Only while this is still the screen on show (see AppState.processingWithoutJob).
        LaunchedEffect(Unit) { AppState.processingWithoutJob() }
        return
    }
    val img = AppState.framed ?: AppState.input
    val animate = LocalAnimations.current
    val scan = if (animate && job.error == null) rememberInfiniteTransition(label = "scan")
        .animateFloat(0f, 1f, infiniteRepeatable(tween(1800, easing = LinearEasing), RepeatMode.Reverse), label = "s").value else 0.5f

    Column(Modifier.fillMaxSize()) {
        TopBar(if (job.error != null) tr("משהו השתבש") else tr("יוצר את המודל שלך"), onBack = { AppState.back() })
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(18.dp)) {
            ProgressRing(if (job.error != null) 0f else job.overall, Modifier.size(250.dp).enter(0), stroke = 9.dp) {
                Box(Modifier.size(186.dp).clip(CircleShape).background(C.Sink), contentAlignment = Alignment.TopCenter) {
                    if (img != null) Image(img.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    if (job.error == null) Box(Modifier.fillMaxWidth().height(3.dp).offset(y = (186 * scan).dp)
                        .background(Brush.horizontalGradient(listOf(Color.Transparent, C.Violet, C.Orange, Color.Transparent))))
                }
            }

            if (job.error != null) {
                // The reason in plain words, with a button that does what it says (Failures).
                FailurePanel(job)
                if (!BuildConfig.LAB && job.backend != Backend.CPU) {
                    val next = Backend.entries[job.backend.ordinal + 1]
                    SoftButton(tr("נסה שוב עם {0}", next.short), Modifier.fillMaxWidth()) {
                        Settings.setBackendChoice(ctx, next)
                        AppState.back()
                        AppState.start(next, Settings.quality(ctx), Settings.removeBackground(ctx), Settings.smooth(ctx))
                    }
                }
            } else {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.enter(1)) {
                    GradientText("${(job.overall * 100).toInt()}%", 46.sp, brush = C.Primary)
                    Text(job.status, color = C.Text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
                    job.batch?.let { BatchLine(it) }
                    Spacer(Modifier.height(6.dp))
                    val sec = if (LocalAnimations.current) rememberElapsed(job.startedAt) else 0L
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Chip(tr("רץ על {0}", job.backend.label), C.Violet)
                        Chip("%d:%02d".format(sec / 60, sec % 60), C.Sub)
                    }
                    ProcessingEta(job)
                    job.note?.let { Text(it, color = C.Amber, fontSize = 13.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp)) }
                }
            }

            Section(Modifier.enter(2)) {
                for (s in job.plan) {
                    val st = when {
                        job.done || s.ordinal < job.stage.ordinal -> StepState.DONE
                        s == job.stage && job.error == null -> StepState.ACTIVE
                        else -> StepState.PENDING
                    }
                    StepRow(job.label(s), st, if (st == StepState.ACTIVE && s.ordinal >= Stage.DENOISE.ordinal)
                        "${(job.stageProgress * 100).toInt()}%" else null)
                }
            }
            if (job.error == null) Text(tr("אפשר לצאת מהאפליקציה: העבודה ממשיכה ברקע ותקבל התראה כשהמודל מוכן."),
                color = C.Faint, fontSize = 13.sp, textAlign = TextAlign.Center)
        }
        Box(Modifier.padding(horizontal = 20.dp, vertical = 14.dp)) {
            if (job.error == null) SoftButton(tr("ביטול"), Modifier.fillMaxWidth()) { AppState.cancel() }
            else SoftButton(tr("חזרה"), Modifier.fillMaxWidth()) { AppState.leaveFailed() }
        }
    }
}

object ProbeUi {
    var running by mutableStateOf(false)
    var status by mutableStateOf("")
    var tick by mutableIntStateOf(0)
}

/** Runs the device test once in the background (after the model is downloaded). */
fun startProbe(ctx: android.content.Context) {
    if (ProbeUi.running || AppState.isRunning || !ModelStore.isReady(ctx)) return
    ProbeUi.running = true
    AppState.scope.launch {
        runCatching { Capabilities.probe(ctx) { ProbeUi.status = it } }
            .onFailure { CrashLog.error("device test", it) }
        ProbeUi.running = false
        ProbeUi.tick++
    }
}

@Composable
fun BackendPicker(choice: Backend?, onChoice: (Backend?) -> Unit) {
    val ctx = LocalContext.current
    val results = remember(ProbeUi.tick, ProbeUi.running) { Capabilities.results(ctx) }
    val options = listOf<Backend?>(null) + Backend.entries
    ChoiceCards(options, choice, { it?.short ?: tr("אוטומטי") }, onChoice, columns = 4,
        subtitle = { b -> if (b == null) tr("המהיר") else results[b]?.support?.label ?: tr("לא נבדק") },
        icon = { b -> when (b) { null -> Icons.Rounded.AutoAwesome; Backend.NPU -> Icons.Rounded.Bolt
            Backend.GPU -> Icons.Rounded.ViewInAr; Backend.CPU -> Icons.Rounded.Memory } },
        disabled = { it != null && results[it]?.support in listOf(Support.UNSUPPORTED, Support.FAILED, Support.CRASHED) })
    if (choice == null) {
        Text(if (Capabilities.probed(ctx)) tr("ייבחר אוטומטית: {0}, המהיר שעבד בבדיקה", Capabilities.best(ctx).label)
            else tr("בפעם הראשונה האפליקציה תבדוק אילו מעבדים עובדים ותבחר את המהיר"), color = C.Sub, fontSize = 12.sp)
    }
    if (ProbeUi.running) Text(ProbeUi.status.ifEmpty { tr("בודק את המעבדים…") }, color = C.Violet, fontSize = 12.sp)
    if (choice != null && results[choice]?.support != Support.OK && results[choice]?.support != Support.UNKNOWN) {
        Text(tr("{0} לא עובד בטלפון הזה, היצירה עלולה להיכשל. מומלץ אוטומטי.", choice.short), color = C.Amber, fontSize = 12.sp)
    }
}

/**
 * Offers the NPU pack (models pre-compiled for this phone's Snapdragon) in Settings once the main
 * model is installed. Shows nothing on chips without a pack or when the pack isn't published.
 */
@Composable
fun NpuPackCard(status: ModelStore.Status) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    if (com.triposr.mobile.NpuPack.packChip("triposr") == null) return
    var size by remember { mutableStateOf<Long?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        size = runCatching { ModelStore.availableSize(ModelStore.NPU) }.getOrNull()
    }
    when (status) {
        ModelStore.Status.Ready -> Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.CheckCircle, null, tint = C.Green, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(tr("חבילת NPU מותקנת · {0} MB", ModelStore.sizeOnDisk(ctx, ModelStore.NPU) shr 20), color = C.Green)
        }
        is ModelStore.Status.Downloading -> Section {
            val pct = status.done.toFloat() / status.total
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("מוריד חבילת NPU"), color = C.Text, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                GradientText("${(pct * 100).toInt()}%", 20.sp, brush = C.Primary)
            }
            GlowBar(pct, Modifier.fillMaxWidth(), C.Primary)
            WifiWait(status, ModelStore.NPU)
            SoftButton(tr("בטל"), Modifier.fillMaxWidth()) { ModelStore.cancel(ctx, ModelStore.NPU) }
        }
        else -> {
            val s = size
            if (s == null) return
            Section {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconTile(Icons.Rounded.Memory, 44.dp, C.Primary)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(tr("האצה עם ה-NPU"), color = C.Text, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        Text(tr("מודל שהוכן מראש לשבב של הטלפון · {0} MB", s shr 20), color = C.Sub, fontSize = 12.sp)
                    }
                }
                if (status is ModelStore.Status.Failed) Text(status.message, color = C.Red, fontSize = 13.sp)
                GradientButton(tr("הורד חבילת NPU"), Modifier.fillMaxWidth(), icon = Icons.Rounded.CloudDownload) {
                    error = null
                    scope.launch {
                        runCatching { ModelStore.startDownload(ctx, ModelStore.NPU) }
                            .onFailure { CrashLog.error("NPU pack download", it); error = it.message }
                    }
                }
                error?.let { Text(it, color = C.Red, fontSize = 13.sp) }
            }
        }
    }
}

/** Detail level as cards with a speed hint. */
@Composable
fun QualityCards(selected: Quality, allowed: (Quality) -> Boolean = { true }, onSelect: (Quality) -> Unit) {
    ChoiceCards(Quality.entries.toList(), selected, { it.label }, { if (allowed(it)) onSelect(it) }, columns = 4,
        subtitle = { "${it.resolution}³" }, disabled = { !allowed(it) },
        icon = { when (it) { Quality.LOW -> Icons.Rounded.Bolt; Quality.MEDIUM -> Icons.Rounded.Tune
            Quality.HIGH -> Icons.Rounded.AutoAwesome; Quality.MAX -> Icons.Rounded.Star } })
}

/** Seconds since [start], ticking every second. */
@Composable
fun rememberElapsed(start: Long): Long {
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(start) { while (true) { now = System.currentTimeMillis(); delay(1000) } }
    return (now - start) / 1000
}
