<#
.SYNOPSIS
  Calls each Pear-compatible endpoint on a running BitChord and reports what came back.
  Works against real Pear Desktop too, which makes it handy for comparing the two.

.PARAMETER Token
  A bearer token from POST /auth/{id}. Omit when the server runs with auth NONE, or pass
  -ClientId to request one (BitChord will ask you to Allow it).

.PARAMETER Mutate
  Also exercises the write endpoints (play/pause, volume, queue edits). They change what's playing.
#>
param(
    [string] $BaseUrl = "http://127.0.0.1:26538",
    [string] $Token = "",
    [string] $ClientId = "",
    [switch] $Mutate
)
$ErrorActionPreference = "Stop"

if (-not $Token -and $ClientId) {
    $Token = (Invoke-RestMethod -Method Post "$BaseUrl/auth/$ClientId").accessToken
    Write-Host "token acquired for $ClientId"
}
$headers = @{}
if ($Token) { $headers.Authorization = "Bearer $Token" }

function Call-Api([string] $Method, [string] $Path, $Body = $null) {
    $req = @{ Method = $Method; Uri = "$BaseUrl/api/v1$Path"; Headers = $headers; UseBasicParsing = $true }
    if ($null -ne $Body) { $req.Body = ($Body | ConvertTo-Json -Compress); $req.ContentType = "application/json" }
    try {
        $r = Invoke-WebRequest @req
        $preview = if ($r.Content) { $r.Content.Substring(0, [Math]::Min(160, $r.Content.Length)) } else { "" }
        Write-Host ("{0,-6} {1,-22} {2}  {3}" -f $Method, $Path, $r.StatusCode, $preview)
        if ($r.Content) { return ($r.Content | ConvertFrom-Json) }
    } catch {
        $code = $_.Exception.Response.StatusCode.value__
        Write-Host ("{0,-6} {1,-22} {2}  FAILED" -f $Method, $Path, $code)
    }
}

Write-Host "--- reads"
$song = Call-Api GET "/song"
Call-Api GET "/song-info" | Out-Null
Call-Api GET "/like-state" | Out-Null
Call-Api GET "/shuffle" | Out-Null
Call-Api GET "/repeat-mode" | Out-Null
Call-Api GET "/volume" | Out-Null
Call-Api GET "/fullscreen" | Out-Null
$queue = Call-Api GET "/queue"
if ($queue) { "       queue items: $($queue.items.Count), selected: $(@($queue.items | ForEach-Object { $_.playlistPanelVideoRenderer.selected }).IndexOf($true))" }
Call-Api GET "/queue/next" | Out-Null
$search = Call-Api POST "/search" @{ query = "daft punk around the world" }
if ($search) { "       search top-level keys: $(($search.PSObject.Properties.Name) -join ', ')" }

if ($Mutate) {
    Write-Host "--- writes"
    Call-Api POST "/toggle-play" | Out-Null; Start-Sleep 1
    Call-Api POST "/toggle-play" | Out-Null
    $vol = (Call-Api GET "/volume").state
    Call-Api POST "/volume" @{ volume = 30 } | Out-Null; Start-Sleep -Milliseconds 300
    Call-Api GET "/volume" | Out-Null
    Call-Api POST "/toggle-mute" | Out-Null; Call-Api POST "/toggle-mute" | Out-Null
    Call-Api POST "/volume" @{ volume = $vol } | Out-Null
    Call-Api POST "/switch-repeat" @{ iteration = 1 } | Out-Null; Start-Sleep -Milliseconds 300
    Call-Api GET "/repeat-mode" | Out-Null
    Call-Api POST "/switch-repeat" @{ iteration = 2 } | Out-Null
    Call-Api POST "/go-forward" @{ seconds = 5 } | Out-Null
    Call-Api POST "/go-back" @{ seconds = 5 } | Out-Null
    # Rick Astley's videoId is a well-known, stable test id.
    Call-Api POST "/queue" @{ videoId = "dQw4w9WgXcQ"; insertPosition = "INSERT_AFTER_CURRENT_VIDEO" } | Out-Null; Start-Sleep 2
    $q = Call-Api GET "/queue"
    $at = @($q.items | ForEach-Object { $_.playlistPanelVideoRenderer.videoId }).IndexOf("dQw4w9WgXcQ")
    "       added track at index $at"
    if ($at -ge 0) { Call-Api DELETE "/queue/$at" | Out-Null }
    Call-Api POST "/search" @{ query = "x"; continuation = "not-a-real-token" } | Out-Null
}

Write-Host "--- websocket (3 s)"
$ws = [System.Net.WebSockets.ClientWebSocket]::new()
$wsUrl = ($BaseUrl -replace '^http', 'ws') + "/api/v1/ws" + $(if ($Token) { "?token=$Token" } else { "" })
$ws.ConnectAsync([Uri] $wsUrl, [Threading.CancellationToken]::None).Wait()
$buffer = [byte[]]::new(65536)
$deadline = (Get-Date).AddSeconds(3)
while ((Get-Date) -lt $deadline -and $ws.State -eq "Open") {
    $cts = [Threading.CancellationTokenSource]::new(1000)
    try {
        $res = $ws.ReceiveAsync([ArraySegment[byte]]::new($buffer), $cts.Token).GetAwaiter().GetResult()
        $msg = [Text.Encoding]::UTF8.GetString($buffer, 0, $res.Count)
        "       ws: " + $msg.Substring(0, [Math]::Min(140, $msg.Length))
    } catch { }
}
$ws.Dispose()
