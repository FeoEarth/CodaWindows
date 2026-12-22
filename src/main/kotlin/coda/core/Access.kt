// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.core

/** Host-defined recovery categories. Do not persist server text, account IDs or request URLs. */
enum class AccessIssue(val label: String) {
    Plugin("请检查插件的操作和联网权限"),
    Login("请检查插件的登录权限"),
    Playback("插件的获取音频权限已关闭"),
    Probe("尚未授权查询可用音质"),
    Search("尚未授权搜索歌曲"),
    Automatic("插件仅允许手动选源"),
    Download("插件的下载权限已关闭"),
    LxAutomatic("LX 音源仅允许手动选择"),
    Catalog("LX 未找到对应版本，请检查目标曲库的搜索和自动跨源匹配权限"),
    SignIn("请登录或重新验证平台账号"),
    Membership("当前账号没有此音质的使用权"),
    Signer("请配置并审核签名服务"),
    SignerGuest("签名服务未获游客请求授权"),
    SignerAccount("签名服务未获当前账号授权"),
    SignerToken("请核对签名服务的访问权限和令牌"),
}

data class AccessHelp(val issue: AccessIssue, val provider: String)
