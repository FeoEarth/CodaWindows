# Run only as a fresh interactive Windows x64 test user.
[CmdletBinding()]
param(
    [Parameter(Mandatory=$true)][string]$Installer,
    [Parameter(Mandatory=$true)][string]$Portable,
    [string]$PreviousInstaller
)
$ErrorActionPreference = 'Stop'
$homeDir = Join-Path $env:LOCALAPPDATA 'Programs\Coda'
$data = Join-Path $env:LOCALAPPDATA 'Coda'
$uninstall = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\FeoEarth.Coda'
$desktopLink = Join-Path ([Environment]::GetFolderPath('Desktop')) 'Coda.lnk'
$handler = 'HKCU:\Software\Classes\Applications\Coda.exe'
if (-not [Environment]::Is64BitProcess) { throw 'Use x64 PowerShell' }
foreach ($p in @($homeDir, "$homeDir.previous", "$homeDir.next", "$homeDir.rollback", $data, $uninstall, $handler,
                 $desktopLink,
                 (Join-Path ([Environment]::GetFolderPath('Programs')) 'Coda.lnk'))) {
    if (Test-Path -LiteralPath $p) { throw "Use a fresh test user. Refusing to touch $p" }
}

function Invoke-Setup([string]$file, [string]$flags = '/S') {
    $proc = Start-Process -FilePath $file -ArgumentList $flags -PassThru -Wait
    if ($proc.ExitCode -ne 0) { throw "Setup failed with code $($proc.ExitCode)" }
}

function Test-Payload([string]$dir) {
    $manifest = Join-Path $dir 'payload.sha256'
    foreach ($line in Get-Content -LiteralPath $manifest -Encoding UTF8) {
        if ($line -notmatch '^([a-f0-9]{64})  \./(.+)$') { throw 'Invalid payload manifest' }
        $file = Join-Path $dir $Matches[2]
        if ((Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash -ne $Matches[1]) {
            throw "Mismatch in $file"
        }
    }
    foreach ($tool in 'ffmpeg','ffprobe') {
        & "$dir\bin\$tool.exe" -version | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "$tool failed" }
    }
    # The VM owns the media session, even in a portable build.
    foreach ($app in 'Coda.exe','runtime\bin\CodaVM.exe') {
        $version = [Diagnostics.FileVersionInfo]::GetVersionInfo((Join-Path $dir $app))
        if ($version.ProductName -ne 'Coda' -or $version.FileDescription -ne 'Coda' -or
            $version.OriginalFilename -ne [IO.Path]::GetFileName($app)) {
            throw "Missing Coda shell identity in $app"
        }
    }
    # Exercise both CLIs in the actual extraction path, including all shared
    # codecs. Make a short mono WAV and compare its decoded samples before
    # and after a lossless FLAC round trip.
    $tmp = Join-Path $env:TEMP ("Coda media " + [guid]::NewGuid())
    New-Item -ItemType Directory -Path $tmp | Out-Null
    try {
        $wav = Join-Path $tmp 'sample.wav'
        $flac = Join-Path $tmp 'sample.flac'
        $w = [IO.BinaryWriter]::new([IO.File]::Create($wav))
        try {
            $w.Write([Text.Encoding]::ASCII.GetBytes('RIFF'))
            $w.Write([int] (36 + 16000))
            $w.Write([Text.Encoding]::ASCII.GetBytes('WAVEfmt '))
            $w.Write([int] 16)
            $w.Write([int16] 1)
            $w.Write([int16] 1)
            $w.Write([int] 16000)
            $w.Write([int] 32000)
            $w.Write([int16] 2)
            $w.Write([int16] 16)
            $w.Write([Text.Encoding]::ASCII.GetBytes('data'))
            $w.Write([int] 16000)
            for ($i = 0; $i -lt 8000; $i++) { $w.Write([int16](8000 * [Math]::Sin($i * 0.2))) }
        } finally { $w.Dispose() }
        & "$dir\bin\ffmpeg.exe" -nostdin -v error -xerror -i $wav -c:a flac $flac
        if ($LASTEXITCODE) { throw 'FLAC encode failed' }
        $codec = & "$dir\bin\ffprobe.exe" -v error -show_entries stream=codec_name -of default=nw=1:nk=1 $flac
        if ($LASTEXITCODE -or $codec -ne 'flac') { throw 'FLAC probe failed' }
        foreach ($source in $wav,$flac) {
            & "$dir\bin\ffmpeg.exe" -nostdin -v error -xerror -i $source -ar 48000 -ac 2 -f f32le "$source.pcm"
            if ($LASTEXITCODE -or (Get-Item "$source.pcm").Length -ne 192000) { throw 'PCM output size mismatch' }
        }
        if ((Get-FileHash "$wav.pcm").Hash -ne (Get-FileHash "$flac.pcm").Hash) { throw 'PCM samples differ' }
        Write-Host 'WAV/FLAC round trip and stereo float PCM match'
    } finally { Remove-Item -LiteralPath $tmp -Recurse -Force }
}

function Get-LaunchEventCount([string]$event) {
    $log = Join-Path $data 'logs\coda.log'
    if (-not (Test-Path -LiteralPath $log)) { return 0 }
    return @(Select-String -Path $log -Pattern ('  ' + [regex]::Escape($event) + '$')).Count
}

