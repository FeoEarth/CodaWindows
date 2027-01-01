// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

internal const val LOGIN_PASTE_HINT = "检测到登录数据，已拦截。请到「账号管理 → 从剪贴板导入」，不要发给他人。"

// Match the envelope before any editor truncation or live search suggestion.
// Avoid JSON decoding and exceptions containing a fragment of the clipboard.
private val loginData = Regex(
    """(?i)"format"\s*:\s*"coda-login"|"credentials"[\s\h]*:[\s\h]*\{|"(?:MUSIC_U|__csrf)"\s*:|""" +
        """(?:MUSIC_U|__csrf)\s*=|(?:^|[\r\n\uFEFF])\h*(?:cookie|authorization)\h*:\h*\S|""" +
        """cookie\h*:\h*[^\s;=]+\h*=|authorization\h*:\h*(?:bearer|basic)\h+\S""",
)

internal fun looksLikeLoginData(text: String) = text.length >= 7 && loginData.containsMatchIn(text)
