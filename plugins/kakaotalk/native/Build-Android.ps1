#requires -Version 5.1
[CmdletBinding()]
param([string]$GoPath = 'go')
$ErrorActionPreference = 'Stop'
$compiler = (Get-Command $GoPath -ErrorAction Stop).Source
if (-not $env:ANDROID_HOME -or -not (Test-Path -LiteralPath $env:ANDROID_HOME)) {
    throw 'ANDROID_HOME must refer to the existing Android SDK.'
}
$oldPath = $env:PATH
Push-Location $PSScriptRoot
try {
    $env:PATH = (Split-Path -Parent $compiler) + [IO.Path]::PathSeparator + $oldPath
    $binding = & $compiler tool -n gobind
    if ($LASTEXITCODE -ne 0) { throw 'The pinned gobind tool is unavailable.' }
    $env:PATH = (Split-Path -Parent $binding.Trim()) + [IO.Path]::PathSeparator + $env:PATH
    New-Item -ItemType Directory -Force -Path '../libs' | Out-Null
    & $compiler tool gomobile bind '-trimpath' '-target=android/arm64' '-androidapi=30' '-ldflags=-s -w -extldflags=-Wl,-z,max-page-size=16384' '-javapkg=com.anezium.rokidbus.plugin.kakaotalk.nativebridge' -o '../libs/kakaotalk-engine.aar' './mobile'
    if ($LASTEXITCODE -ne 0) { throw 'Android native engine compilation failed.' }
} finally {
    Pop-Location
    $env:PATH = $oldPath
}
