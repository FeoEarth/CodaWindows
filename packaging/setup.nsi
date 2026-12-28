Unicode true
RequestExecutionLevel user
ManifestSupportedOS all
ManifestDPIAware true
!include "MUI2.nsh"
!include "FileFunc.nsh"
!include "LogicLib.nsh"
!include "WinVer.nsh"
!include "x64.nsh"

Name "Coda"
OutFile "${OUTPUT}"
InstallDir "$LOCALAPPDATA\Programs\Coda"
SetCompressor /SOLID lzma
SetCompressorDictSize 32
VIProductVersion "${WINNUM}"
VIAddVersionKey "ProductName" "Coda"
VIAddVersionKey "CompanyName" "FeoEarth"
VIAddVersionKey "FileDescription" "Coda · Windows x64 安装程序"
VIAddVersionKey "FileVersion" "${VERSION}"
VIAddVersionKey "ProductVersion" "${VERSION}"
VIAddVersionKey "LegalCopyright" "Coda contributors · AGPL-3.0-or-later"
!define OPENWITH "Software\Classes\Applications\Coda.exe"
!define OPENCOMMAND '"$INSTDIR\Coda.exe" "%1"'
!define KEY "Software\Microsoft\Windows\CurrentVersion\Uninstall\FeoEarth.Coda"
Var setupMutex
Var missingLocation
Var inApp
Var restorePrevious
Var installedVersion
Var existing
Var parentDir
Var treeRoot
Var pathEdit
!include "setup-ui.nsh"

!macro initialize
  ; Advance directly from successful extraction to our completion sheet.
  SetAutoClose true
  SetShellVarContext current
  SetRegView 64
  ${IfNot} ${IsNativeAMD64}
  ${OrIfNot} ${AtLeastWin10}
    MessageBox MB_ICONSTOP "Coda 需要 Windows 10 或 11 x64。" /SD IDOK
    Abort
  ${EndIf}
  System::Call 'kernel32::CreateMutexW(p0,i0,w "Local\FeoEarth.Coda.Setup")p.r0 ?e'
  Pop $1
  StrCpy $setupMutex $0
  ${If} $0 == 0
  ${OrIf} $1 == 183
    MessageBox MB_ICONSTOP "安装程序正在运行。" /SD IDOK
    Abort
  ${EndIf}
  StrCpy $2 0
  ; A closed app may still be building an optional class archive. Cancel
  ; only that task and allow the launcher to remove its temporary files.
  System::Call 'kernel32::OpenEventW(i 2,i 0,w "Local\FeoEarth.Coda.Archive")p.r1'
  ${If} $1 != 0
    System::Call 'kernel32::SetEvent(p r1)'
    System::Call 'kernel32::CloseHandle(p r1)'
    StrCpy $2 10
  ${EndIf}
  ${If} $inApp == 1
    StrCpy $2 200
  ${EndIf}
waitLauncher:
  System::Call 'kernel32::OpenMutexW(i 0x100000,i0,w "Local\FeoEarth.Coda.Running")p.r1'
  ${If} $1 != 0
    System::Call 'kernel32::CloseHandle(p r1)'
    ${If} $2 > 0
      IntOp $2 $2 - 1
      Sleep 150
      Goto waitLauncher
    ${EndIf}
    MessageBox MB_RETRYCANCEL|MB_ICONINFORMATION "Coda 仍在运行。$\r$\n$\r$\n请从系统托盘右键点击 Coda，选择「退出」，再点击「重试」。" /SD IDCANCEL IDRETRY waitLauncher
    Abort
  ${EndIf}
!macroend


