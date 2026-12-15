# Build LanRemote

Run PowerShell from the repository root with Visual Studio C++ x64 Build Tools, Windows SDK, CMake on PATH, Python 3 and Node.js. The first build may fetch dependencies. The runtime uses no build tools.

```powershell
$cache = "$env:LOCALAPPDATA\LanRemoteBuild\work"
.\windows\build.ps1 -Cache $cache -UnitTests -HttpTests
ctest --test-dir "$cache\build-x64" -C Release --output-on-failure
python tests/windows/test_http_contract.py --host "$cache\build-x64\Release\lanremote-http-test.exe"
.\windows\release.ps1 -Cache $cache -SkipBuild -SignThumbprint ''
```

Use the installer in `dist`. The small setup executable in the CMake output is a bootstrapper without a payload. Rebuild before packaging changes to the web files. See [HTTP and viewer smoke tests](../tests/windows/README.md).

## Android

Use Android SDK 36.1 and a compatible JDK. Configure the SDK in Android Studio or android/local.properties.

```powershell
Set-Location android
.\gradlew.bat assembleDebug lintDebug
```

Find the debug APK at `android/app/build/outputs/apk/debug/app-debug.apk`. No release signing key is included. The client uses Android System WebView for streaming. Test on the same trusted network as the Windows host.

The inherited release workflows and upstream scripts target TailRemote. Use the local commands above for LanRemote builds.
