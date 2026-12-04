#!/usr/bin/env bash
# Universal build of the Mac app. Everything built goes to $MAC_BUILD_ROOT.
#   ./build.sh engine   fetch MPVKit and link the video engine (once, or for a new version)
#   ./build.sh          build "Aasmaan Media.app" (needs the engine)
set -euo pipefail
cd "$(dirname "$0")"
export DEVELOPER_DIR="${DEVELOPER_DIR:-/Applications/Xcode.app/Contents/Developer}"
B="${MAC_BUILD_ROOT:-/Volumes/Data/aasmaan-mac-build}"
VERSION="${VERSION:-$(cat VERSION)}"
ENGINE_VERSION="${ENGINE_VERSION:-$(cat engine/VERSION)}"
FEED="${FEED:-https://api.github.com/repos/gauravsuman007/Aasmaan-Media/releases?per_page=60}"
if [ "${1:-}" = engine ]; then exec engine/build.sh "$ENGINE_VERSION"; fi
[ -f "$B/engine/$ENGINE_VERSION/libmpv.dylib" ] || engine/build.sh "$ENGINE_VERSION"
APP="$B/out/Aasmaan Media.app"
rm -rf "$APP"; mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Frameworks" "$APP/Contents/Resources" "$B/obj"
for arch in arm64 x86_64; do
  xcrun swiftc -O -wmo -swift-version 5 -target $arch-apple-macos13.0 -module-cache-path "$B/obj/cache" \
    -parse-as-library -o "$B/obj/app-$arch" Sources/*.swift
done
lipo -create "$B/obj/app-arm64" "$B/obj/app-x86_64" -output "$APP/Contents/MacOS/AasmaanMedia"
cp "$B/engine/$ENGINE_VERSION/libmpv.dylib" "$APP/Contents/Frameworks/"
[ -f "$B/obj/AppIcon.icns" ] || xcrun swift icon.swift "$B/obj/AppIcon.icns"
cp "$B/obj/AppIcon.icns" "$APP/Contents/Resources/"
PUB="$(cat update-key.pub)"
cat > "$APP/Contents/Info.plist" <<P
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>CFBundleName</key><string>Aasmaan Media</string>
<key>CFBundleIdentifier</key><string>aasmaan.player.mac</string>
<key>CFBundleExecutable</key><string>AasmaanMedia</string>
<key>CFBundlePackageType</key><string>APPL</string>
<key>CFBundleShortVersionString</key><string>$VERSION</string>
<key>CFBundleVersion</key><string>$VERSION</string>
<key>CFBundleIconFile</key><string>AppIcon</string>
<key>LSMinimumSystemVersion</key><string>13.0</string>
<key>LSApplicationCategoryType</key><string>public.app-category.video</string>
<key>NSHighResolutionCapable</key><true/>
<key>NSLocalNetworkUsageDescription</key><string>To reach your media server on the home network.</string>
<key>NSAppTransportSecurity</key><dict><key>NSAllowsArbitraryLoads</key><true/></dict>
<key>AasmaanEngineVersion</key><string>$ENGINE_VERSION</string>
<key>AasmaanUpdateKey</key><string>$PUB</string>
<key>AasmaanFeed</key><string>$FEED</string>
</dict></plist>
P
codesign --force --sign - "$APP/Contents/Frameworks/libmpv.dylib"
codesign --force --sign - "$APP"
codesign --verify --deep --strict "$APP"
echo "APP: $APP ($VERSION, engine $ENGINE_VERSION, $(lipo -archs "$APP/Contents/MacOS/AasmaanMedia"))"
