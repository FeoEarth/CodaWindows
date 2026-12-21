// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import coda.core.ScanReport
import java.io.File

// Avoid holding the scanned Song objects for the lifetime of the banner.
internal class ScanResult(report: ScanReport) {
    val failures = report.failures
    val summary = with(report) {
        "新增 $added · 更新 $updated · 跳过 $skipped · 失败 ${failures.size}" +
            if (missing > 0) "\n库中缺失 $missing 首" else ""
    }
}

@Composable
internal fun Session.ScanResults(result: ScanResult) {
    var expanded by remember(result) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        Text(result.summary, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
            color = colors.onSurface, fontSize = 13.sp, lineHeight = 18.sp)
        if (result.failures.isNotEmpty()) Pill("查看失败项") { expanded = true }
        PanelClose({ scanResult = null }, "关闭扫描结果")
    }
    if (expanded) CodaSheet({ expanded = false }, 520.dp, 460.dp) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Title("扫描失败 · ${result.failures.size} 项", Modifier.weight(1f), 17)
            PanelClose({ expanded = false })
        }
        val scroll = rememberLazyListState()
        Box(Modifier.fillMaxWidth().weight(1f)) {
            LazyColumn(Modifier.fillMaxSize(), state = scroll, contentPadding = PaddingValues(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(result.failures) { (path, reason) ->
                    Column {
                        Text(File(path).name.ifBlank { path }, fontSize = 14.sp)
                        Text(reason, fontSize = 13.sp, lineHeight = 18.sp)
                        Text(path, color = colors.onSurfaceVariant, fontSize = 12.sp, lineHeight = 17.sp)
                    }
                }
            }
            VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
        }
        DialogButton("重试失败项", Modifier.align(Alignment.End).padding(16.dp), primary = true) {
            expanded = false
            scan(result.failures.map { it.path })
        }
    }
}
