package com.triposr.mobile.ui

import com.triposr.mobile.tr
import com.triposr.mobile.APP_NAME
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddPhotoAlternate
import androidx.compose.material.icons.rounded.Approval
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Cookie
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.Kitchen
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.FilterFrames
import androidx.compose.material.icons.rounded.Cake
import androidx.compose.material.icons.rounded.Diamond
import androidx.compose.material.icons.rounded.Signpost
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.MilitaryTech
import androidx.compose.material.icons.rounded.LocalFlorist
import androidx.compose.material.icons.rounded.Nightlight
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material.icons.rounded.Pets
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Terrain
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.triposr.mobile.AppState
import com.triposr.mobile.Backend
import com.triposr.mobile.Capabilities
import com.triposr.mobile.Creations
import com.triposr.mobile.Extras
import com.triposr.mobile.Generator
import com.triposr.mobile.ModelStore
import com.triposr.mobile.DeviceTier.Tier
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CloudDownload
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import com.triposr.mobile.CrashLog
import com.triposr.mobile.Screen
import com.triposr.mobile.Settings
import com.triposr.mobile.Support

fun Creations.Kind.icon(): ImageVector = when (this) {
    Creations.Kind.LITHOPHANE -> Icons.Rounded.Lightbulb
    Creations.Kind.RELIEF -> Icons.Rounded.Terrain
    Creations.Kind.QR -> Icons.Rounded.QrCode2
    Creations.Kind.NAME -> Icons.Rounded.Key
    Creations.Kind.COOKIE -> Icons.Rounded.Cookie
    Creations.Kind.STAMP -> Icons.Rounded.Approval
    Creations.Kind.MOLD -> Icons.Rounded.Science
    Creations.Kind.STENCIL -> Icons.Rounded.ContentCut
    Creations.Kind.MAGNET -> Icons.Rounded.Kitchen
    Creations.Kind.STAND -> Icons.Rounded.PhoneAndroid
    Creations.Kind.FRAME -> Icons.Rounded.FilterFrames
    Creations.Kind.TOPPER -> Icons.Rounded.Cake
    Creations.Kind.PENDANT -> Icons.Rounded.Diamond
    Creations.Kind.SIGN -> Icons.Rounded.Signpost
    Creations.Kind.BOOKMARK -> Icons.Rounded.Bookmark
    Creations.Kind.MEDAL -> Icons.Rounded.MilitaryTech
    Creations.Kind.PLANTER -> Icons.Rounded.LocalFlorist
    Creations.Kind.NIGHT -> Icons.Rounded.Nightlight
    Creations.Kind.PUZZLE -> Icons.Rounded.Extension
    Creations.Kind.SEAL -> Icons.Rounded.Verified
    Creations.Kind.PETTAG -> Icons.Rounded.Pets
    Creations.Kind.BOX -> Icons.Rounded.Inventory2
}

fun Creations.Kind.blurb(): String = when (this) {
    Creations.Kind.LITHOPHANE -> tr("תמונה שנגלית באור")
    Creations.Kind.RELIEF -> tr("תמונה בולטת בצבע")
    Creations.Kind.QR -> tr("קישור, Wi‑Fi, וואטסאפ")
    Creations.Kind.NAME -> tr("שם עם חור לטבעת")
    Creations.Kind.COOKIE -> tr("מציור או מתמונה")
    Creations.Kind.STAMP -> tr("לבצק, חימר ושעווה")
    Creations.Kind.MOLD -> tr("לנרות, סבון, גבס וסיליקון")
    Creations.Kind.STENCIL -> tr("לריסוס ולקישוט")
    Creations.Kind.MAGNET -> tr("למקרר, מתמונה")
    Creations.Kind.STAND -> tr("עם שם")
    Creations.Kind.FRAME -> tr("עם כיתוב")
    Creations.Kind.TOPPER -> tr("שם או צורה")
    Creations.Kind.PENDANT -> tr("או זוג עגילים")
    Creations.Kind.SIGN -> tr("לדלת או לחדר")
    Creations.Kind.BOOKMARK -> tr("עם שם")
    Creations.Kind.MEDAL -> tr("פנים כתבליט")
    Creations.Kind.PLANTER -> tr("תבליט מסביב")
    Creations.Kind.NIGHT -> tr("ליתופן עם בסיס")
    Creations.Kind.PUZZLE -> tr("מתמונה")
    Creations.Kind.SEAL -> tr("למכתבים")
    Creations.Kind.PETTAG -> tr("שם וטלפון")
    Creations.Kind.BOX -> tr("שם על המכסה")
}

