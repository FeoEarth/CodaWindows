// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import coda.cloud.DriveState

@Composable
internal fun Session.SyncPanel() {
    val drive = app.drive
    val state by drive.state.collectAsState()
    var user by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var china by remember { mutableStateOf(false) }
    var folder by remember { mutableStateOf(prefs.get("driveRoot","/")) }
    PreferenceFeed {
        item {
            PreferenceHeading("iCloud Drive")
            PreferenceGroup(when (state) {
                DriveState.SAVED -> "已保存会话"
                DriveState.ACTIVE -> "同步目录"
                DriveState.CODE -> "双重认证"
                DriveState.SIGNED_OUT -> "登录 Apple 账户"
            }) {
                PreferenceNote("连接 Apple 的网页版服务。凭据仅在此 Windows 用户的设备上使用 DPAPI 保存。同步文件受所选目录的访问权限控制。")
                when (state) {
                    DriveState.SAVED -> Pill("恢复已保存会话",strong = true) { work { drive.restore() } }
                    DriveState.SIGNED_OUT -> {
                        Field(user,"Apple 账号",Modifier.fillMaxWidth()) { user = it }
                        Field(secret,"密码",Modifier.fillMaxWidth(),password = true) { secret = it }
                        Toggle("中国大陆服务",china) { china = it }
                        Pill("登录",strong = true, enabled = busy == 0 && user.isNotBlank() && secret.isNotBlank()) {
                            val password = secret
                            secret = ""
                            val account = user
                            val mainland = china
                            work { drive.login(account,password,mainland) }
                        }
                    }
                    DriveState.CODE -> {
                        Field(secret,"设备或短信验证码",Modifier.fillMaxWidth(),password = true) { secret = it.filter(Char::isDigit).take(6) }
                        Pill("验证",strong = true,enabled = secret.length == 6 && busy == 0) {
                            val code = secret
                            secret = ""
                            work { drive.verify(code) }
                        }
                    }
                    DriveState.ACTIVE -> {
                        PreferenceNote("已连接。请输入 iCloud Drive 中已有的父目录路径。同步会在其中查找或创建 Coda 文件夹。")
                        Field(folder,"iCloud 目录",Modifier.fillMaxWidth()) { folder = it }
                        val candidate = folder.trim()
                        val valid = coda.cloud.validDrivePath(candidate)
                        if (!valid) Text("请使用 / 或 /Documents，不要使用盘符、反斜杠或空目录名。", color = colors.error)
                        else PreferenceNote("根目录填 /，已有子目录可填 /Documents。")
                        Pill("立即同步",strong = true,enabled = busy == 0 && valid) {
                            ask("使用 iCloud 同步？","目录 $candidate。同步域沿用同步设置，首次连接将先读取已有内容。","同步") {
                                work {
                                    val identity = drive.identity
                                    app.library.connectDrive({ drive.storage(candidate) },{ drive.identity == identity }) {
                                        prefs.put("driveRoot",candidate)
                                    }
                                    refreshLyricPreferences()
                                    notify(library.state.value.error ?: "同步完成")
                                }
                            }
                        }
                    }
                }
                if (state != DriveState.SIGNED_OUT || busy > 0) {
                    HorizontalDivider(color = colors.outlineVariant)
                    Pill("断开并清除本机会话") {
                        ask("断开 iCloud？", "本机保存的登录会话将被清除。云端文件仍会保留。", "断开", destructive = true) {
                            secret = ""
                            work {
                                drive.logout()
                                if (library.state.value.syncDir == ":icloud:") library.sync("")
                            }
                        }
                    }
                }
            }
        }
    }
}
