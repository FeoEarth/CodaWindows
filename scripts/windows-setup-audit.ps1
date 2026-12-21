# Interactive NSIS regression for a disposable, isolated Windows test user (PowerShell 7).
# Only capture our own windows. Do not use the desktop, clipboard or global keystrokes.
[CmdletBinding()]
param([Parameter(Mandatory)][string]$Installer, [Parameter(Mandatory)][string]$Output)
$ErrorActionPreference = 'Stop'
if ($env:GITHUB_ACTIONS -ne 'true' -or !$IsWindows -or ![Environment]::Is64BitProcess) {
    throw 'Requires a disposable Windows Actions runner and x64 PowerShell 7'
}
$dir = Join-Path $env:LOCALAPPDATA 'Programs\Coda'
$desk = Join-Path ([Environment]::GetFolderPath('Desktop')) 'Coda.lnk'
$menu = Join-Path ([Environment]::GetFolderPath('Programs')) 'Coda.lnk'
$key = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\FeoEarth.Coda'
foreach ($p in @($dir, "$dir.previous", "$dir.next", "$dir.rollback", "$env:LOCALAPPDATA\Coda",
                  $key, 'HKCU:\Software\Classes\Applications\Coda.exe', $desk, $menu, $Output)) {
    if (Test-Path -LiteralPath $p) { throw "Not a fresh environment, refusing to touch $p" }
}
New-Item -ItemType Directory -Path $Output | Out-Null
$defaultDir = $dir
$parent = Join-Path $env:RUNNER_TEMP ("Coda 安装 " + [guid]::NewGuid())
New-Item -ItemType Directory -Path $parent | Out-Null
$dir = Join-Path $parent 'Coda'
$sentinel = Join-Path $parent 'keep.txt'
Set-Content -LiteralPath $sentinel -Value 'keep'
Add-Type -AssemblyName System.Drawing
Add-Type @'
using System;
using System.Text;
using System.Runtime.InteropServices;
public static class SetupWindow {
    public delegate bool Visit(IntPtr w, IntPtr state);
    [DllImport("user32")] static extern bool EnumChildWindows(IntPtr w, Visit f, IntPtr state);
    [DllImport("user32")] static extern int GetWindowThreadProcessId(IntPtr w, out int id);
    [DllImport("user32")] static extern bool IsWindowVisible(IntPtr w);
    [DllImport("user32", CharSet=CharSet.Unicode)] static extern IntPtr SendMessage(IntPtr w, int m, IntPtr a, StringBuilder text);
    [DllImport("user32")] static extern IntPtr SendMessageW(IntPtr w, int m, IntPtr a, IntPtr b);
    [DllImport("user32")] static extern bool PostMessageW(IntPtr w, int m, IntPtr a, IntPtr b);
    [DllImport("user32")] public static extern IntPtr GetDlgItem(IntPtr w, int id);
    [DllImport("user32")] public static extern bool GetWindowRect(IntPtr w, [Out] int[] r);
    [DllImport("user32")] public static extern bool PrintWindow(IntPtr w, IntPtr dc, uint flags);
    public static IntPtr Match(IntPtr parent, int pid, string text) {
        IntPtr found = IntPtr.Zero;
        EnumChildWindows(parent, (w, _) => {
            int id;
            GetWindowThreadProcessId(w, out id);
            if (id != pid || !IsWindowVisible(w)) return true;
            if (text != null) {
                StringBuilder buffer = new StringBuilder(256);
                SendMessage(w,13,(IntPtr)256,buffer);
                if (!buffer.ToString().Contains(text)) return true;
            }
            found=w;
            return false;
        },IntPtr.Zero);
        return found;
    }
    public static void SetPath(IntPtr w, string path) {
        if (SendMessage(w,12,IntPtr.Zero,new StringBuilder(path)) == IntPtr.Zero)
            throw new Exception("Cannot change install location");
    }
    public static void Click(IntPtr w) {
        if (w == IntPtr.Zero || !PostMessageW(w,0x00F5,IntPtr.Zero,IntPtr.Zero))
            throw new Exception("Cannot click setup button");
    }
    public static bool Checked(IntPtr w) {
        return SendMessageW(w,0x00F0,IntPtr.Zero,IntPtr.Zero) == (IntPtr)1;
    }
}
'@
function Wait-Control([string]$text) {
    for ($i = 0; $i -lt 270; $i++) {
        if ($app.HasExited) { throw "Setup exited before $text" }
        $w = [SetupWindow]::Match(0,$app.Id,$null)
        if ($w -ne [IntPtr]::Zero) {
            $c = [SetupWindow]::Match($w,$app.Id,$text)
            if ($c -ne [IntPtr]::Zero) { $script:dialog = $w; return $c }
        }
        Start-Sleep -Milliseconds 100
    }
    if ($w -ne [IntPtr]::Zero) { $script:dialog = $w; Save-Window error }
    if (Test-Path "$dir\coda-install.marker") { Write-Host "Application files installed" }
    throw "Setup control unavailable: $text"
}
function Save-Window([string]$name) {
    Start-Sleep -Milliseconds 400
    $rect = [int[]]::new(4)
    if (![SetupWindow]::GetWindowRect($dialog,$rect)) { throw 'Missing installer' }
    $w = $rect[2]-$rect[0]
    $h = $rect[3]-$rect[1]
    $image = [Drawing.Bitmap]::new($w,$h)
    try {
        $g = [Drawing.Graphics]::FromImage($image)
        $dc = $g.GetHdc()
        try { if (![SetupWindow]::PrintWindow($dialog,$dc,2)) { throw 'Capture failed' } }
        finally { $g.ReleaseHdc($dc); $g.Dispose() }
        $image.Save("$Output\$name.png",[Drawing.Imaging.ImageFormat]::Png)
        Write-Host "setup $name $w x $h"
    } finally { $image.Dispose() }
}
function Click-Button([int]$id) {
    Start-Sleep -Milliseconds 350
    [SetupWindow]::Click([SetupWindow]::GetDlgItem($dialog,$id))
}
function Clear-Check([IntPtr]$control) {
    if (![SetupWindow]::Checked($control)) { throw 'Expected checked option' }
    [SetupWindow]::Click($control)
    Start-Sleep -Milliseconds 300
    if ([SetupWindow]::Checked($control)) { throw 'Option did not change' }
}
function Wait-Exit {
    if (!$app.WaitForExit(30000) -or $app.ExitCode -ne 0) { throw 'Setup failed' }
}

