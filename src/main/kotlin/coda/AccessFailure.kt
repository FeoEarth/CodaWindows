// SPDX-License-Identifier: AGPL-3.0-or-later
package coda

import coda.core.AccessHelp
import coda.core.AccessIssue
import coda.core.LxCatalogRequired
import coda.plugins.PluginFailure

/** Only use fixed error codes. Never infer a permission from script text or a generic I/O error. */
internal fun Throwable.accessHelp(provider: String, login: Boolean = false): AccessHelp? {
    if (this is LxCatalogRequired) return AccessHelp(AccessIssue.Catalog,provider)
    if (this !is PluginFailure) return null
    val issue = when (code) {
        "permission-denied", "permission" -> when (blockedFeature) {
            "lxAutomatic" -> AccessIssue.LxAutomatic
            "playback" -> AccessIssue.Playback
            "download" -> AccessIssue.Download
            else -> if (login) AccessIssue.Login else AccessIssue.Plugin
        }
        "auth-required", "session-lost", "login-session-expired", "verification-required", "captcha" -> AccessIssue.SignIn
        "membership-required" -> AccessIssue.Membership
        "signer-config" -> AccessIssue.Signer
        "signer-account" -> AccessIssue.SignerAccount
        "signer-permission" -> AccessIssue.SignerGuest
        "signer-token-required", "signer-token-rejected", "signer-forbidden" -> AccessIssue.SignerToken
        else -> return null
    }
    return AccessHelp(issue, failedProvider ?: provider)
}
