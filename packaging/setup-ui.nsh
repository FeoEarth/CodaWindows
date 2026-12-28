; Coda summary, licence, progress and completion. Layout in dialog units.
; The background and action area use the current Windows dialog metrics.
!include "nsDialogs.nsh"
!include "Win\COM.nsh"
Caption "Coda"
UninstallCaption "Coda"
BrandingText "Coda   ·   ${VERSION}    x64"
ShowInstDetails hide
ShowUninstDetails hide
; Keep shell dimensions compact even on systems with tall CJK dialog fonts.
SetFont "Segoe UI" 9
!define MUI_BGCOLOR "FFFFFF"
!define MUI_TEXTCOLOR "212126"
!define MUI_ICON "${ICONFILE}"
!define MUI_UNICON "${ICONFILE}"

Var desktopChoice
Var pathPreview
Var finalPath
Var desktopBox
Var pageIcon
Var pageTitle
Var bodyFont
Var headline
Var subtitle
Var explanation
Var nextLabel
Var launchAfter
Var currentVersion
Var shellFile
Var linkState

!insertmacro MUI_PAGE_INIT
!insertmacro MUI_PAGE_FUNCTION_FULLWINDOW
Page custom summary summaryLeave
!define MUI_PAGE_HEADER_TEXT "开源许可"
!define MUI_PAGE_HEADER_SUBTEXT "Coda   ·   GNU Affero General Public License v3.0 或更高版本"
!define MUI_LICENSEPAGE_TEXT_TOP "请阅读以下许可条款。可使用滚轮或上下方向键浏览全文。"
!define MUI_LICENSEPAGE_TEXT_BOTTOM "继续即表示你接受本许可。安装后可在「关于」中查看开源声明。"
!define MUI_LICENSEPAGE_BUTTON "$nextLabel"
!insertmacro MUI_PAGE_LICENSE "${STAGE}/LICENSE"
!define MUI_PAGE_HEADER_TEXT "$headline"
!define MUI_PAGE_HEADER_SUBTEXT "正在准备文件并注册应用，请勿关闭安装程序。"
!define MUI_INSTFILESPAGE_ABORTHEADER_TEXT "安装未完成"
!define MUI_INSTFILESPAGE_ABORTHEADER_SUBTEXT "请查看详细信息，排除问题后重试。"
!insertmacro MUI_PAGE_INSTFILES
Page custom complete
!insertmacro MUI_UNPAGE_INIT
!insertmacro MUI_PAGE_FUNCTION_FULLWINDOW
UninstPage custom un.summary
!define MUI_PAGE_HEADER_TEXT "正在卸载 Coda"
!define MUI_PAGE_HEADER_SUBTEXT "正在移除应用和快捷方式，个人音乐和设置会保留。"
!insertmacro MUI_UNPAGE_INSTFILES
UninstPage custom un.complete
!insertmacro MUI_LANGUAGE "SimpChinese"

; Never overwrite or remove a same-named shortcut to a different application.
; GetPath uses SLGP_RAWPATH and deliberately does not resolve missing targets.
!macro linkCheck prefix
Function ${prefix}checkShortcut
  StrCpy $linkState "missing"
  IfFileExists "$shellFile" 0 end
  StrCpy $linkState "other"
  !insertmacro ComHlpr_CreateInProcInstance ${CLSID_ShellLink} ${IID_IShellLink} r0 ""
  ${If} $0 P<> 0
    StrCpy $1 0
    ${IUnknown::QueryInterface} $0 '("${IID_IPersistFile}",.r1)'
    ${If} $1 P<> 0
      ${IPersistFile::Load} $1 '("$shellFile",0).r2'
      ${If} $2 = 0
        ${IShellLink::GetPath} $0 '(.r3,${NSIS_MAX_STRLEN},0,4).r2'
        ${If} $2 = 0
        ${AndIf} $3 == "$INSTDIR\Coda.exe"
          StrCpy $linkState "owned"
        ${EndIf}
      ${EndIf}
      ${IUnknown::Release} $1 ""
    ${EndIf}
    ${IUnknown::Release} $0 ""
  ${EndIf}