/**
 * Bottom sheet opened by the + button: the big "photo to 3D" action on top, then every
 * printable template as a tile. Drawn inside the app's own layout (not a popup window) so it
 * slides over the bottom bar and shows up in screenshot tests.
 */
@Composable
fun CreateMenu() {
    val open = AppState.createMenu
    AnimatedVisibility(open, enter = fadeIn(tween(200)), exit = fadeOut(tween(200))) {
        Box(Modifier.fillMaxSize().background(Color(0x99050314))
            .clickable(remember { MutableInteractionSource() }, indication = null) { AppState.createMenu = false })
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        AnimatedVisibility(open, enter = slideInVertically(tween(320)) { it } + fadeIn(tween(200)),
            exit = slideOutVertically(tween(220)) { it } + fadeOut(tween(160))) {
            CreateMenuContent()
        }
    }
}

@Composable
fun CreateMenuContent() {
    val shape = RoundedCornerShape(topStart = 30.dp, topEnd = 30.dp)
    Column(
        Modifier.fillMaxWidth().clip(shape)
            .background(Brush.verticalGradient(listOf(C.SheetTop, C.SheetBottom)))
            .border(1.dp, C.GlassEdge, shape)
            .clickable(remember { MutableInteractionSource() }, indication = null) {}
            .statusBarsPadding()
            .navigationBarsPadding()
            // The list of products is longer than the screen: the sheet scrolls.
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(Modifier.align(Alignment.CenterHorizontally).size(width = 40.dp, height = 4.dp).clip(CircleShape)
            .background(C.veil(0x40)))
        Text(tr("מה ניצור היום?"), color = C.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(C.Primary)
                .pressable { AppState.createMenu = false; AppState.startNew() }.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(48.dp).clip(RoundedCornerShape(15.dp)).background(Color(0x33FFFFFF)),
                contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.ViewInAr, null, tint = Color.White, modifier = Modifier.size(28.dp))
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(tr("תמונה לתלת־ממד"), color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Text(tr("מודל מלא מכל זווית, מתמונה אחת"), color = Color(0xE6FFFFFF), fontSize = 12.sp)
            }
            Icon(Icons.Rounded.AddPhotoAlternate, null, tint = Color.White)
        }
        Text(tr("יצירות להדפסה"), color = C.Sub, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        for (row in Creations.Kind.entries.chunked(3)) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (k in row) Column(
                    Modifier.weight(1f).glass(RoundedCornerShape(20.dp)).pressable { AppState.openExtra(k) }
                        .padding(vertical = 14.dp, horizontal = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    IconTile(k.icon(), 40.dp, if (k.ordinal % 2 == 0) C.Accent else C.Primary)
                    Spacer(Modifier.height(8.dp))
                    Text(k.label, color = C.Text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    Text(k.blurb(), color = C.Faint, fontSize = 10.sp, maxLines = 1)
                }
            }
        }
        Spacer(Modifier.height(4.dp))
    }
}