function Test-Launch([string]$dir) {
    $exe = Join-Path $dir 'Coda.exe'
    $ready = Get-LaunchEventCount 'window.ready'
    $closed = Get-LaunchEventCount 'shutdown'
    $app = Start-Process -FilePath $exe -WorkingDirectory $env:TEMP -PassThru
    # A launcher reporting a native startup error can stay alive indefinitely.
    # Require a new application event instead of treating a live process as success.
    for ($tick=0; $tick -lt 90; $tick++) {
        if ($app.HasExited) { throw "Exited during startup. Inspect $data\logs\coda.log" }
        if ((Get-LaunchEventCount 'window.ready') -gt $ready) { break }
        Start-Sleep -Milliseconds 500
    }
    if ((Get-LaunchEventCount 'window.ready') -le $ready) { throw 'Main window did not initialize' }
    Write-Host 'Main window reached window.ready'
    Start-Sleep -Seconds 2
    $quit = Start-Process -FilePath $exe -ArgumentList '--quit' -PassThru
    if (-not $quit.WaitForExit(30000) -or $quit.ExitCode -ne 0 -or
        -not $app.WaitForExit(30000) -or $app.ExitCode -ne 0) {
        throw "Single-instance quit failed (primary exited: $($app.HasExited), secondary exited: $($quit.HasExited)). Exit manually before cleanup."
    }
    if ((Get-LaunchEventCount 'shutdown') -le $closed) { throw 'Application shutdown not recorded' }
    Write-Host 'Single-instance quit and shutdown passed'
}

$work = Join-Path $env:TEMP ("Coda " + [char]0x97F3 + [char]0x4E50 + ' ' + [guid]::NewGuid())
Expand-Archive -LiteralPath $Portable -DestinationPath $work
Test-Payload $work
# Only the disposable, writable portable tree is used for this cache check.
$archive = Join-Path $work 'runtime\coda-desktop.jsa'
$created = $false
$cancel = [System.Threading.EventWaitHandle]::new(
    $true, [System.Threading.EventResetMode]::ManualReset, 'Local\FeoEarth.Coda.Archive', [ref]$created)
try {
    if (-not $created) { throw 'Another archive job is active' }
    Test-Launch $work
    if ((Test-Path -LiteralPath $archive) -or
        (Get-ChildItem -LiteralPath (Join-Path $work 'runtime') -Filter 'cds-*')) {
        throw 'Cancelled archive job left an archive or temporary files'
    }
} finally { $cancel.Dispose() }
# A cancelled attempt must not prevent training on the next launch.
Test-Launch $work
# Force -Xshare:on in the probe so a silent fallback cannot pass this test.
if (!(Test-Path -LiteralPath $archive -PathType Leaf)) { throw 'Missing desktop class archive' }
$testVM = Join-Path $work 'runtime\bin\CodaVM.exe'
$argsCDS = '-Xshare:on -XX:+UseG1GC -XX:+VerifySharedSpaces -XX:SharedArchiveFile=runtime\coda-desktop.jsa -cp app\* -version'
$probe = Start-Process -FilePath $testVM -WorkingDirectory $work -ArgumentList $argsCDS -Wait -PassThru
if ($probe.ExitCode -ne 0) { throw 'Desktop class archive is unusable' }
$cacheHash = (Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash
Test-Launch $work
if ((Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash -ne $cacheHash) {
    throw 'Warm launch rewrote the desktop class archive'
}
if ($PreviousInstaller) { Invoke-Setup $PreviousInstaller } else { Invoke-Setup $Installer }
if (-not (Test-Path $uninstall)) { throw 'Missing uninstall registration' }
New-Item -Force -ItemType Directory -Path $data | Out-Null
$marker = Join-Path $data 'retention-test.txt'
$id = [guid]::NewGuid().ToString()
Set-Content -LiteralPath $marker -Value $id
Set-Content -LiteralPath "$homeDir\app\obsolete.test" -Value 'old'
# This is the shortcut created above, on a previously empty test desktop.
if (!(Test-Path $desktopLink)) { throw 'Fresh install did not create a shortcut' }
Remove-Item -LiteralPath $desktopLink
Invoke-Setup $Installer '/S /INAPP'
if (Test-Path $desktopLink) { throw 'Upgrade recreated a removed shortcut' }
if (-not (Test-Path "$homeDir.rollback\app\obsolete.test")) { throw 'Missing rollback backup' }
if ((Get-Content -LiteralPath $marker) -ne $id -or (Test-Path "$homeDir\app\obsolete.test")) {
    throw 'Upgrade retention or cleanup failure'
}
Test-Payload $homeDir
if ((Get-FileHash "$work\payload.sha256").Hash -ne (Get-FileHash "$homeDir\payload.sha256").Hash) {
    throw 'Installer and portable payloads differ'
}
if (-not (Test-Path "$handler\shell\open\command")) { throw 'Missing Open With registration' }
Test-Launch $homeDir
Invoke-Setup $Installer '/S /INAPP /RESTORE'
if (-not (Test-Path "$homeDir\app\obsolete.test") -or (Test-Path "$homeDir.rollback") -or
    (Get-Content -LiteralPath $marker) -ne $id) { throw 'Rollback failed' }
# Verify that a different user-owned shortcut with the same name survives.
$shell = New-Object -ComObject WScript.Shell
$link = $shell.CreateShortcut($desktopLink)
$link.TargetPath = "$env:WINDIR\System32\notepad.exe"
$link.Save()
$shortcutHash = (Get-FileHash $desktopLink).Hash
Invoke-Setup $Installer
Test-Payload $homeDir
Invoke-Setup "$homeDir\Uninstall.exe"
if ((Get-Content -LiteralPath $marker) -ne $id -or (Test-Path $homeDir) -or
    (Test-Path $uninstall) -or (Test-Path $handler)) { throw 'Uninstall retention or cleanup failure' }
if ((Get-FileHash $desktopLink).Hash -ne $shortcutHash) { throw 'Unrelated shortcut changed' }
Remove-Item -LiteralPath $desktopLink
Write-Host 'Shortcut preservation and upgrade choice passed'
Remove-Item -LiteralPath $work -Force -Recurse
Write-Host "Smoke checks passed; review retained test data at $data"