end:
  ClearErrors
FunctionEnd
!macroend
!insertmacro linkCheck ""
!insertmacro linkCheck "un."

!macro label y height color value
  nsDialogs::CreateControl STATIC ${DEFAULT_STYLES}|${SS_NOPREFIX} 0 21u ${y}u 289u ${height}u "${value}"
  Pop $0
  SendMessage $0 ${WM_SETFONT} $bodyFont 0
  SetCtlColors $0 "${color}" "${MUI_BGCOLOR}"
!macroend

!macro beginSheet
  nsDialogs::Create 1044
  Pop $0
  ${If} $0 == error
    SetErrorLevel 2
    Quit
  ${EndIf}
  SetCtlColors $0 "" "${MUI_BGCOLOR}"
  ${NSD_CreateIcon} 21u 21u 28u 28u ""
  Pop $0
  ${NSD_SetIconFromInstaller} $0 $pageIcon
  ${If} $pageTitle == ""
    CreateFont $pageTitle "Microsoft YaHei UI" 15 600
    CreateFont $bodyFont "Microsoft YaHei UI" 9 400
  ${EndIf}
  ${NSD_CreateLabel} 51u 14u 260u 19u "$headline"
  Pop $0
  SetCtlColors $0 "${MUI_TEXTCOLOR}" "${MUI_BGCOLOR}"
  SendMessage $0 ${WM_SETFONT} $pageTitle 0
  ${NSD_CreateLabel} 52u 35u 258u 15u "$subtitle"
  Pop $0
  SendMessage $0 ${WM_SETFONT} $bodyFont 0
  SetCtlColors $0 "555961" "${MUI_BGCOLOR}"
!macroend

!macro showSheet prefix
  Call ${prefix}muiPageLoadFullWindow
  nsDialogs::Show
  Call ${prefix}muiPageUnloadFullWindow
  ${NSD_FreeIcon} $pageIcon
!macroend

!macro choice text
  ${NSD_CreateCheckbox} 21u 132u 289u 15u "${text}"
  Pop $desktopBox
  SendMessage $desktopBox ${WM_SETFONT} $bodyFont 0
  SetCtlColors $desktopBox "${MUI_TEXTCOLOR}" "${MUI_BGCOLOR}"
!macroend

Function desktopChanged
  Pop $0
  ${NSD_GetState} $0 $desktopChoice
FunctionEnd

Function chooseParent
  Pop $0
  ${NSD_GetText} $pathEdit $0
  nsDialogs::SelectFolderDialog "选择安装位置，将在此文件夹下创建 Coda" "$0"
  Pop $0
  StrCmp $0 "error" +2
  ${NSD_SetText} $pathEdit "$0"
FunctionEnd

Function updatePreview
  ${NSD_GetText} $pathEdit $parentDir
  StrCpy $0 $parentDir 1 -1
  ${If} $0 == "\"
    StrCpy $0 $parentDir -1
    StrCpy $finalPath "$0\Coda"
  ${Else}
    StrCpy $finalPath "$parentDir\Coda"
  ${EndIf}
  ${NSD_SetText} $pathPreview "$finalPath"
  ; Keep the leaf visible for long paths. The full path can be selected and copied.
  SendMessage $pathPreview ${EM_SETSEL} 0x7FFFFFFF 0x7FFFFFFF
  SendMessage $pathPreview ${EM_SCROLLCARET} 0 0
FunctionEnd

Function pathChanged
  Pop $0
  Call updatePreview
FunctionEnd

