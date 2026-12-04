#!/usr/bin/env bash
# Links MPVKit's static LGPL libraries into one universal libmpv.dylib.
#   engine/build.sh <MPVKit tag>
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
export DEVELOPER_DIR="${DEVELOPER_DIR:-/Applications/Xcode.app/Contents/Developer}"
B="${MAC_BUILD_ROOT:-/Volumes/Data/aasmaan-mac-build}"
V="$1"
case "$V" in *[!0-9A-Za-z._-]*|"") echo "bad version"; exit 1;; esac
D="$B/deps-$V"; O="$B/engine/$V"; mkdir -p "$D/Sources/x" "$O/thin"
cat > "$D/Package.swift" <<P
// swift-tools-version:5.9
import PackageDescription
let package = Package(name: "x", platforms: [.macOS(.v13)],
  dependencies: [.package(url: "https://github.com/mpvkit/MPVKit.git", exact: "$V")],
  targets: [.executableTarget(name: "x", dependencies: [.product(name: "MPVKit", package: "MPVKit")])])
P
echo 'print(1)' > "$D/Sources/x/main.swift"
(cd "$D" && swift package --scratch-path "$B/spm" --cache-path "$B/spm-cache" resolve)
A="$B/spm/artifacts/mpvkit"
FFH="$A/Libavformat/Libavformat.xcframework/macos-arm64_x86_64/Libavformat.framework"
# The headers include each other as <libavformat/...>.
rm -rf "$O/include"; mkdir -p "$O/include"
for l in Libavformat Libavcodec Libavutil Libswscale; do ln -s "$A/$l/$l.xcframework/macos-arm64_x86_64/$l.framework/Headers" "$O/include/lib$(echo ${l#Lib} | tr A-Z a-z)"; done
SDK="$(xcrun --show-sdk-path)"
for arch in arm64 x86_64; do
  mkdir -p "$O/thin/$arch"; libs=()
  for d in "$A"/*/*.xcframework; do
    case "$d" in *-GPL*) continue;; esac
    n="$(basename "${d%.xcframework}")"; f="$d/macos-arm64_x86_64/$n.framework/$n"; [ -e "$f" ] || f="$d/macos-arm64_x86_64/lib$n.a"
    lipo "$f" -thin $arch -output "$O/thin/$arch/$n.a" 2>/dev/null || cp "$f" "$O/thin/$arch/$n.a"
    case $n in Libmpv) libs+=("-Wl,-force_load,$O/thin/$arch/$n.a");; *) libs+=("$O/thin/$arch/$n.a");; esac
  done
  clang -arch $arch -mmacosx-version-min=13.0 -O2 -I"$O/include" -c "$HERE/shim.c" -o "$O/thin/$arch/shim.o"
  frameworks=(); for f in AVFoundation CoreAudio AudioToolbox AudioUnit CoreVideo CoreMedia CoreFoundation CoreGraphics CoreText CoreServices Foundation AppKit Cocoa Metal QuartzCore IOKit IOSurface VideoToolbox Security OpenGL MediaPlayer Carbon DiskArbitration SystemConfiguration ForceFeedback GameController CoreImage CoreHaptics MediaToolbox MediaAccessibility UniformTypeIdentifiers ScreenCaptureKit; do frameworks+=(-framework $f); done
  clang++ -arch $arch -dynamiclib -mmacosx-version-min=13.0 -o "$O/thin/$arch.dylib" -install_name @rpath/libmpv.dylib \
    "$O/thin/$arch/shim.o" "${libs[@]}" -L"$DEVELOPER_DIR/Toolchains/XcodeDefault.xctoolchain/usr/lib/swift/macosx" -L"$SDK/usr/lib/swift" \
    -lz -lbz2 -liconv -lexpat -lresolv -lxml2 "${frameworks[@]}" 2>&1 | grep -v '^ld: warning' || true
  [ -f "$O/thin/$arch.dylib" ]
done
lipo -create "$O/thin/arm64.dylib" "$O/thin/x86_64.dylib" -output "$O/libmpv.dylib"
strip -x "$O/libmpv.dylib"
codesign --force --sign - "$O/libmpv.dylib"
rm -rf "$O/thin" "$O/include"
echo "ENGINE: $O/libmpv.dylib"
