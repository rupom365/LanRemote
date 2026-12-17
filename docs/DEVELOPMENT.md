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

Use the Windows scripts with -Architecture x86 for 32-bit builds or -Architecture x64 for 64-bit. Each architecture uses its own build directory and TLS libraries.

## Release builds

The LanRemote workflow runs on main, version tags and manual dispatch. The two Windows jobs build and test the installers and portable ZIPs. Android uses JDK 21, platform 36.1, build tools 36.0.0 and the checked-in Gradle wrapper. Run ./gradlew assembleRelease -PsplitApks=true to produce arm64-v8a, armeabi-v7a, x86, x86_64 and universal APKs. Since the client currently has no native libraries the variants can be very similar in size.

For local signing set LANREMOTE_KEYSTORE to a PKCS12 file and LANREMOTE_STORE_PASSWORD to the password. The default alias is lanremote. CI signs after compilation with LANREMOTE_KEYSTORE_BASE64 and LANREMOTE_STORE_PASSWORD from repository secrets. The workflow checks the signing certificate fingerprint before publishing artifacts. Keep keys out of Git. Restrict repository write access to trusted maintainers.

A v-prefixed tag matching the Windows version publishes nine files and SHA256SUMS.txt to GitHub Releases when all jobs pass. Main branch builds upload workflow artifacts only.
