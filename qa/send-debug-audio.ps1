<#
.SYNOPSIS
    Injects live microphone audio into Rokid Nexus phone-hub (debug build) via adb,
    either synthesized silently from text via Android TTS or pushed from a local audio file.

.EXAMPLE
    .\qa\send-debug-audio.ps1 -Text "Bonjour, qu'est-ce qu'il fait aujourd'hui ?" -Lang "fr-FR"
    .\qa\send-debug-audio.ps1 -File "C:\tmp\sample.wav"
    .\qa\send-debug-audio.ps1 -VirtualMic on
    .\qa\send-debug-audio.ps1 -Status
    .\qa\send-debug-audio.ps1 -Stop
#>
[CmdletBinding()]
param(
    [string]$Serial,
    [string]$Text,
    [string]$Lang,
    [string]$File,
    [ValidateSet("on", "off")]
    [string]$VirtualMic,
    [switch]$Status,
    [switch]$Stop,
    [double]$Rate = 1.0,
    [double]$Pitch = 1.0,
    [double]$Gain = 1.0,
    [int]$LeadSilenceMs = 200,
    [int]$TrailSilenceMs = 3000,
    [int]$FrameMs = 100,
    [int]$WaitMs = 15000,
    [switch]$NoWaitForLease,
    [int]$SampleRate = 16000,
    [int]$Channels = 1
)

$ErrorActionPreference = "Stop"

$pkg = "com.anezium.rokidbus.phone"
$component = "$pkg/.debugaudio.DebugAudioBroadcastReceiver"
$action = "$pkg.DEBUG_AUDIO"
$remoteDropDir = "/sdcard/Android/data/$pkg/cache/debug-audio"

function Quote-Posix {
    param([string]$Value)
    # Single-quote with '\'' escaping (no embedded double quotes).
    $escaped = $Value.Replace("'", "'\''")
    return "'$escaped'"
}

function Invoke-Adb {
    param([string[]]$AdbArgs)
    $full = @()
    if ($Serial) { $full += @("-s", $Serial) }
    $full += $AdbArgs
    & adb @full
    if ($LASTEXITCODE -ne 0) {
        throw "adb failed (exit $LASTEXITCODE): adb $($full -join ' ')"
    }
}

function Invoke-AdbShellUtf8 {
    param([string]$PosixCommand)
    $adbCmd = (Get-Command adb -ErrorAction Stop).Source
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $adbCmd
    $serialArg = if ($Serial) { "-s $Serial " } else { "" }
    $psi.Arguments = "${serialArg}shell sh"
    $psi.UseShellExecute = $false
    $psi.RedirectStandardInput = $true
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.StandardOutputEncoding = [System.Text.UTF8Encoding]::new($false)
    $psi.StandardErrorEncoding = [System.Text.UTF8Encoding]::new($false)

    $proc = New-Object System.Diagnostics.Process
    $proc.StartInfo = $psi
    [void]$proc.Start()
    $utf8NoBom = [System.Text.UTF8Encoding]::new($false)
    $writer = New-Object System.IO.StreamWriter($proc.StandardInput.BaseStream, $utf8NoBom)
    $writer.NewLine = "`n"
    $writer.WriteLine($PosixCommand)
    $writer.Flush()
    $writer.Close()

    $stderrTask = $proc.StandardError.ReadToEndAsync()
    $stdout = $proc.StandardOutput.ReadToEnd()
    $stderr = $stderrTask.GetAwaiter().GetResult()
    $proc.WaitForExit()

    if ($stderr) { Write-Warning $stderr.TrimEnd() }
    if ($proc.ExitCode -ne 0) {
        throw "adb shell sh failed (exit $($proc.ExitCode)): $stderr"
    }
    return [string]$stdout
}

function Invoke-DebugBroadcast {
    param([string[]]$BroadcastTokens)
    $quoted = $BroadcastTokens | ForEach-Object { Quote-Posix $_ }
    $shellCmd = "am broadcast " + ($quoted -join " ")
    $output = Invoke-AdbShellUtf8 $shellCmd
    if ($output) { Write-Output $output.TrimEnd() }
    if ($output -match '"ok"\s*:\s*false') {
        throw "Debug audio receiver rejected request: $($output.Trim())"
    }
    if ($output -notmatch 'result=-1' -or $output -notmatch '"ok"\s*:\s*true') {
        throw "Debug audio broadcast did not return result=-1 with ok=true (is phone-hub debug APK installed?): $($output.Trim())"
    }
}

$baseTokens = @("-n", $component, "-a", $action)

if ($Status) {
    Invoke-DebugBroadcast ($baseTokens + @("--es", "mode", "status"))
    exit 0
}

if ($Stop) {
    Invoke-DebugBroadcast ($baseTokens + @("--es", "mode", "stop"))
    exit 0
}

if ($VirtualMic) {
    $modeVal = if ($VirtualMic -eq "on") { "virtual_mic_on" } else { "virtual_mic_off" }
    Invoke-DebugBroadcast ($baseTokens + @("--es", "mode", $modeVal))
    exit 0
}

if ($Text -and $File) {
    throw "Specify either -Text or -File, not both."
}
if (-not $Text -and -not $File) {
    throw "Specify -Text, -File, -VirtualMic, -Status, or -Stop."
}

$waitBool = if ($NoWaitForLease) { "false" } else { "true" }
$commonExtras = @(
    "--ef", "gain", $Gain.ToString([System.Globalization.CultureInfo]::InvariantCulture),
    "--el", "lead_silence_ms", "$LeadSilenceMs",
    "--el", "trail_silence_ms", "$TrailSilenceMs",
    "--ei", "frame_ms", "$FrameMs",
    "--ez", "wait_for_lease", $waitBool,
    "--el", "wait_ms", "$WaitMs"
)

if ($Text) {
    $tokens = $baseTokens + @("--es", "mode", "tts", "--es", "text", $Text)
    if ($Lang) { $tokens += @("--es", "lang", $Lang) }
    $tokens += @(
        "--ef", "rate", $Rate.ToString([System.Globalization.CultureInfo]::InvariantCulture),
        "--ef", "pitch", $Pitch.ToString([System.Globalization.CultureInfo]::InvariantCulture)
    )
    $tokens += $commonExtras
    Invoke-DebugBroadcast $tokens
    exit 0
}

if (-not (Test-Path -LiteralPath $File -PathType Leaf)) {
    throw "Audio file not found or not a regular file: $File"
}
$resolved = (Resolve-Path -LiteralPath $File).Path
$leaf = Split-Path -Leaf $resolved
$safeLeaf = $leaf -replace '[^A-Za-z0-9._-]', '_'
if (-not $safeLeaf -or $safeLeaf -eq '.' -or $safeLeaf -eq '..') { $safeLeaf = "audio.wav" }

[void](Invoke-AdbShellUtf8 "mkdir -p $(Quote-Posix $remoteDropDir)")
Invoke-Adb @("push", $resolved, "$remoteDropDir/$safeLeaf")

$fileTokens = $baseTokens + @(
    "--es", "mode", "file",
    "--es", "file", $safeLeaf,
    "--ei", "sample_rate", "$SampleRate",
    "--ei", "channels", "$Channels"
) + $commonExtras
Invoke-DebugBroadcast $fileTokens
