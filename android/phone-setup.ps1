<#
Sets up direct control for a phone that is connected with a USB cable. Needed once for each phone.

Direct control starts a small helper with Android's debugging permissions, like scrcpy does. It replaces
screen casting, so there is no prompt or casting icon, and it works on the lock screen.

  powershell -ExecutionPolicy Bypass -File phone-setup.ps1

-Package is only for test builds. -KeepUsb skips the step that lets the phone start the helper by itself.
#>
param([string]$Package = 'dev.rupom.lanremote', [switch]$KeepUsb)

$adb = @((Get-Command adb -ErrorAction SilentlyContinue).Source, "$PSScriptRoot\adb.exe",
    "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe") | Where-Object { $_ -and (Test-Path $_) } | Select-Object -First 1
if (-not $adb) {
    Write-Host 'ADB was not found. Get "SDK Platform-Tools" from https://developer.android.com/tools/releases/platform-tools,'
    Write-Host 'unpack it and put this script next to adb.exe.'
    exit 1
}
function Stop-Setup([string]$Text) { Write-Host "`n$Text" -ForegroundColor Yellow; exit 1 }

Write-Host 'Looking for the phone. Unlock it and accept "Allow USB debugging?" if it asks.'
$serial = $null
for ($i = 0; $i -lt 120 -and -not $serial; $i++) {
    $devices = @(& $adb devices | Select-String '^(\S+)\s+device$' | ForEach-Object { $_.Matches[0].Groups[1].Value } | Where-Object { $_ -notmatch '^emulator-|:' })
    if ($devices.Count -gt 1) { Stop-Setup 'More than one phone is connected. Leave only the one you want to set up.' }
    if ($devices.Count -eq 1) { $serial = $devices[0] } else { Start-Sleep -Milliseconds 500 }
}
if (-not $serial) { Stop-Setup 'No phone found. Turn on USB debugging in Developer options and check the cable.' }

function Invoke-Phone([string]$Command) { & $adb -s $serial shell $Command }
function Wait-Phone { & $adb -s $serial wait-for-device }
function Start-Helper {
    Invoke-Phone "CLASSPATH=`$(pm path $Package | head -1 | cut -d: -f2) nohup setsid app_process / dev.rupom.lanremote.host.Pilot </dev/null >/dev/null 2>&1 & sleep 1"
    for ($i = 0; $i -lt 40; $i++) { if (Invoke-Phone "ps -A -o ARGS | grep '[h]ost.Pilot'") { return }; Start-Sleep -Milliseconds 250 }
    Stop-Setup 'The helper did not start. Update LanRemote on the phone and try again.'
}

if (-not (Invoke-Phone "pm path $Package")) { Stop-Setup 'LanRemote is not installed on this phone.' }
Invoke-Phone "am start -n $Package/dev.rupom.lanremote.MainActivity" | Out-Null

$xiaomi = (Invoke-Phone 'getprop ro.product.manufacturer') -match 'Xiaomi|Redmi|POCO'
function Write-Xiaomi {
    if ($xiaomi) { Write-Host 'Xiaomi phones: if touch does not work, also turn on "USB debugging (Security settings)" in Developer options and run this again.' }
}
$sdk = [int](Invoke-Phone 'getprop ro.build.version.sdk')
if ($sdk -lt 30 -or $KeepUsb) {
    Start-Helper
    Write-Host "`nDirect control is on." -ForegroundColor Green
    Write-Xiaomi
    Write-Host 'Run this again after the phone restarts.'
} else {
    Write-Host "`nFor the next step your phone accepts debugging connections from the network for a moment."
    Write-Host 'Continue only on your own Wi-Fi.'
    if ((Read-Host 'Press Enter to continue, or type N to skip this step') -match '^[nN]') {
        Start-Helper
        Write-Host "`nDirect control is on until the phone restarts. Then run this again." -ForegroundColor Green
        Write-Xiaomi
    } else {
        # Opening the port restarts ADB on the phone, which would end the helper. So this comes first.
        & $adb -s $serial tcpip 5555 | Out-Null
        try {
            Start-Sleep -Seconds 2; Wait-Phone
            Start-Helper
            Write-Host "`nDirect control is on." -ForegroundColor Green
            Write-Xiaomi
            Write-Host "`nLast step, so that it comes back by itself after a restart. On the phone:"
            Write-Host '  1. Open LanRemote, then Control this phone.'
            Write-Host '  2. Tap "Start by itself after a restart", then Continue.'
            Write-Host '  3. Android asks up to two questions. Tick "Always allow" and tap Allow, but only'
            Write-Host '     if the fingerprint matches the one LanRemote shows. Cancel any other question.'
            Read-Host "`nPress Enter here when the phone says it is done" | Out-Null
        } finally {
            # Always close the port again, also after an error. If this window was closed instead, restarting the phone does it.
            & $adb -s $serial usb | Out-Null
        }
        # Closing the port can end the helper, so make sure it runs.
        Start-Sleep -Seconds 2; Wait-Phone
        Start-Helper
    }
}
Write-Host 'Keep USB debugging turned on.'
Write-Host "`nDone. You can unplug the phone." -ForegroundColor Green