; Only accept canonical local paths with a dedicated Coda leaf. Never trust
; /D, a registry value, or a marker on its own as permission to remove files.
!macro locationChecks prefix
Function ${prefix}checkLocation
  StrLen $0 "$INSTDIR"
  IntCmp $0 170 0 0 invalid
  StrCpy $0 "$INSTDIR" 2 1
  StrCmp $0 ":\" 0 invalid
  StrCpy $0 "$INSTDIR" 3
  System::Call 'kernel32::GetDriveTypeW(w r0)i.r1'
  StrCmp $1 3 0 invalid
  StrCpy $0 "$INSTDIR" "" -5
  StrCmp $0 "\Coda" 0 invalid
  ; NSIS GetFullPathName requires an existing leaf. Windows can normalize
  ; a path before the dedicated Coda folder has been created.
  System::Call 'kernel32::GetFullPathNameW(w "$INSTDIR", i ${NSIS_MAX_STRLEN}, w .r0, p 0)i.r1'
  IntCmp $1 0 invalid invalid
  IntCmp $1 ${NSIS_MAX_STRLEN} invalid 0 invalid
  StrCmp $0 "$INSTDIR" 0 invalid
  StrCmp $0 "$LOCALAPPDATA\Coda" invalid
  StrCmp $0 "$APPDATA\Coda" invalid
  ${GetParent} "$INSTDIR" $parentDir
  StrLen $0 $parentDir
  ${If} $0 == 2
    StrCpy $parentDir "$parentDir\"
  ${EndIf}
  StrCpy $0 $parentDir
walk:
  System::Call 'kernel32::GetFileAttributesW(w r0)i.r1'
  IntOp $1 $1 & 0x410
  StrCmp $1 16 0 invalid
  StrLen $1 $0
  IntCmp $1 3 valid invalid
  ${GetParent} "$0" $0
  StrLen $1 $0
  IntCmp $1 2 valid invalid walk
valid:
  ClearErrors
  Return
invalid:
  SetErrors
FunctionEnd

; Refuse junctions and symlinks anywhere in a tree before recursive cleanup.
; $0 = directory. Preserve the parent's enumeration state across recursion.
Function ${prefix}checkTree
  Push $1
  Push $2
  Push $3
  System::Call 'kernel32::GetFileAttributesW(w r0)i.r3'
  IntOp $3 $3 & 0x410
  StrCmp $3 16 0 unsafe
  FindFirst $1 $2 "$0\*"
  IfErrors unsafe
loop:
  StrCmp $2 "." next
  StrCmp $2 ".." next
  StrLen $3 "$0\$2"
  IntCmp $3 250 closeUnsafe 0 closeUnsafe
  System::Call 'kernel32::GetFileAttributesW(w "$0\$2")i.r3'
  IntOp $3 $3 & 0x410
  StrCmp $3 0 next
  StrCmp $3 16 0 closeUnsafe
  Push $0
  StrCpy $0 "$0\$2"
  Call ${prefix}checkTree
  Pop $0
  IfErrors closeUnsafe
next:
  FindNext $1 $2
  IfErrors 0 loop
  FindClose $1
  ClearErrors
  Goto finish
closeUnsafe:
  FindClose $1
unsafe:
  SetErrors
finish:
  Pop $3
  Pop $2
  Pop $1
FunctionEnd

Function ${prefix}checkOwned
  IfFileExists "$treeRoot\coda-install.marker" 0 invalid
  IfFileExists "$treeRoot\Uninstall.exe" 0 invalid
  IfFileExists "$treeRoot\Coda.exe" 0 invalid
  IfFileExists "$treeRoot\payload.sha256" 0 invalid
  IfFileExists "$treeRoot\runtime\bin\server\jvm.dll" 0 invalid
  StrCpy $0 $treeRoot
  Call ${prefix}checkTree
  Return
invalid:
  SetErrors
FunctionEnd
!macroend
!insertmacro locationChecks ""
!insertmacro locationChecks "un."

!macro owned prefix path failure
  StrCpy $treeRoot "${path}"
  Call ${prefix}checkOwned
  IfErrors ${failure}
!macroend

Function prepareLocation
  ; A new profile may not yet have a Programs directory.
  ${If} $INSTDIR == "$LOCALAPPDATA\Programs\Coda"
    CreateDirectory "$LOCALAPPDATA\Programs"
    IfErrors invalid
  ${EndIf}
  Call checkLocation
  IfErrors invalid
  ${If} $existing == 1
    !insertmacro owned "" "$INSTDIR" invalid
  ${Else}
    System::Call 'kernel32::GetFileAttributesW(w "$INSTDIR")i.r0 ?e'
    Pop $1
    StrCmp $0 -1 0 invalid
    StrCmp $1 2 0 invalid
  ${EndIf}
  ClearErrors
  Return
