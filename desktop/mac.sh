#!/usr/bin/env bash
set -euo pipefail
cpu=$1
target="$cpu-apple-macosx13.0"
version=$(jq -r .version package.json)
arch=$cpu
if [[ "$cpu" == x86_64 ]]; then arch=x64; fi
app=build/dmg/LanRemote.app
bin=$app/Contents/MacOS
res=$app/Contents/Resources
lib=$app/Contents/Frameworks
mkdir -p "$bin" "$res" "$lib" dist
cp build/liblanremote.dylib "$lib"
cp -R ../web "$res/web"
cp ../LICENSE ../THIRD_PARTY_LICENSES.md "$res"
swiftc -Osize -target "$target" helpers/input.swift -o "$bin/mac-input"
swiftc -Osize -target "$target" -parse-as-library -import-objc-header host.h main.swift Capture.swift Updates.swift \
  -Lbuild -llanremote -Xlinker -rpath -Xlinker @executable_path/../Frameworks -o "$bin/LanRemote"
cat > "$app/Contents/Info.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<plist version="1.0"><dict>
<key>CFBundleIdentifier</key><string>dev.rupom.lanremote</string>
<key>CFBundleName</key><string>LanRemote</string>
<key>CFBundleExecutable</key><string>LanRemote</string>
<key>CFBundleIconFile</key><string>LanRemote</string>
<key>CFBundlePackageType</key><string>APPL</string>
<key>CFBundleShortVersionString</key><string>${version%%-*}</string>
<key>CFBundleVersion</key><string>340</string>
<key>LSMinimumSystemVersion</key><string>13.0</string>
<key>NSAudioCaptureUsageDescription</key><string>Share computer audio with the connected viewer.</string>
<key>NSLocalNetworkUsageDescription</key><string>Accept connections on the selected private network.</string>
</dict></plist>
EOF
mkdir -p build/LanRemote.iconset
for size in 16 32 128 256 512; do
  sips -z "$size" "$size" ../web/icon-180.png --out "build/LanRemote.iconset/icon_${size}x${size}.png" >/dev/null
  sips -z "$((size*2))" "$((size*2))" ../web/icon-180.png --out "build/LanRemote.iconset/icon_${size}x${size}@2x.png" >/dev/null
done
iconutil -c icns build/LanRemote.iconset -o "$res/LanRemote.icns"
for f in "$lib/liblanremote.dylib" "$bin/mac-input" "$bin/LanRemote"; do
  lipo "$f" -verify_arch "$cpu"
  strip -x "$f"
  codesign --force --sign - "$f"
done
codesign --force --sign - "$app"
codesign --verify --strict --deep "$app"
if [[ "$cpu" == "$(uname -m)" ]]; then "$bin/LanRemote" --smoke-test; fi
ln -s /Applications build/dmg/Applications
hdiutil create -volname LanRemote -srcfolder build/dmg -format UDZO "dist/LanRemote-$version-mac-$arch.dmg"
hdiutil verify dist/*.dmg
