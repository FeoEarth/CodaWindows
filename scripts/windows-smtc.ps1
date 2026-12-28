# SPDX-License-Identifier: AGPL-3.0-or-later
# Windows PowerShell 5.1 observer for SmtcTest. Never control another session.
param(
    [Parameter(Mandatory=$true)][string]$Title,
    [Parameter(Mandatory=$true)][ValidateSet('present','absent')][string]$Cover
)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Runtime.WindowsRuntime
Add-Type -AssemblyName System.Drawing
$managerType = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager,Windows.Media.Control,ContentType=WindowsRuntime]
$propertiesType = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionMediaProperties,Windows.Media.Control,ContentType=WindowsRuntime]
$streamType = [Windows.Storage.Streams.IRandomAccessStreamWithContentType,Windows.Storage.Streams,ContentType=WindowsRuntime]
$asTask = [System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
    $_.Name -eq 'AsTask' -and $_.IsGenericMethod -and $_.GetParameters().Count -eq 1 -and
    $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'
} | Select-Object -First 1
function Read-Operation($operation, [type]$resultType) {
    $task = $asTask.MakeGenericMethod($resultType).Invoke($null, @($operation))
    if (!$task.Wait(4000)) { throw 'WinRT operation timed out' }
    return $task.Result
}

$id = 'FeoEarth.Coda'
$name = Get-ItemPropertyValue -LiteralPath "HKCU:\Software\Classes\AppUserModelId\$id" -Name DisplayName
if ($name -ne 'Coda') { throw 'Incorrect shell display name' }
$manager = Read-Operation ($managerType::RequestAsync()) $managerType
$until = [DateTime]::UtcNow.AddSeconds(12)
do {
    foreach ($session in $manager.GetSessions()) {
        if ($session.SourceAppUserModelId -ne $id) { continue }
        $props = Read-Operation ($session.TryGetMediaPropertiesAsync()) $propertiesType
        if ($props.Title -ne $Title) { continue }
        if ($null -eq $props.Thumbnail) {
            if ($Cover -eq 'absent') { exit 0 }
        } elseif ($Cover -eq 'present') {
            $stream = Read-Operation ($props.Thumbnail.OpenReadAsync()) $streamType
            $reader = [IO.WindowsRuntimeStreamExtensions]::AsStreamForRead($stream)
            try {
                $image = [Drawing.Image]::FromStream($reader)
                try {
                    if ($image.Width -gt 0 -and $image.Height -gt 0) { exit 0 }
                } finally { $image.Dispose() }
            } finally { $reader.Dispose() }
        }
    }
    Start-Sleep -Milliseconds 150
} while ([DateTime]::UtcNow -lt $until)
throw "No matching Coda session with thumbnail $Cover"