/** Everything about the AI models in one place: what is installed, what can be added, storage. */
@Composable
fun ModelsScreen() {
    val ctx = LocalContext.current
    val status = rememberModelStatus()
    val npu = rememberModelStatus(ModelStore.NPU)
    val sg = rememberModelStatus(ModelStore.TRIPOSG)
    var confirmDelete by remember { mutableStateOf(false) }
    var crashTick by remember { mutableIntStateOf(0) }
    val packs = (if (com.triposr.mobile.BuildConfig.LAB) listOf(ModelStore.HUNYUAN_MINI, ModelStore.HUNYUAN_TURBO, ModelStore.HUNYUAN_TURBO_ANY, ModelStore.SF3D, ModelStore.SPAR3D)
        else listOf(ModelStore.MAIN, ModelStore.NPU, ModelStore.TRIPOSG, ModelStore.HUNYUAN_MINI, ModelStore.HUNYUAN_TURBO, ModelStore.HUNYUAN_TURBO_ANY, ModelStore.SF3D, ModelStore.SPAR3D)) + Extras.all.map { it.pack }
    val usedMb = remember(status, npu, sg) { packs.sumOf { runCatching { ModelStore.sizeOnDisk(ctx, it) }.getOrDefault(0L) } shr 20 }

    Column(Modifier.fillMaxSize()) {
        TopBar(tr("מודלים ומעבדים"), onBack = if (AppState.backStack.size > 1) ({ AppState.back() }) else null)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(Modifier.fillMaxWidth().glass().padding(16.dp).enter(0), verticalAlignment = Alignment.CenterVertically) {
                IconTile(Icons.Rounded.Storage, 44.dp, C.Primary)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(tr("נפח בשימוש"), color = C.Sub, fontSize = 12.sp)
                    GradientText(if (usedMb >= 1024) "%.1f GB".format(usedMb / 1024f) else "${usedMb} MB", 24.sp)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(tr("{0} מותקנים", packs.count { ModelStore.isReady(ctx, it) }), color = C.Text, fontSize = 13.sp)
                    Text(tr("הכל עובד בלי אינטרנט"), color = C.Faint, fontSize = 11.sp)
                }
            }

            // The lab app has only the competing models: no TripoSR advice, sections or processor test.
            val lab = com.triposr.mobile.BuildConfig.LAB
            if (!lab) {
                val advice = remember { com.triposr.mobile.DeviceTier.advice(ctx) }
                RecommendCard(advice, Modifier.tourTarget("models_rec").enter(0))
            }

            // Every model this phone can run: installed or not, its size, and the one "create" uses.
            EnginePickerSection(Modifier.then(if (lab) Modifier.tourTarget("models_rec") else Modifier).enter(1))

            if (!lab) Section(Modifier.enter(2), title = tr("TripoSR · המודל הראשי")) {
                Text(tr("תמונה לתלת־ממד עם צבעים. עובד על כל טלפון."), color = C.Sub, fontSize = 12.sp)
                ModelCard(status, compact = false)
                if (status is ModelStore.Status.Ready) NpuPackCard(npu)
                if (status is ModelStore.Status.Ready && !AppState.isRunning) SoftButton(tr("מחק · {0} MB", ModelStore.sizeOnDisk(ctx) shr 20),
                    Modifier.fillMaxWidth(), Icons.Rounded.Delete, color = C.Red) { confirmDelete = true }
            }
            if (!lab) ModelPacksSection()
            ExtrasSection()

            Section(Modifier.enter(3), title = tr("המעבדים בטלפון")) {
                Text("${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} · ${android.os.Build.SOC_MODEL}" +
                    if (Capabilities.isSnapdragon()) " (Snapdragon)" else tr(" (לא Snapdragon — רק CPU)"), color = C.Text, fontSize = 13.sp)
                // The processor test runs TripoSR's graphs, which the lab app doesn't have.
                val results = remember(ProbeUi.tick, crashTick) { if (lab) emptyMap() else Capabilities.results(ctx) }
                if (lab) Text(tr("כל מודל בודק בעצמו אם ה־NPU זמין כשהוא רץ, והמעבד שרץ בפועל נרשם בדוח."), color = C.Sub, fontSize = 12.sp)
                for (r in results.values) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(when (r.support) {
                            Support.OK -> C.Green; Support.UNKNOWN -> C.Faint; else -> C.Orange
                        }))
                        Spacer(Modifier.width(10.dp))
                        Text(r.backend.label, color = C.Text, fontSize = 14.sp, modifier = Modifier.weight(1f))
                        Chip(r.support.label + if (r.ms > 0) " · %.0f ms".format(r.ms) else "",
                            if (r.support == Support.OK) C.Green else if (r.support == Support.UNKNOWN) C.Sub else C.Orange)
                    }
                    if (r.detail.isNotEmpty() && r.support != Support.OK) Text(r.detail.take(160), color = C.Sub, fontSize = 11.sp)
                }
                if (ProbeUi.running) Text(ProbeUi.status, color = C.Violet, fontSize = 12.sp)
                if (!lab) SoftButton(if (ProbeUi.running) tr("בודק…") else tr("בדוק שוב את המעבדים"), Modifier.fillMaxWidth(), Icons.Rounded.Bolt,
                    enabled = !ProbeUi.running && status is ModelStore.Status.Ready) {
                    Backend.entries.forEach { AppState.clearCrashed(it) }
                    com.triposr.mobile.GpuRuntime.forget(ctx); com.triposr.mobile.TurboProcessor.refresh(ctx)
                    crashTick++
                    startProbe(ctx)
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false }, containerColor = C.CardHigh,
        title = { Text(tr("למחוק את המודל?"), color = C.Text) },
        text = { Text(tr("תצטרך להוריד אותו שוב (1.7GB) כדי ליצור מודלים חדשים. הפרויקטים השמורים נשארים."), color = C.Sub) },
        confirmButton = { TextButton({ AppState.resetEngine(); ModelStore.delete(ctx); Capabilities.reset(ctx); confirmDelete = false }) { Text(tr("מחק"), color = C.Red) } },
        dismissButton = { TextButton({ confirmDelete = false }) { Text(tr("ביטול"), color = C.Sub) } },
    )
}