$gate = [Threading.Mutex]::new($false, 'Local\FeoEarth.Coda.Running')
try {
    $app = Start-Process $Installer -PassThru
    $null = Wait-Control '仍在运行'
    Save-Window busy
} finally { $gate.Dispose() }
Click-Button 4 # IDRETRY
$check = Wait-Control '在桌面显示'
$null = Wait-Control '浏览'
Save-Window setup
[SetupWindow]::SetPath((Wait-Control (Split-Path $defaultDir)), $parent)
$null = Wait-Control $parent
Save-Window custom
Clear-Check $check
Click-Button 1
$null = Wait-Control '以下许可条款'
Save-Window license
Click-Button 3 # back
$null = Wait-Control $parent
if ([SetupWindow]::Checked((Wait-Control '在桌面显示'))) { throw 'Lost choice on back' }
Click-Button 1
$null = Wait-Control '以下许可条款'
$null = Wait-Control '同意并安装'
Click-Button 1
$run = Wait-Control '现在打开'
Save-Window complete
Clear-Check $run
Click-Button 1
Wait-Exit
if ((Test-Path $desk) -or !(Test-Path $menu) -or !(Test-Path "$dir\coda-install.marker")) {
    throw 'Incorrect shortcut selection'
}
function Assert-Location {
    if ((Get-ItemPropertyValue $key InstallLocation) -ne $dir -or
        (Test-Path $defaultDir) -or !(Test-Path "$dir\Coda.exe") -or
        (Get-Content -LiteralPath $sentinel) -ne 'keep') { throw 'Incorrect install location' }
}
Assert-Location
$app = Start-Process $Installer -PassThru
$null = Wait-Control '重新安装 Coda'
$null = Wait-Control $dir
if ([SetupWindow]::Match($dialog,$app.Id,'浏览') -ne [IntPtr]::Zero) { throw 'Repair can change location' }
Save-Window repair
if ([SetupWindow]::Checked((Wait-Control '在桌面显示'))) { throw 'Forgot shortcut choice' }
Click-Button 2
if (!$app.WaitForExit(10000) -or !(Test-Path "$dir\coda-install.marker")) { throw 'Cancel failed' }
# Reject a junction inside the installation before moving or deleting the tree.
$outside = Join-Path $parent 'outside'
New-Item -ItemType Directory -Path $outside | Out-Null
Set-Content -LiteralPath "$outside\personal.txt" -Value 'keep'
$junction = Join-Path $dir 'linked'
New-Item -ItemType Junction -Path $junction -Target $outside | Out-Null
$app = Start-Process $Installer -ArgumentList '/S' -PassThru
if (!$app.WaitForExit(30000) -or $app.ExitCode -eq 0 -or
    !(Test-Path $junction) -or (Get-Content -LiteralPath "$outside\personal.txt") -ne 'keep') {
    throw 'Unsafe junction handling'
}
[IO.Directory]::Delete($junction)
Remove-Item -LiteralPath "$outside\personal.txt"
Remove-Item -LiteralPath $outside
Assert-Location
$app = Start-Process $Installer -ArgumentList "/S /INAPP /D=$defaultDir" -PassThru
Wait-Exit
Assert-Location
if (!(Test-Path "$dir.rollback\Coda.exe")) { throw 'Missing custom backup' }
$app = Start-Process $Installer -ArgumentList '/S /INAPP /RESTORE' -PassThru
Wait-Exit
Assert-Location
if (Test-Path "$dir.rollback") { throw 'Restore left a backup' }
# Use NSIS direct mode to keep the uninstaller PID and limit capture to the process we started.
$copy = Join-Path $env:RUNNER_TEMP ("remove-" + [guid]::NewGuid() + '.exe')
Copy-Item -LiteralPath "$dir\Uninstall.exe" -Destination $copy
$app = Start-Process $copy -ArgumentList "_?=$dir" -PassThru
$null = Wait-Control '卸载 Coda？'
Save-Window remove
Click-Button 1
$null = Wait-Control '已卸载 Coda'
Save-Window removed
Click-Button 1
Wait-Exit
if ((Test-Path $menu) -or (Test-Path $key) -or (Test-Path "$dir\coda-install.marker")) {
    throw 'Incorrect uninstall registration or shortcut cleanup'
}
Remove-Item -LiteralPath $copy -Force
if (Test-Path $dir) { throw 'Application directory not removed' }
if ((Get-Content -LiteralPath $sentinel) -ne 'keep') { throw 'Parent directory damaged' }
Remove-Item -LiteralPath $sentinel
Remove-Item -LiteralPath $parent
Write-Host 'Interactive setup checks passed'
