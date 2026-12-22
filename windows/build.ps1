[CmdletBinding()]
param(
    [ValidateSet('x64','x86')][string]$Architecture='x64',
    [string]$Version='3.4.0',
    [string]$Cache=(Join-Path $env:LOCALAPPDATA 'LanRemoteBuild'),
    [switch]$Tests,
    [switch]$UnitTests,
    [switch]$HttpTests
)
$ErrorActionPreference='Stop'
$root=Split-Path $PSScriptRoot -Parent
New-Item -ItemType Directory -Force $Cache | Out-Null
$Cache=(Resolve-Path $Cache).Path

$previousPrefix = $env:TAILRTC_MBEDTLS_PREFIX
try {
    if ($Architecture -eq 'x86') {
        $env:TAILRTC_MBEDTLS_PREFIX = Join-Path $root 'tailrtc/.deps/mbedtls-min-x86'
    }
    & "$root/tailrtc/scripts/build_mbedtls_min.ps1" -Architecture $Architecture | Out-Host

    $webview = & "$PSScriptRoot/webview2.ps1" -Cache $Cache
    $build="$Cache/build-$Architecture"
    $platform=if ($Architecture -eq 'x86') {'Win32'} else {'x64'}
    $buildUnitTests=if($Tests -or $UnitTests){'ON'}else{'OFF'}
    $buildHttpTests=if($HttpTests){'ON'}else{'OFF'}
    & cmake -S "$root/windows" -B $build -A $platform `
        "-DLANREMOTE_BUILD_TESTS=$buildUnitTests" `
        "-DLANREMOTE_HTTP_TESTS=$buildHttpTests" `
        "-DLANREMOTE_WEBVIEW2=$($webview.Replace('\','/'))" `
        "-DLANREMOTE_VERSION=$Version" | Out-Host
    if($LASTEXITCODE -ne 0){throw 'CMake configure failed'}
} finally {
    $env:TAILRTC_MBEDTLS_PREFIX = $previousPrefix
}
& cmake --build $build --config Release --parallel | Out-Host
if($LASTEXITCODE -ne 0){throw 'Windows build failed'}
$out="$build/Release"
foreach($doc in @('LICENSE','THIRD_PARTY_LICENSES.md')){
    $docPath=Join-Path $root $doc
    if(Test-Path -LiteralPath $docPath){Copy-Item -LiteralPath $docPath -Destination $out -Force}
}
Write-Output $out