@Composable
fun GeneratorCards(options: List<Generator>, selected: Generator, disabled: (Generator) -> Boolean = { false }, onSelect: (Generator) -> Unit) {
    val ctx = LocalContext.current
    // Lab app: a dimmed card says in short why (the full sentence is above the create button).
    val notHere = remember(options) { options.filter { com.triposr.mobile.BuildConfig.LAB && it.unavailableReason(ctx) != null }.toSet() }
    ChoiceCards(options, selected, { it.label }, onSelect, disabled = disabled,
        subtitle = { if (it in notHere) tr("לא נתמך בטלפון הזה") else if (disabled(it)) tr("צריך להוריד") else when (it) {
            Generator.TRIPOSR -> tr("מהיר, עם צבעים")
            Generator.TRIPOSG -> tr("צורה חדה ומדויקת, עם צבע")
            Generator.HUNYUAN_MINI -> tr("צורה מדויקת, מודל קטן")
            Generator.HUNYUAN_TURBO -> tr("צורה מדויקת ב-5 צעדים")
            Generator.SF3D -> tr("מהיר, עם צבעים")
            Generator.SPAR3D -> tr("גם הצד האחורי, עם צבעים")
        } },
        icon = { if (it.family == com.triposr.mobile.Family.TRIPLANE) Icons.Rounded.Bolt else Icons.Rounded.ViewInAr },
        badge = {
            when {
                // Clayra: what each model is good at, in the same badge.
                com.triposr.mobile.BuildConfig.LAB && it == Generator.HUNYUAN_MINI -> tr("איכות גבוהה")
                com.triposr.mobile.BuildConfig.LAB && it == Generator.HUNYUAN_TURBO -> tr("טורבו")
                com.triposr.mobile.BuildConfig.LAB && it == Generator.SF3D -> tr("מהיר")
                com.triposr.mobile.BuildConfig.LAB && it == Generator.SPAR3D -> tr("חדש")
                it == Generator.TRIPOSG -> tr("מומלץ")
                it.experimental -> tr("ניסיוני")
                else -> null
            }
        })
}

