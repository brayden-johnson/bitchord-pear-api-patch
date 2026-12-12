<#
.SYNOPSIS
  Overlays the Pear-compatible API onto a BitChord Desktop Revived source tree.

.PARAMETER Source
  Root of an upstream checkout (the folder holding settings.gradle.kts).

.PARAMETER UpdateRepository
  Optional "owner/name". Points the in-app updater at that repository's releases instead of
  upstream's, so updating from inside the app keeps the patch. Leave empty for local builds.
#>
param(
    [Parameter(Mandatory)] [string] $Source,
    [string] $UpdateRepository = ""
)
$ErrorActionPreference = "Stop"

$desktop = Join-Path $Source "desktopApp/src/main/kotlin/com/music/bitchord/desktop"
if (-not (Test-Path (Join-Path $desktop "Main.kt"))) { throw "Not a BitChord Desktop source tree: $Source" }

# 1. The API itself: one self-contained file.
Copy-Item (Join-Path $PSScriptRoot "PearCompatApi.kt") $desktop -Force

# 2. The single hook: start the API right after the process-owned playback service exists.
$main = Join-Path $desktop "Main.kt"
$text = [IO.File]::ReadAllText($main)
if ($text -notmatch "PearCompatApi\.start") {
    $anchor = [regex] '(?m)^(?<indent>[ \t]*)val playbackService = DesktopPlaybackService\((?<args>[^)]*)\)[ \t]*\r?$'
    $found = $anchor.Matches($text)
    if ($found.Count -ne 1) {
        throw "Hook anchor 'val playbackService = DesktopPlaybackService(...)' found $($found.Count) times in Main.kt; upstream changed startup, update apply-patch.ps1."
    }
    $m = $found[0]
    $persistence = $m.Groups["args"].Value.Trim()
    if (-not $persistence) { throw "DesktopPlaybackService() no longer takes the persistence object; update the hook." }
    $eol = if ($m.Value.EndsWith("`r")) { "`r`n" } else { "`n" }
    $hook = "$($m.Groups['indent'].Value)PearCompatApi.start(playbackService, $persistence) // pear-api patch$eol"
    # Insert as its own line, just after the anchor line's newline.
    $text = $text.Insert([Math]::Min($m.Index + $m.Value.Length + 1, $text.Length), $hook)
    [IO.File]::WriteAllText($main, $text)
}

# 3. Optional: send the in-app updater to the patched releases.
if ($UpdateRepository) {
    $checker = Join-Path $desktop "DesktopUpdateChecker.kt"
    $c = [IO.File]::ReadAllText($checker)
    $pattern = 'const val REPOSITORY = "[^"]+"'
    if ($c -notmatch $pattern) { throw "Updater REPOSITORY constant not found; in-app updates would install unpatched builds." }
    [IO.File]::WriteAllText($checker, ($c -replace $pattern, "const val REPOSITORY = `"$UpdateRepository`""))
}

Write-Host "Pear API patch applied to $Source"