invalid:
  MessageBox MB_ICONSTOP "无法使用 $INSTDIR。请选择本地固定磁盘上已有的文件夹，确保其下没有同名 Coda 目录或链接，且安装路径不超过 170 个字符。" /SD IDOK
  SetErrors
FunctionEnd

Function .onInit
  ${GetParameters} $3
  ClearErrors
  ${GetOptions} $3 "/INAPP" $4
  ${IfNot} ${Errors}
    StrCpy $inApp 1
    ClearErrors
    ${GetOptions} $3 "/RESTORE" $4
    ${IfNot} ${Errors}
      StrCpy $restorePrevious 1
    ${EndIf}
  ${EndIf}
  ClearErrors
  !insertmacro initialize
  ReadRegStr $INSTDIR HKCU "${KEY}" "InstallLocation"
  ${If} $INSTDIR == ""
    StrCpy $INSTDIR "$LOCALAPPDATA\Programs\Coda"
    StrCpy $parentDir "$LOCALAPPDATA\Programs"
    IfFileExists "$INSTDIR\coda-install.marker" 0 locationReady
  ${EndIf}
  StrCpy $existing 1
  Call checkLocation
  IfErrors badRegistration
  ; Only a missing leaf below an existing, checked local parent permits recovery.
  ; Never reinterpret a disconnected drive, inaccessible directory or link as absent.
  System::Call 'kernel32::GetFileAttributesW(w "$INSTDIR")i.r0 ?e'
  Pop $1
  StrCmp $0 -1 0 verifyExisting
  StrCmp $1 2 0 badRegistration
  StrCmp $inApp 1 badRegistration
  IfSilent badRegistration
  MessageBox MB_YESNO|MB_ICONQUESTION|MB_DEFBUTTON2 "原安装目录已不存在：$INSTDIR。是否重新选择安装位置？音乐库、设置和账号数据将保留。" IDYES recoverLocation IDNO cancelRecovery
cancelRecovery:
  Abort
recoverLocation:
  StrCpy $missingLocation "$INSTDIR"
  StrCpy $existing 0
  Goto locationReady
verifyExisting:
  !insertmacro owned "" "$INSTDIR" badRegistration
  Goto locationReady
badRegistration:
  MessageBox MB_ICONSTOP "无法确认原安装目录。请检查磁盘连接、路径和 Coda 程序文件。" /SD IDOK
  Abort
locationReady:
  ClearErrors
  StrCpy $headline "安装 Coda"
  StrCpy $subtitle "Windows x64    ·    ${VERSION}"
  StrCpy $nextLabel "同意并安装(&I)"
  StrCpy $explanation "可直接播放本地音乐，运行环境与音频解码器已随包附带。"
  StrCpy $desktopChoice 1
  StrCmp $existing 1 0 checkDesktop
  ReadRegStr $currentVersion HKCU "${KEY}" "DisplayVersion"
  StrCpy $desktopChoice 0
  StrCpy $explanation "仅替换应用文件。音乐库、插件、登录信息和设置都会保留。"
  ${If} $restorePrevious == 1
    StrCpy $headline "恢复上一个版本"
    StrCpy $subtitle "从本机备份恢复 Coda"
    StrCpy $nextLabel "同意并恢复(&I)"
  ${ElseIf} $currentVersion == "${VERSION}"
    StrCpy $headline "重新安装 Coda"
  ${Else}
    StrCpy $headline "更新 Coda"
    StrCpy $nextLabel "同意并更新(&I)"
    ${If} $currentVersion != ""
      StrCpy $subtitle "$currentVersion   →   ${VERSION}"
    ${EndIf}
  ${EndIf}
checkDesktop:
  StrCpy $shellFile "$DESKTOP\Coda.lnk"
  Call checkShortcut
  ${If} $linkState == "owned"
    StrCpy $desktopChoice 1
  ${EndIf}
FunctionEnd
Function un.onInit
  !insertmacro initialize
  ReadRegStr $0 HKCU "${KEY}" "InstallLocation"
  StrCmp $0 "$INSTDIR" 0 invalid
  Call un.checkLocation
  IfErrors invalid
  !insertmacro owned "un." "$INSTDIR" invalid
  Return
