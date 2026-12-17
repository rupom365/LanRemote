#!/usr/bin/env bash
set -euo pipefail
version=$(jq -r .version package.json)
base="LanRemote-$version-linux"
dir=$PWD/build/AppDir
app=$dir/usr/lib/lanremote
mkdir -p "$app/helpers" "$dir/usr/bin" "$dir/usr/share/applications" "$dir/usr/share/icons/hicolor/256x256/apps" dist
cp lanremote.py capture.py build/liblanremote.so "$app"
strip --strip-unneeded "$app/liblanremote.so"
cp helpers/*.py "$app/helpers"
cp -R ../web "$app/web"
cp ../LICENSE ../THIRD_PARTY_LICENSES.md "$app"
cat > "$dir/usr/bin/lanremote" <<'EOF'
#!/bin/sh
exec /usr/bin/python3 -EsB "$(dirname "$(readlink -f "$0")")/../lib/lanremote/lanremote.py"
EOF
chmod +x "$dir/usr/bin/lanremote"
cat > "$dir/usr/share/applications/lanremote.desktop" <<'EOF'
[Desktop Entry]
Name=LanRemote
Type=Application
Exec=lanremote
Icon=lanremote
Categories=Network;RemoteAccess;
Terminal=false
EOF
rsvg-convert -w 256 -h 256 ../web/icon.svg -o "$dir/usr/share/icons/hicolor/256x256/apps/lanremote.png"
mkdir -p build/deb/DEBIAN
cp -a "$dir/usr" build/deb/
cat > build/deb/DEBIAN/control <<EOF
Package: lanremote
Version: $(echo "$version" | sed 's/-/~/')
Architecture: amd64
Maintainer: rupom365 <65197770+rupom365@users.noreply.github.com>
Section: net
Priority: optional
Depends: libssl3, libstdc++6, libc6, python3 (>= 3.9), python3-gi, python3-gst-1.0, gir1.2-gtk-3.0, gir1.2-gst-plugins-base-1.0, gstreamer1.0-plugins-base, gstreamer1.0-plugins-good, gstreamer1.0-plugins-bad, gstreamer1.0-plugins-ugly, gstreamer1.0-pipewire, gstreamer1.0-x, gstreamer1.0-pulseaudio, libxtst6, libxkbcommon0
Description: LanRemote native desktop sharing preview
EOF
dpkg-deb --root-owner-group --build build/deb "dist/$base-amd64.deb"
cat > build/desktop.spec <<EOF
Name: lanremote
Version: $(echo "$version" | sed 's/-/~/')
Release: 1
Summary: LanRemote native desktop sharing preview
License: AGPL-3.0-only
Requires: python3-gobject, gtk3, python3-gstreamer1, gstreamer1-plugins-base, gstreamer1-plugins-good, gstreamer1-plugins-bad-free, gstreamer1-plugin-openh264, pipewire-gstreamer, libXtst, libxkbcommon
%description
Share a screen over a private network or connect to another computer.
%install
mkdir -p %{buildroot}
cp -a "$dir/usr" %{buildroot}/
%files
/usr/bin/lanremote
/usr/lib/lanremote
/usr/share/applications/lanremote.desktop
/usr/share/icons/hicolor/256x256/apps/lanremote.png
EOF
rpmbuild --define "_topdir $PWD/build/rpm" --define '_build_id_links none' -bb build/desktop.spec
cp build/rpm/RPMS/x86_64/lanremote-3*.rpm "dist/$base-x86_64.rpm"
ln -s usr/bin/lanremote "$dir/AppRun"
ln -s usr/share/applications/lanremote.desktop "$dir/lanremote.desktop"
ln -s usr/share/icons/hicolor/256x256/apps/lanremote.png "$dir/lanremote.png"
ln -s lanremote.png "$dir/.DirIcon"
url=https://api.github.com/repos/AppImage/type2-runtime/releases/latest
asset=$(curl -fsSL --retry 3 "$url" | jq -ce '.assets[]|select(.name=="runtime-x86_64")')
hash=$(jq -r '.digest | split(":")[1]' <<<"$asset")
[[ "$hash" =~ ^[a-f0-9]{64}$ ]]
curl -fsSL --retry 3 https://github.com/AppImage/type2-runtime/releases/download/continuous/runtime-x86_64 -o build/runtime
echo "$hash  build/runtime" | sha256sum -c -
mksquashfs "$dir" build/image -root-owned -noappend -comp xz -no-progress
cat build/runtime build/image > "dist/$base-x86_64.AppImage"
chmod +x dist/*.AppImage
dpkg-deb --contents dist/*.deb
rpm -qpl dist/*.rpm