private val legalFiles get() = if (com.triposr.mobile.I18n.english)
    listOf("legal/terms_en.txt", "legal/privacy_en.txt", "third_party_licenses.txt")
else listOf("legal/terms_he.txt", "legal/privacy_he.txt", "third_party_licenses.txt")

/** Terms of use, privacy policy and open-source licenses, as tabs. */
@Composable
fun LegalScreen() {
    val ctx = LocalContext.current
    var tab by remember { mutableIntStateOf(AppState.legalTab) }
    val text = remember(tab) {
        fun read(name: String) = runCatching { ctx.assets.open(name).bufferedReader().readText() }.getOrDefault("")
            .let { if (name.startsWith("legal/")) it.replace("Sculpzy", APP_NAME) else it }
        // The QNN runtime's third-party notices go with it (Qualcomm's redistribution terms).
        read(legalFiles[tab]) + if (tab == 2) "\n\n==== Qualcomm AI Engine Direct (QNN) notices ====\n\n" + read("qnn_NOTICE.txt") else ""
    }
    Column(Modifier.fillMaxSize()) {
        TopBar(tr("משפטי"), onBack = { AppState.back() })
        Box(Modifier.padding(horizontal = 20.dp)) {
            Segmented(listOf(0, 1, 2), tab, { listOf(tr("תנאי שימוש"), tr("פרטיות"), tr("רישיונות"))[it] }, { tab = it })
        }
        Spacer(Modifier.height(12.dp))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            if (tab == 2) CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Text(text, color = C.Sub, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
                    modifier = Modifier.fillMaxWidth().glass().padding(14.dp))
            } else LegalText(text)
            Spacer(Modifier.height(16.dp))
        }
    }
}

/** Plain-text legal document: first line is the title, numbered lines are headings. */
@Composable
private fun LegalText(text: String) {
    val lines = text.lines()
    Column(Modifier.fillMaxWidth().glass().padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        lines.forEachIndexed { i, line ->
            when {
                i == 0 -> GradientText(line, 22.sp)
                line.isBlank() -> Spacer(Modifier.height(4.dp))
                line.first().isDigit() -> Text(line, color = C.Text, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 6.dp))
                line.startsWith("- ") -> Row {
                    Text("•", color = C.Violet, fontSize = 14.sp, modifier = Modifier.width(14.dp))
                    Text(line.removePrefix("- "), color = C.Sub, fontSize = 14.sp, lineHeight = 21.sp)
                }
                else -> Text(line, color = C.Sub, fontSize = 14.sp, lineHeight = 21.sp)
            }
        }
    }
}

/** Shown once, before the first use: short summary of the terms with links to the full text. */
@Composable
fun TermsDialog(onAccept: () -> Unit) {
    AlertDialog(
        onDismissRequest = {}, containerColor = C.CardHigh,
        icon = { Icon(Icons.Rounded.CheckCircle, null, tint = C.Violet) },
        title = { Text(tr("לפני שמתחילים"), color = C.Text, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (line in listOf(
                    tr("התמונות שלך לא יוצאות מהטלפון: הכל מעובד במכשיר."),
                    tr("אתה אחראי למה שאתה יוצר. דמויות, לוגואים ומותגים (למשל של דיסני) שייכים לבעליהם: אל תמכור הדפסות שלהם בלי רשות."),
                    tr("המודלים נוצרים בבינה מלאכותית ועלולים להיות לא מדויקים. בדוק לפני הדפסה."),
                ) + (if (com.triposr.mobile.BuildConfig.LAB) listOf(
                    tr("המודלים של Tencent ו-Stability AI כפופים לרישיונות ולכללי השימוש שלהם (סעיף 6 בתנאי השימוש). Hunyuan3D-2mini לא מורשה באיחוד האירופי, בבריטניה ובדרום קוריאה."),
                ) else emptyList())) Row {
                    Text("•", color = C.Violet, modifier = Modifier.width(14.dp))
                    Text(line, color = C.Sub, fontSize = 14.sp)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(tr("תנאי שימוש"), color = C.Violet, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clickable { AppState.openLegal(0) })
                    Text(tr("מדיניות פרטיות"), color = C.Violet, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clickable { AppState.openLegal(1) })
                }
            }
        },
        confirmButton = { TextButton(onAccept) { Text(tr("מסכים, בוא נתחיל"), color = C.Violet, fontWeight = FontWeight.Bold) } },
    )
}