invalid:
  MessageBox MB_ICONSTOP "卸载位置与已注册的 Coda 安装不符，已取消卸载。" /SD IDOK
  Abort
FunctionEnd

; Do not launch from silent setup, cancellation or a failed installation.
Function .onInstSuccess
  IfSilent done
  StrCmp $launchAfter 1 0 done
  StrCpy $0 $setupMutex
  System::Call 'kernel32::CloseHandle(p r0)'
  Exec '"$INSTDIR\Coda.exe"'
  IfErrors 0 done
  MessageBox MB_ICONEXCLAMATION "安装已完成，但无法启动 Coda。请从开始菜单重试。" /SD IDOK
done:
FunctionEnd

Section "Coda"
  SetDetailsPrint both
  DetailPrint "正在检查安装目录…"
  SetDetailsPrint listonly
  Call prepareLocation
  IfErrors 0 +2
  Abort
  IfFileExists "$INSTDIR.previous" conflict
  IfFileExists "$INSTDIR.next" conflict
  IfFileExists "$INSTDIR.rollback" 0 rollbackChecked
  ; Recovery at the original location may keep a verified rollback tree.
  StrCmp $existing 1 verifyRollback
  StrCmp $missingLocation "$INSTDIR" 0 conflict
verifyRollback:
  !insertmacro owned "" "$INSTDIR.rollback" conflict
rollbackChecked:
  StrCpy $installedVersion "${VERSION}"
  ClearErrors
  ${If} $restorePrevious == 1
    IfFileExists "$INSTDIR\coda-install.marker" 0 failed
    IfFileExists "$INSTDIR.rollback\Coda.exe" 0 failed
    FileOpen $2 "$INSTDIR.rollback\coda-install.marker" r
    FileRead $2 $installedVersion
    FileClose $2
    IfErrors failed
    SetOutPath "$LOCALAPPDATA"
    Rename "$INSTDIR" "$INSTDIR.previous"
    IfErrors failed
    Rename "$INSTDIR.rollback" "$INSTDIR"
    IfErrors 0 register
    Rename "$INSTDIR.previous" "$INSTDIR"
    Goto failed
  ${EndIf}
  ; Check free space on the target volume before extracting any payload.
  System::Call 'kernel32::GetDiskFreeSpaceExW(w "$parentDir", *l .r0, p 0, p 0)i.r1'
  ${If} $1 = 1
    System::Int64Op $0 / 1048576
    Pop $0
    ${If} $0 < ${APP_MIB}
      MessageBox MB_ICONSTOP "安装位置可用空间不足。请至少留出 ${APP_MIB} MiB，再重新安装。" /SD IDOK
      Abort
    ${EndIf}
  ${EndIf}
  SetDetailsPrint both
  DetailPrint "正在安装 Coda 和音频组件…"
  SetDetailsPrint listonly
  ; Claim a new staging directory atomically, never reuse an existing tree.
  System::Call 'kernel32::CreateDirectoryW(w "$INSTDIR.next",p0)i.r0'
  StrCmp $0 0 failed
  SetOutPath "$INSTDIR.next"
  IfErrors failed
  File /r "${STAGE}/*"
  IfErrors failed
  WriteUninstaller "$INSTDIR.next\Uninstall.exe"
  FileOpen $2 "$INSTDIR.next\coda-install.marker" w
  FileWrite $2 "${VERSION}"
  FileClose $2
  SetOutPath "$LOCALAPPDATA"
  IfErrors failed
  StrCmp $existing 1 0 swap
  !insertmacro owned "" "$INSTDIR" failed
  Rename "$INSTDIR" "$INSTDIR.previous"
  IfErrors failed
swap:
  Rename "$INSTDIR.next" "$INSTDIR"
  IfErrors 0 register
  StrCmp $existing 1 0 failed
  Rename "$INSTDIR.previous" "$INSTDIR"
  Goto failed
