# Provides the header and static loader of Microsoft Edge WebView2 and prints their folder. The pinned package comes
# from this PC's NuGet cache or else from nuget.org, and is used only when its SHA-256 matches.
param([Parameter(Mandatory)][string]$Cache)
$ErrorActionPreference = 'Stop'
$version = '1.0.2651.64'
$sha256 = 'c7909cdab68a56d1b8eeb1d5b18b0e00122ed812a075a8be785ed48de689eeca'
$folder = Join-Path $Cache "webview2-$version"
$native = Join-Path $folder 'build\native'
if (Test-Path -LiteralPath (Join-Path $folder '.complete')) { return $native }

New-Item -ItemType Directory -Force $Cache | Out-Null
$package = Join-Path $Cache "microsoft.web.webview2.$version.zip"
function Test-Package { (Test-Path -LiteralPath $package) -and (Get-FileHash -Algorithm SHA256 -LiteralPath $package).Hash -eq $sha256 }
if (-not (Test-Package)) {
    $local = "$env:USERPROFILE\.nuget\packages\microsoft.web.webview2\$version\microsoft.web.webview2.$version.nupkg"
    if (Test-Path -LiteralPath $local) { Copy-Item -LiteralPath $local -Destination $package -Force }
}
if (-not (Test-Package)) {
    [Net.ServicePointManager]::SecurityProtocol = [Net.ServicePointManager]::SecurityProtocol -bor [Net.SecurityProtocolType]::Tls12
    Invoke-WebRequest -UseBasicParsing -Uri "https://www.nuget.org/api/v2/package/Microsoft.Web.WebView2/$version" -OutFile $package
}
if (-not (Test-Package)) { throw "The WebView2 package does not have the expected SHA-256." }
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [IO.Compression.ZipFile]::OpenRead($package)
try {
    foreach ($entry in $zip.Entries) {
        if ($entry.FullName -notmatch '^(build/native/(include/[^/]+\.h|(x86|x64)/WebView2LoaderStatic\.lib)|LICENSE\.txt)$') { continue }
        $target = Join-Path $folder $entry.FullName.Replace('/', '\')
        New-Item -ItemType Directory -Force (Split-Path $target) | Out-Null
        [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $target, $true)
    }
} finally { $zip.Dispose() }
New-Item -ItemType File -Force (Join-Path $folder '.complete') | Out-Null
return $native
