# CONNECT — Windows media bridge (notifications-media-calls.md §2, "Windows: SMTC").
#
# Runs under Windows PowerShell 5.1, which ships with every Windows 10/11 and can load WinRT types (PowerShell 7
# cannot). Reads GlobalSystemMediaTransportControlsSessionManager — what Spotify, browsers and most players publish
# to the Windows media flyout — and talks to the daemon over stdio:
#   stdout: one JSON object per line   {"t":"sessions",...} | {"t":"art",...} | {"t":"result",...} | {"t":"error",...}
#   stdin:  one JSON command per line  {"seq":1,"id":"Spotify.exe","action":"PAUSE","positionMs":0}
# It exits when stdin closes (the daemon went away). It never writes titles into error messages.
$ErrorActionPreference = 'Stop'
$utf8 = New-Object System.Text.UTF8Encoding($false)
[Console]::OutputEncoding = $utf8
[Console]::InputEncoding = $utf8

Add-Type -AssemblyName System.Runtime.WindowsRuntime
$null = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager, Windows.Media.Control, ContentType = WindowsRuntime]
$null = [Windows.Storage.Streams.IRandomAccessStreamWithContentType, Windows.Storage.Streams, ContentType = WindowsRuntime]

$asTaskGeneric = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
        $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'
    })[0]

function Await($op, [Type]$type) {
    $task = $asTaskGeneric.MakeGenericMethod($type).Invoke($null, @($op))
    if (-not $task.Wait(5000)) { throw 'WinRT call timed out' }
    $task.Result
}

function Emit($obj) {
    [Console]::Out.WriteLine(($obj | ConvertTo-Json -Compress -Depth 5))
    [Console]::Out.Flush()
}

$managerType = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager]
$propsType = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionMediaProperties]
$manager = Await ($managerType::RequestAsync()) $managerType

# Session ids: the AppUserModelID, with #n for a second session from the same app (two browser tabs).
function Get-Sessions {
    $seen = @{}
    $out = @()
    foreach ($s in $manager.GetSessions()) {
        $app = $s.SourceAppUserModelId
        $n = 0
        if ($seen.ContainsKey($app)) { $n = $seen[$app] + 1 }
        $seen[$app] = $n
        $id = if ($n -eq 0) { $app } else { "$app#$n" }
        $out += , @($id, $s)
    }
    , $out
}

function Find-Session($id) {
    foreach ($pair in (Get-Sessions)) { if ($pair[0] -eq $id) { return $pair[1] } }
    $manager.GetCurrentSession()
}

$artSent = @{}     # session id -> track key whose artwork was sent
$artTries = @{}    # track key -> attempts (players attach the thumbnail a moment after the title)

function Send-Art($id, $key, $props) {
    if ($artSent[$id] -eq $key) { return }
    $tries = [int]$artTries[$key]
    if ($tries -ge 6) { return }
    $artTries[$key] = $tries + 1
    if ($null -eq $props.Thumbnail) { return }
    $stream = Await ($props.Thumbnail.OpenReadAsync()) ([Windows.Storage.Streams.IRandomAccessStreamWithContentType])
    try {
        if ($stream.Size -eq 0 -or $stream.Size -gt 4MB) { return }
        $net = [System.IO.WindowsRuntimeStreamExtensions]::AsStreamForRead($stream)
        $ms = New-Object System.IO.MemoryStream
        $net.CopyTo($ms)
        Emit @{ t = 'art'; id = $id; key = $key; data = [Convert]::ToBase64String($ms.ToArray()) }
        $artSent[$id] = $key
    } finally {
        $stream.Dispose()
    }
}

function Get-Snapshot {
    $current = $manager.GetCurrentSession()
    $currentApp = if ($null -ne $current) { $current.SourceAppUserModelId } else { $null }
    $currentId = $null
    $list = @()
    foreach ($pair in (Get-Sessions)) {
        $id = $pair[0]; $s = $pair[1]
        $props = Await ($s.TryGetMediaPropertiesAsync()) $propsType
        $tl = $s.GetTimelineProperties()
        $pb = $s.GetPlaybackInfo()
        $c = $pb.Controls
        $rate = 1.0
        if ($null -ne $pb.PlaybackRate) { $rate = [double]$pb.PlaybackRate }
        $list += [ordered]@{
            id = $id; app = $s.SourceAppUserModelId
            title = $props.Title; artist = $props.Artist; album = $props.AlbumTitle
            status = [string]$pb.PlaybackStatus
            positionMs = [long]($tl.Position - $tl.StartTime).TotalMilliseconds
            durationMs = [long]($tl.EndTime - $tl.StartTime).TotalMilliseconds
            updatedAt = $tl.LastUpdatedTime.ToUnixTimeMilliseconds()
            rate = $rate
            canPlay = $c.IsPlayEnabled; canPause = $c.IsPauseEnabled; canToggle = $c.IsPlayPauseToggleEnabled
            canNext = $c.IsNextEnabled; canPrev = $c.IsPreviousEnabled; canSeek = $c.IsPlaybackPositionEnabled
        }
        if ($null -eq $currentId -and $s.SourceAppUserModelId -eq $currentApp) { $currentId = $id }
        try { Send-Art $id ("{0}|{1}|{2}" -f $props.Title, $props.Artist, $props.AlbumTitle) $props } catch { Emit @{ t = 'error'; what = 'art'; message = $_.Exception.GetType().Name } }
    }
    @{ t = 'sessions'; current = $currentId; sessions = $list }
}

function Invoke-MediaCommand($line) {
    $cmd = $line | ConvertFrom-Json
    $s = Find-Session $cmd.id
    $ok = $false
    if ($null -ne $s) {
        $ok = switch ($cmd.action) {
            'PLAY' { Await ($s.TryPlayAsync()) ([bool]) }
            'PAUSE' { Await ($s.TryPauseAsync()) ([bool]) }
            'TOGGLE' { Await ($s.TryTogglePlayPauseAsync()) ([bool]) }
            'NEXT' { Await ($s.TrySkipNextAsync()) ([bool]) }
            'PREV' { Await ($s.TrySkipPreviousAsync()) ([bool]) }
            'SEEK' { Await ($s.TryChangePlaybackPositionAsync(([long]$cmd.positionMs) * 10000 + $s.GetTimelineProperties().StartTime.Ticks)) ([bool]) }
            default { $false }
        }
    }
    Emit @{ t = 'result'; seq = $cmd.seq; ok = [bool]$ok }
}

Emit @{ t = 'hello'; version = 1; ps = $PSVersionTable.PSVersion.ToString() }
$stdin = [Console]::In
$pending = $stdin.ReadLineAsync()
$last = ''
while ($true) {
    # Wake for a command at once, otherwise look at the OS state twice a second. Only changes are written.
    if ($pending.Wait(500)) {
        $line = $pending.Result
        if ($null -eq $line) { break }
        try { Invoke-MediaCommand $line } catch { Emit @{ t = 'error'; what = 'command'; message = $_.Exception.GetType().Name } }
        $pending = $stdin.ReadLineAsync()
    }
    try {
        $json = (Get-Snapshot) | ConvertTo-Json -Compress -Depth 5
        if ($json -ne $last) {
            [Console]::Out.WriteLine($json)
            [Console]::Out.Flush()
            $last = $json
        }
    } catch {
        Emit @{ t = 'error'; what = 'snapshot'; message = $_.Exception.GetType().Name }
    }
}