register:
  SetOutPath "$INSTDIR"
  IfErrors registrationFailed
  SetDetailsPrint both
  DetailPrint "正在配置快捷方式和文件打开方式…"
  SetDetailsPrint listonly
  StrCpy $shellFile "$SMPROGRAMS\Coda.lnk"
  Call checkShortcut
  ${If} $linkState == "missing"
    CreateShortcut "$shellFile" "$INSTDIR\Coda.exe"
    IfErrors registrationFailed
  ${EndIf}
  StrCpy $shellFile "$DESKTOP\Coda.lnk"
  Call checkShortcut
  ${If} $desktopChoice == 1
    ${If} $linkState == "missing"
      CreateShortcut "$shellFile" "$INSTDIR\Coda.exe"
    ${EndIf}
  ${ElseIf} $linkState == "owned"
    Delete "$shellFile"
  ${EndIf}
  IfErrors registrationFailed
  ${If} $restorePrevious == 1
    DeleteRegValue HKCU "${KEY}" "EstimatedSize"
    ClearErrors
  ${Else}
    WriteRegDWORD HKCU "${KEY}" "EstimatedSize" ${APP_KIB}
  ${EndIf}
  WriteRegStr HKCU "${KEY}" "QuietUninstallString" '"$INSTDIR\Uninstall.exe" /S'
  WriteRegStr HKCU "${KEY}" "DisplayName" "Coda"
  WriteRegStr HKCU "${KEY}" "Publisher" "FeoEarth"
  WriteRegStr HKCU "${KEY}" "DisplayVersion" "$installedVersion"
  WriteRegStr HKCU "${KEY}" "DisplayIcon" "$INSTDIR\Coda.exe"
  WriteRegStr HKCU "${KEY}" "InstallLocation" "$INSTDIR"
  WriteRegStr HKCU "${KEY}" "UninstallString" '"$INSTDIR\Uninstall.exe"'
  WriteRegDWORD HKCU "${KEY}" "NoModify" 1
  WriteRegDWORD HKCU "${KEY}" "NoRepair" 1
  IfErrors registrationFailed
  ReadRegStr $0 HKCU "${OPENWITH}\shell\open\command" ""
  ${If} $0 == ""
  ${OrIf} $0 == '${OPENCOMMAND}'
    ClearErrors
    WriteRegStr HKCU "${OPENWITH}\shell\open\command" "" '${OPENCOMMAND}'
    WriteRegStr HKCU "${OPENWITH}" "FriendlyAppName" "Coda"
    WriteRegStr HKCU "${OPENWITH}\SupportedTypes" ".mp3" ""
    WriteRegStr HKCU "${OPENWITH}\SupportedTypes" ".flac" ""
    WriteRegStr HKCU "${OPENWITH}\SupportedTypes" ".ogg" ""
    WriteRegStr HKCU "${OPENWITH}\SupportedTypes" ".oga" ""
    WriteRegStr HKCU "${OPENWITH}\SupportedTypes" ".opus" ""
    WriteRegStr HKCU "${OPENWITH}\SupportedTypes" ".wav" ""
    WriteRegStr HKCU "${OPENWITH}\SupportedTypes" ".m4a" ""
    WriteRegStr HKCU "${OPENWITH}\SupportedTypes" ".m4b" ""
    WriteRegStr HKCU "${OPENWITH}\SupportedTypes" ".mp4" ""
    WriteRegStr HKCU "${OPENWITH}\SupportedTypes" ".aac" ""
    WriteRegStr HKCU "${OPENWITH}\SupportedTypes" ".wma" ""
    WriteRegStr HKCU "${OPENWITH}\SupportedTypes" ".ape" ""
    WriteRegStr HKCU "${OPENWITH}\SupportedTypes" ".wv" ""
    WriteRegStr HKCU "${OPENWITH}\SupportedTypes" ".dsf" ""
    WriteRegStr HKCU "${OPENWITH}\SupportedTypes" ".aiff" ""
    WriteRegStr HKCU "${OPENWITH}\SupportedTypes" ".aif" ""
    WriteRegStr HKCU "${OPENWITH}\SupportedTypes" ".webm" ""
    WriteRegStr HKCU "${OPENWITH}\SupportedTypes" ".mka" ""
    WriteRegStr HKCU "${OPENWITH}\SupportedTypes" ".tta" ""
    WriteRegStr HKCU "${OPENWITH}\SupportedTypes" ".mpc" ""
    WriteRegStr HKCU "${OPENWITH}\SupportedTypes" ".ac3" ""
    WriteRegStr HKCU "${OPENWITH}\SupportedTypes" ".caf" ""
    WriteRegStr HKCU "${OPENWITH}\SupportedTypes" ".tak" ""
    IfErrors registrationFailed
    System::Call 'shell32::SHChangeNotify(i 0x08000000, i 0, p 0, p 0)'
  ${EndIf}
  ClearErrors
  StrCmp $existing 1 0 done
  IfFileExists "$INSTDIR.rollback\coda-install.marker" 0 noOldRollback
  !insertmacro owned "" "$INSTDIR.rollback" backupFailed
  RMDir /r "$INSTDIR.rollback"
  IfErrors backupFailed