/** Shown over everything when the public config switched this build off; it cannot be dismissed. */
@Composable
fun RetiredScreen(r: com.triposr.mobile.RemoteConfig.Retired) {
    val ctx = LocalContext.current
    AlertDialog(
        onDismissRequest = {}, containerColor = C.CardHigh,
        icon = { Icon(Icons.Rounded.Bolt, null, tint = C.Violet) },
        title = { Text(tr("צריך לעדכן"), color = C.Text, fontWeight = FontWeight.Bold) },
        text = { Text(r.message, color = C.Sub, fontSize = 14.sp) },
        confirmButton = {
            if (r.url.isNotBlank()) TextButton({
                runCatching { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(r.url))) }
            }) { Text(tr("להתקנה"), color = C.Violet, fontWeight = FontWeight.Bold) }
        },
    )
}

/** True when this screen shows the bottom navigation bar. */
val Screen.isRoot: Boolean get() = this in listOf(Screen.Home, Screen.Make, Screen.Projects, Screen.More)

/** "Waiting for Wi-Fi", with a way to use mobile data instead, under a download in progress. */
@Composable
fun WifiWait(status: ModelStore.Status, pack: com.triposr.mobile.Pack) {
    if (status !is ModelStore.Status.Downloading || !status.waitingForWifi) return
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(C.veil(0x12)).padding(10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(tr("ממתין לוויי־פיי. ההורדה תתחיל לבד כשתתחבר."), color = C.Sub, fontSize = 12.sp, modifier = Modifier.weight(1f))
        Text(tr("בנתונים סלולריים"), color = C.Violet, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.clip(RoundedCornerShape(10.dp)).pressable {
                scope.launch { runCatching { ModelStore.startDownload(ctx, pack, mobile = true) }.onFailure { CrashLog.error("model download", it) } }
            }.padding(6.dp))
    }
}

/**
 * Which model to download on this phone, with the download buttons: the strong model on a strong
 * phone, the fast one on a basic phone, the choice left open in between. Shown on top of the
 * models screen, and lit by the tour's last step.
 */
