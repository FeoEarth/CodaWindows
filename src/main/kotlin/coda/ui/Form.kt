// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier

@Composable
internal fun Session.Field(text: String, hint: String, modifier: Modifier = Modifier,
                           auto: Boolean = false, password: Boolean = false,
                           submit: (() -> Unit)? = null, search: Boolean = false, selectAll: Boolean = false,
                           prominent: Boolean = false, onLoginPaste: (() -> Unit)? = null,
                           onCompositionChange: ((ImeEdit) -> Unit)? = null, edit: (String) -> Unit) {
    CodaInput(text,edit,modifier,hint,password,onSubmit = submit,search = search,
        selectAll = selectAll,prominent = prominent,onLoginPaste = onLoginPaste,onCompositionChange = onCompositionChange,
        focusKey = if (auto) focusSearch else null)
}

@Composable
internal fun Session.Confirm(p: Prompt) {
    var value by remember(p) { mutableStateOf(p.initial.orEmpty()) }
    var blocked by remember(p) { mutableStateOf(false) }
    val invalidUrl = p.https && value.isNotBlank() && runCatching { coda.plugins.lxHttpsUrl(value.trim()) }.isFailure
    val valid = !blocked && !invalidUrl && (p.initial == null || p.password || value.isNotBlank())
    fun submit() {
        if (valid && prompt === p) {
            prompt = null
            p.submit(if (p.password) value else value.trim())
            value = ""
        }
    }
    CodaAlert(p.title, p.info, { if (prompt === p) prompt = null }, p.confirm, ::submit, valid,
        single = p.confirm == "关闭" && p.initial == null, destructive = p.destructive,
        input = if (p.initial == null) null else {{
            Field(value,p.hint,Modifier.fillMaxWidth(),true,p.password,::submit,selectAll = !p.password,
                onLoginPaste = { blocked = true; value = "" }) {
                blocked = false
                value = it
            }
            if (blocked || invalidUrl) Text(if (blocked) LOGIN_PASTE_HINT else "请输入以 https:// 开头的完整地址", color = colors.error,
                style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
        }})
}