Function summaryLeave
  ${If} $existing != 1
    Call updatePreview
    StrCpy $0 $finalPath "" -10
    ${If} $0 == "\Coda\Coda"
      MessageBox MB_YESNO|MB_ICONQUESTION|MB_DEFBUTTON2 "最终目录中有两层 Coda。继续安装到以下目录？$\r$\n$finalPath" IDYES confirmed
      Abort
confirmed:
    ${EndIf}
    StrCpy $INSTDIR "$finalPath"
    Call prepareLocation
    IfErrors 0 +2
    Abort
  ${EndIf}
FunctionEnd

Function summary
  !insertmacro beginSheet
  !insertmacro label 58 23 33343A "$explanation"
  ${If} $restorePrevious == 1
    !insertmacro label 86 12 666770 "恢复位置   ·   仅当前用户"
  ${ElseIf} $existing == 1
    !insertmacro label 86 12 666770 "安装位置   ·   仅当前用户   ·   约 ${APP_MIB} MiB"
  ${Else}
    !insertmacro label 82 12 666770 "选择父目录   ·   仅当前用户   ·   约 ${APP_MIB} MiB"
  ${EndIf}
  ${If} $existing == 1
    !insertmacro label 101 27 212126 "$INSTDIR"
  ${Else}
    ${NSD_CreateDirRequest} 21u 95u 224u 17u "$parentDir"
    Pop $pathEdit
    SendMessage $pathEdit ${WM_SETFONT} $bodyFont 0
    ${NSD_CreateButton} 252u 94u 58u 19u "浏览(&B)…"
    Pop $0
    SendMessage $0 ${WM_SETFONT} $bodyFont 0
    ${NSD_OnClick} $0 chooseParent
    ${NSD_CreateLabel} 21u 115u 44u 13u "最终目录"
    Pop $0
    SendMessage $0 ${WM_SETFONT} $bodyFont 0
    SetCtlColors $0 "666770" "${MUI_BGCOLOR}"
    nsDialogs::CreateControl EDIT ${DEFAULT_STYLES}|${WS_TABSTOP}|${ES_READONLY}|${ES_AUTOHSCROLL} 0 66u 115u 244u 13u ""
    Pop $pathPreview
    SendMessage $pathPreview ${WM_SETFONT} $bodyFont 0
    SetCtlColors $pathPreview "${MUI_TEXTCOLOR}" "${MUI_BGCOLOR}"
    ${NSD_OnChange} $pathEdit pathChanged
    Call updatePreview
  ${EndIf}
  ${If} $linkState == "other"
    !insertmacro label 132 18 60616A "桌面已有同名快捷方式，将予以保留。"
  ${Else}
    !insertmacro choice "在桌面显示 Coda 快捷方式(&D)"
    ${NSD_SetState} $desktopBox $desktopChoice
    ${NSD_OnClick} $desktopBox desktopChanged
  ${EndIf}
  !insertmacro label 158 23 666770 "下一步可阅读开源许可。确认前不会更改程序文件。"
  !insertmacro showSheet ""
FunctionEnd

Function launchChanged
  Pop $0
  ${NSD_GetState} $0 $launchAfter
FunctionEnd

; Reuse the rightmost native button position in dialog units, including high DPI.
!macro finishButton
  ${NSD_SetText} $mui.Button.Next "完成(&F)"
  ShowWindow $mui.Button.Back ${SW_HIDE}
  ShowWindow $mui.Button.Cancel ${SW_HIDE}
  System::Call '*(&i4 0, &i4 0, &i4 0, &i4 0)p.r0'
  System::Call 'user32::GetWindowRect(p $mui.Button.Cancel,p r0)i.r3'
  ${If} $3 != 0
    System::Call 'user32::ScreenToClient(p $HWNDPARENT,p r0)i.r3'
    ${If} $3 != 0
      System::Call '*$0(i.r1,i.r2)'
      System::Call 'user32::SetWindowPos(p $mui.Button.Next,p 0,i r1,i r2,i 0,i 0,i 0x15)'
    ${EndIf}
  ${EndIf}
  System::Free $0