@Composable
fun RecommendCard(advice: com.triposr.mobile.DeviceTier.Advice, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    val (label, color) = when (advice.tier) {
        Tier.STRONG -> tr("טלפון חזק") to C.Green
        Tier.MEDIUM -> tr("טלפון בינוני") to C.Violet
        Tier.WEAK -> tr("טלפון בסיסי") to C.Orange
    }
    val text = when {
        advice.tier == Tier.STRONG -> tr("הטלפון שלך חזק מספיק למודל המדויק. מומלץ בחום להוריד את TripoSG. רוצה גם את המודל המהיר? אפשר להוסיף אותו.")
        advice.tier == Tier.MEDIUM && advice.sgPossible -> tr("שני המודלים יעבדו אצלך. TripoSG מדויק יותר אבל כבד יותר, TripoSR מהיר וקל יותר. הבחירה שלך.")
        advice.tier == Tier.MEDIUM -> tr("אצלך עובד המודל המהיר TripoSR. הוא בונה דגם עם צבעים מכל תמונה.")
        advice.sgPossible -> tr("מומלץ המודל המהיר TripoSR, הוא קל יותר לטלפון שלך. TripoSG זמין, אבל כבד בשביל הטלפון הזה, אז פחות מומלץ.")
        else -> tr("מומלץ המודל המהיר TripoSR. הוא הכי קל ועובד על כל טלפון.")
    }
    class Option(val pack: com.triposr.mobile.Pack, val name: String, val size: String, val tag: String?)
    val sg = Option(ModelStore.TRIPOSG, tr("TripoSG · מדויק"), tr("כ־2.7GB"),
        when (advice.tier) { Tier.STRONG -> tr("מומלץ"); Tier.WEAK -> tr("פחות מומלץ"); else -> null })
    val sr = Option(ModelStore.MAIN, tr("TripoSR · מהיר"), tr("כ־1.7GB"), if (advice.tier == Tier.STRONG) null else if (advice.sgPossible && advice.tier == Tier.MEDIUM) null else tr("מומלץ"))
    val options = when {
        !advice.sgPossible -> listOf(sr)
        advice.tier == Tier.STRONG -> listOf(sg, sr)
        else -> listOf(sr, sg)
    }
    Column(modifier.fillMaxWidth().glass(RoundedCornerShape(24.dp)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconTile(Icons.Rounded.AutoAwesome, 40.dp, C.Accent)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(tr("מומלץ לטלפון שלך"), color = C.Text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Text(android.os.Build.MODEL, color = C.Faint, fontSize = 12.sp)
            }
            Chip(label, color)
        }
        Text(text, color = C.Sub, fontSize = 13.sp, lineHeight = 19.sp)
        for ((i, o) in options.withIndex()) {
            val status = rememberModelStatus(o.pack)
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(C.veil(0x10)).padding(10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(o.name, color = C.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        o.tag?.let { Text(it, color = if (it == tr("מומלץ")) C.Green else C.Faint, fontSize = 11.sp, fontWeight = FontWeight.SemiBold) }
                    }
                    Text(o.size, color = C.Faint, fontSize = 11.sp)
                }
                when (status) {
                    ModelStore.Status.Ready -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.CheckCircle, null, tint = C.Green, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(tr("מותקן"), color = C.Green, fontSize = 13.sp)
                    }
                    is ModelStore.Status.Downloading -> Text(if (status.waitingForWifi) tr("ממתין לוויי־פיי") else tr("מוריד {0}%", status.done * 100 / status.total.coerceAtLeast(1)), color = C.Violet, fontSize = 13.sp)
                    else -> {
                        val start = {
                            error = null
                            scope.launch {
                                runCatching { ModelStore.startDownload(ctx, o.pack) }
                                    .onFailure { CrashLog.error("model download", it); error = if (it is ModelStore.UserError) it.message else tr("לא הצלחתי להתחיל הורדה: {0}", it.message) }
                            }
                            Unit
                        }
                        val main = o.tag == tr("מומלץ") || (i == 0 && o.tag == null)
                        if (main) GradientButton(tr("הורד"), Modifier.width(110.dp), Icons.Rounded.CloudDownload, onClick = start)
                        else SoftButton(tr("הורד"), Modifier.width(110.dp), Icons.Rounded.CloudDownload, onClick = start)
                    }
                }
            }
        }
        for (o in options) WifiWait(rememberModelStatus(o.pack), o.pack)
        if (!advice.sgPossible) Text(
            if (advice.sgBlockedByRegion) tr("המודל המדויק (TripoSG) עוד לא זמין באזור שלך.")
            else tr("המודל המדויק (TripoSG) בנוי לשבב Snapdragon 8 Elite, ולכן לא זמין בטלפון הזה."),
            color = C.Faint, fontSize = 12.sp)
        Text(tr("ההורדה ממשיכה גם אם יוצאים מהאפליקציה. עדיף בוויי־פיי."), color = C.Faint, fontSize = 12.sp)
        error?.let { Text(it, color = C.Red, fontSize = 13.sp) }
    }
}
