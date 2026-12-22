package com.triposr.mobile.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.triposr.mobile.ExportFormat
import com.triposr.mobile.ExportSize
import com.triposr.mobile.Mesh
import com.triposr.mobile.MeshBudget
import com.triposr.mobile.tr

/** "600,000" whatever the phone's language. */
internal fun triangleText(n: Int) = "%,d".format(java.util.Locale.US, n)

/** The line under the triangle choice: count and about how big the file of [format] gets; null while simplifying. */
internal fun exportDetailLine(shown: Mesh?, format: ExportFormat): String {
    if (shown == null) return tr("מפשט…")
    val tex = shown.texture?.size?.takeIf { format.keepsTexture }
    val bytes = ExportSize.estimate(format, shown.vertexCount, shown.triangleCount, tex)
    return if (bytes == null) tr("{0} משולשים", triangleText(shown.triangleCount))
    else tr("{0} משולשים · קובץ {1} בערך {2}", triangleText(shown.triangleCount), format.label, ExportSize.format(bytes))
}

/**
 * Export: how many triangles the exported file has (20K / 50K / 150K / the full model). [copy] is the
 * simplified copy for [target] (null while it is made); the project's own model never changes here.
 */
@Composable
internal fun TriangleCountChoice(mesh: Mesh, format: ExportFormat, target: Int?, copy: Mesh?, onTarget: (Int?) -> Unit) {
    val choices = MeshBudget.exportChoices(mesh.triangleCount)
    if (choices.size < 2) return  // already light: nothing smaller worth offering
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("כמות משולשים"), color = C.Sub, fontSize = 13.sp)
        Segmented(choices, target.takeIf { it in choices }, { MeshBudget.label(it) }, onTarget)
        Text(exportDetailLine(if (target == null) mesh else copy, format), color = C.Text, fontSize = 13.sp)
        if (target != null) {
            if (mesh.texture != null) Text(tr("בקובץ המופשט אין את הטקסטורה החדה: נשאר צבע לכל קודקוד"), color = C.Amber, fontSize = 12.sp)
            Text(tr("המודל בפרויקט נשאר מלא; רק הקובץ המיוצא קל יותר"), color = C.Faint, fontSize = 12.sp)
        }
    }
}