!macroend

Function complete
  IfAbort cancelled
  ${If} $restorePrevious == 1
    StrCpy $headline "已恢复上一个版本"
  ${ElseIf} $existing != 1
    StrCpy $headline "Coda 已就绪"
  ${ElseIf} $currentVersion == $installedVersion
    StrCpy $headline "已重新安装 Coda"
  ${Else}
    StrCpy $headline "Coda 已更新"
  ${EndIf}
  StrCpy $subtitle "Windows x64    ·    $installedVersion"
  !insertmacro beginSheet
  ${If} $existing == 1
    !insertmacro label 65 28 212126 "已保留音乐库、插件、登录信息和设置。"
    !insertmacro label 96 28 60616A "$INSTDIR"
  ${Else}
    !insertmacro label 65 28 212126 "从开始菜单打开 Coda，或直接将音乐文件拖入窗口。"
    !insertmacro label 96 28 60616A "在线音乐可在「设置 → 插件」中配置。网页登录需要 Microsoft Edge WebView2。"
  ${EndIf}
  !insertmacro choice "现在打开 Coda(&R)"
  StrCpy $launchAfter 1
  ${NSD_Check} $desktopBox
  ${NSD_OnClick} $desktopBox launchChanged
  !insertmacro finishButton
  !insertmacro showSheet ""
  Return
cancelled:
  Abort
FunctionEnd

Function un.summary
  StrCpy $headline "卸载 Coda？"
  StrCpy $subtitle "Windows x64    ·    ${VERSION}"
  !insertmacro beginSheet
  !insertmacro label 59 26 212126 "将移除应用、程序备份、快捷方式和开机启动项。"
  !insertmacro label 90 27 212126 "个人音乐、下载、音乐库、插件、登录信息和偏好设置都会保留。"
  !insertmacro label 127 13 666770 "保留的应用数据"
  !insertmacro label 144 33 212126 "$LOCALAPPDATA\Coda"
  GetDlgItem $0 $HWNDPARENT 1
  ${NSD_SetText} $0 "卸载(&U)"
  GetDlgItem $0 $HWNDPARENT 2
  ; DM_SETDEFID keeps Enter on Cancel until the user chooses to uninstall.
  SendMessage $HWNDPARENT 1025 2 0
  System::Call 'user32::SetFocus(p r0)'
  !insertmacro showSheet "un."
FunctionEnd

Function un.checkData
  System::Call 'kernel32::GetFileAttributesW(w "$LOCALAPPDATA\Coda")i.r0'
  IntOp $0 $0 & 0x410
FunctionEnd

Function un.openData
  Pop $0
  Call un.checkData
  StrCmp $0 16 0 unavailable
  ClearErrors
  ExecShell "open" "$LOCALAPPDATA\Coda"
  IfErrors unavailable
  Return
unavailable:
  MessageBox MB_ICONINFORMATION "无法打开保留的数据目录。请检查文件夹是否可用。"
FunctionEnd

Function un.complete
  IfAbort cancelled
  StrCpy $headline "已卸载 Coda"
  StrCpy $subtitle "个人音乐和本机资料已保留"
  !insertmacro beginSheet
  !insertmacro label 66 27 212126 "重新安装后可继续使用本机的音乐库和设置。"
  !insertmacro label 105 13 666770 "保留的应用数据"
  !insertmacro label 122 30 212126 "$LOCALAPPDATA\Coda"
  Call un.checkData
  ${If} $0 == 16
    ${NSD_CreateButton} 21u 154u 146u 19u "打开保留的数据目录(&O)"
    Pop $0
    SendMessage $0 ${WM_SETFONT} $bodyFont 0
    ${NSD_OnClick} $0 un.openData
  ${EndIf}
  !insertmacro finishButton
  !insertmacro showSheet "un."
  Return
cancelled:
  Abort
FunctionEnd
