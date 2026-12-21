// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import okio.utf8Size
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONParserConfiguration
import java.io.IOException
import java.nio.charset.CharacterCodingException

// Keep scripts and signed links out of generated toString() implementations.
internal sealed interface LxClipboardItem {
    class Link(val url: String) : LxClipboardItem
    class Script(val text: String, val origin: String?, val enabled: Boolean) : LxClipboardItem
}

private const val MAX_INPUT_BYTES = 32 * 1024 * 1024
private const val MAX_ITEMS = 16
private const val LINK_LENGTH = 16384
internal const val LINK_INPUT_LIMIT = PLUGIN_BATCH_LIMIT * (LINK_LENGTH + 2)

// Validate every line before any network operation. Preserve paths and signed
// queries, and do not echo even a fragment of a rejected link in the UI.
internal fun pluginLinks(input: String, manual: Boolean = false): List<String> {
    require(input.length <= LINK_INPUT_LIMIT) { "内容过长，请分批导入" }
    val links = linkedSetOf<String>()
    var count = 0
    for ((line, raw) in input.removePrefix("\uFEFF").lineSequence().withIndex()) {
        val text = raw.trim()
        if (text.isEmpty()) continue
        require(++count <= PLUGIN_BATCH_LIMIT) { "每次最多导入 ${PLUGIN_BATCH_LIMIT} 条链接" }
        try {
            links += clipboardUrl(text, manual)
        } catch (_: Exception) {
            throw IllegalArgumentException("第 ${line + 1} 行需要有效的公网直链")
        }
    }
    return links.toList()
}
private val scheme = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")

/** Only classify explicitly pasted content. The caller still reviews each install. */
internal fun parseLxClipboard(input: String, manual: Boolean = false): List<LxClipboardItem> {
    if (input.length > MAX_INPUT_BYTES || input.utf8Size() > MAX_INPUT_BYTES)
        throw IOException("剪贴板内容超过 32 MB")
    val data = input.trim().removePrefix("\uFEFF").trimStart()
    if (data.isEmpty() || '\u0000' in data) throw IOException("剪贴板里没有可导入的音源")
    if (data.startsWith('{')) return parseSourceExport(data)
    if (scheme.containsMatchIn(data)) {
        val lines = data.lineSequence().map(String::trim).filter(String::isNotEmpty).take(MAX_ITEMS + 1).toList()
        checkCount(lines.size)
        return lines.map { LxClipboardItem.Link(clipboardUrl(it, manual)) }
    }
    if (data.startsWith('[') || data.startsWith('<') || data.startsWith('\\') ||
        data.startsWith('/') && !data.startsWith("//") && !data.startsWith("/*") ||
        data.startsWith("./") || data.startsWith("../"))
        throw IOException("请粘贴 LX 脚本、公网直链或音源导出数据")
    // Match file/URL imports byte for byte. Only classification may trim the source.
    return listOf(clipboardScript(input, null, true))
}

private fun checkCount(count: Int) {
    if (count !in 1..MAX_ITEMS) throw IOException("每次请导入 1 至 16 个音源")
}

private fun clipboardUrl(value: String, manual: Boolean = false): String {
    if (value.length > LINK_LENGTH || value.any(Char::isWhitespace)) throw IOException("音源链接无效")
    return (if (manual) manualImportUrl(value) else lxHttpsUrl(value)).toASCIIString()
}

private fun clipboardScript(raw: String, origin: String?, enabled: Boolean): LxClipboardItem.Script {
    val text = raw.removePrefix("\uFEFF")
    if (text.isBlank() || '\u0000' in text) throw IOException("音源脚本无效")
    if (text.length > CustomSourceScript.MAX_BYTES || text.utf8Size() > CustomSourceScript.MAX_BYTES)
        throw IOException("音源脚本超过 4 MB")
    try {
        text.encodeToByteArray(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        throw IOException("音源脚本编码无效")
    }
    return LxClipboardItem.Script(text, origin, enabled)
}

// Bound the structure before JSONObject allocates an object graph. The potentially
// large fields of Android's v1 export (scripts, names and URLs) are all strings.
private fun checkExportStructure(data: String) {
    var quoted = false
    var escaped = false
    var syntax = 0
    for (c in data) {
        when {
            escaped -> escaped = false
            quoted && c == '\\' -> escaped = true
            c == '"' -> quoted = !quoted
            !quoted && !c.isWhitespace() && ++syntax > 1024 -> throw IOException("音源导出数据结构过大")
        }
    }
}

private fun parseSourceExport(data: String): List<LxClipboardItem> {
    checkExportStructure(data)
    try {
        val root = JSONObject(data, JSONParserConfiguration().withStrictMode().withMaxNestingDepth(4))
        if (root.opt("format") != "coda.custom-sources") throw IOException("不支持的音源导出格式")
        if (root.opt("version") != 1) throw IOException("音源导出格式版本暂不支持")
        val rows = root.getJSONArray("sources")
        checkCount(rows.length())
        return List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            val origin = if (row.isNull("sourceURL")) null else
                row.getString("sourceURL").trim().takeIf(String::isNotEmpty)?.let(::clipboardUrl)
            val enabled = if (!row.has("isEnabled")) false else
                row.opt("isEnabled") as? Boolean ?: throw IOException("音源启用状态无效")
            clipboardScript(row.getString("script"), origin, enabled)
        }
    } catch (_: JSONException) {
        // JSON exceptions may include names, signed URLs, or excerpts of script text.
        throw IOException("音源导出数据无效")
    }
}