noOldRollback:
  !insertmacro owned "" "$INSTDIR.previous" backupFailed
  ${If} $inApp == 1
  ${AndIf} $restorePrevious != 1
    Rename "$INSTDIR.previous" "$INSTDIR.rollback"
  ${Else}
    RMDir /r "$INSTDIR.previous"
  ${EndIf}
  IfErrors backupFailed
  Goto done
backupFailed:
  MessageBox MB_ICONSTOP "程序已更新，但旧版本目录整理失败。请检查 $INSTDIR.previous 和 $INSTDIR.rollback。" /SD IDOK
  Abort
conflict:
  MessageBox MB_ICONSTOP "发现上次安装留下的目录，请检查 $INSTDIR.next 、$INSTDIR.previous 和 $INSTDIR.rollback 后再试。" /SD IDOK
  Abort
failed:
  MessageBox MB_ICONSTOP "无法更新程序目录。请检查文件占用、磁盘空间和目录权限。" /SD IDOK
  Abort
registrationFailed:
  MessageBox MB_ICONSTOP "文件已复制，但无法完成快捷方式或卸载信息注册。" /SD IDOK
  Abort
done:
SectionEnd

Section "Uninstall"
  SetDetailsPrint both
  DetailPrint "正在移除 Coda，保留本机资料…"
  SetDetailsPrint listonly
  Call un.checkLocation
  IfErrors missing
  !insertmacro owned "un." "$INSTDIR" missing
  SetOutPath "$LOCALAPPDATA"
  IfFileExists "$INSTDIR.rollback\coda-install.marker" 0 noBackup
  !insertmacro owned "un." "$INSTDIR.rollback" missing
  RMDir /r "$INSTDIR.rollback"
  IfErrors failed
noBackup:
  RMDir /r "$INSTDIR"
  IfErrors failed
  StrCpy $shellFile "$SMPROGRAMS\Coda.lnk"
  Call un.checkShortcut
  ${If} $linkState == "owned"
    Delete "$shellFile"
    IfErrors failed
  ${EndIf}
  StrCpy $shellFile "$DESKTOP\Coda.lnk"
  Call un.checkShortcut
  ${If} $linkState == "owned"
    Delete "$shellFile"
    IfErrors failed
  ${EndIf}
  ReadRegStr $0 HKCU "Software\Microsoft\Windows\CurrentVersion\Run" "Coda"
  ${If} $0 == '"$INSTDIR\Coda.exe"'
    DeleteRegValue HKCU "Software\Microsoft\Windows\CurrentVersion\Run" "Coda"
  ${EndIf}
  ReadRegStr $0 HKCU "${OPENWITH}\shell\open\command" ""
  ${If} $0 == '${OPENCOMMAND}'
    DeleteRegKey HKCU "${OPENWITH}"
    System::Call 'shell32::SHChangeNotify(i 0x08000000, i 0, p 0, p 0)'
  ${EndIf}
  DeleteRegKey HKCU "${KEY}"
  Goto done
missing:
  MessageBox MB_ICONSTOP "找不到安装标记，已取消卸载。" /SD IDOK
  Abort
failed:
  MessageBox MB_ICONSTOP "部分文件无法删除，请退出应用后重试。" /SD IDOK
  Abort
done:
SectionEnd
