// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from FeoEarth/CodaAndroid transfer/TransferPlan.kt.
package coda.transfer

import coda.core.Entry
import coda.core.Song

internal enum class Change(val label:String) {
    Add("待加入"), Present("已有"), Duplicate("重复"), Review("待核对"), Missing("未匹配"),
    Skipped("已跳过"), Removed("目标已移除"), Uncertain("写入未确认")
}
internal data class RowMatch(
    val song: Song, val options: List<Suggestion>, val manual: Song? = null, val skip: Boolean = false,
    val query: String? = null, val needsReview: Boolean = false,
) {
    val automatic get() = options.firstOrNull()?.takeIf { it.score != null && options.getOrNull(1)?.score != it.score }
    val choice get() = if (skip || needsReview) null else manual ?: automatic?.song
}
internal data class Link(
    val target: String = "", val creating: String = "", val sent: Long = 0,
    val pending: Set<String> = emptySet(), val confirmed: Set<String> = emptySet(),
)

internal data class Plan(
    val source: Entry, val destination: Entry?, val name: String, val baseline: Link, val existing: List<Song>,
    val rows: List<RowMatch>, val retry: Boolean = false, val restore: Boolean = false,
) {
    val changes = run {
        val target = RecordingIndex(existing)
        val planned = RecordingIndex()
        val seen = hashSetOf<String>()
        val same = destination != null && destination.id == baseline.target
        rows.map { row ->
            val choice = row.choice
            when {
                !seen.add(row.song.id) -> Change.Duplicate
                row.skip -> Change.Skipped
                choice == null -> if (row.options.isEmpty()) Change.Missing else Change.Review
                choice in planned -> Change.Duplicate
                choice in target -> Change.Present
                same && choice.id in baseline.pending && !retry -> Change.Uncertain
                same && choice.id in baseline.confirmed && !restore -> Change.Removed
                else -> Change.Add
            }.also { if (choice != null && it != Change.Duplicate) planned.add(choice) }
        }
    }
    val additions = rows.mapIndexedNotNull { i,r -> r.choice?.takeIf { changes[i] == Change.Add } }
    val summary = changes.groupingBy { it }.eachCount().map { (k,n) -> "${k.label} $n" }.joinToString(" · ")
}
