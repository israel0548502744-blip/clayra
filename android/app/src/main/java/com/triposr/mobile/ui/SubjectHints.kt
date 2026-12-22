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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.triposr.mobile.AppState
import com.triposr.mobile.ImageIssue
import com.triposr.mobile.Preview
import com.triposr.mobile.Screen
import com.triposr.mobile.tr

/**
 * What the Create screen says about the chosen image: the automatic object pick as a question
 * (one tap to create, or tap another object), warnings, and gentle tips.
 */
@Composable
fun PreviewNotes(preview: Preview, tapAvailable: Boolean, tapMode: Boolean, canStart: Boolean, onCreate: () -> Unit, onTapOther: () -> Unit) {
    val auto = preview.autoPicked && preview.points.isEmpty()
    if (auto && !tapMode) AutoPickCard(canStart, onCreate, onTapOther)
    // The suggestion already answers these two.
    val issues = if (auto) preview.issues.filter { it != ImageIssue.BACKGROUND_FAILED && it != ImageIssue.SCREENSHOT } else preview.issues
    issues.filter { !it.gentle }.forEach { IssueCard(it) }
    issues.filter { it.gentle }.forEach { TipCard(it) }
    if (!tapAvailable && (ImageIssue.BACKGROUND_FAILED in issues || ImageIssue.SCREENSHOT in issues)) SamHint()
}

/** "I picked the object in the centre. Right?" with a one-tap create. */
@Composable
private fun AutoPickCard(canStart: Boolean, onCreate: () -> Unit, onTapOther: () -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(C.Amber.copy(alpha = 0.14f))
        .border(1.dp, C.Amber.copy(alpha = 0.6f), RoundedCornerShape(18.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.Top) {
            Icon(Icons.Rounded.AutoAwesome, null, tint = C.Amber, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(10.dp))
            Text(tr("הרקע עמוס, אז בחרתי את האובייקט במרכז. נכון?"), color = C.Amber, fontWeight = FontWeight.Bold, fontSize = 14.sp,
                modifier = Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GradientButton(tr("כן, צור"), Modifier.weight(1f), enabled = canStart, onClick = onCreate)
            SoftButton(tr("גע באובייקט אחר"), Modifier.weight(1f), onClick = onTapOther)
        }
    }
}

/** A gentle tip about the photo: softer than [IssueCard], the model may still do fine. */
@Composable
fun TipCard(issue: ImageIssue) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(C.Violet.copy(alpha = 0.10f)).padding(12.dp),
        verticalAlignment = Alignment.Top) {
        Icon(Icons.Rounded.Lightbulb, null, tint = C.Violet, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(issue.title, color = C.Text, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            Text(issue.detail, color = C.Sub, fontSize = 12.sp)
        }
    }
}

/** Without MobileSAM the pick stays manual; say in one line what would do it automatically. */
@Composable
private fun SamHint() {
    Text(tr("טיפ: עם התוסף \"בחירת אובייקט בנגיעה\" אבחר את האובייקט לבד. להורדה: עוד › מודלים ומעבדים"),
        color = C.Violet, fontSize = 12.sp,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { AppState.navigate(Screen.Models) }
            .padding(horizontal = 4.dp, vertical = 6.dp))
}
