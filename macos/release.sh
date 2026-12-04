#!/usr/bin/env bash
# Builds and signs the Mac app release for the version in VERSION. Prints the publish command.
set -euo pipefail
cd "$(dirname "$0")"
B="${MAC_BUILD_ROOT:-/Volumes/Data/aasmaan-mac-build}"; V="$(cat VERSION)"
KEY="${SIGNING_KEY_FILE:-$HOME/.config/aasmaan-mac/update.key}"
./test.sh
./build.sh
Z="$B/out/AasmaanMedia-$V-universal.app.zip"; rm -f "$Z" "$Z.sig"
DEVELOPER_DIR="${DEVELOPER_DIR:-/Applications/Xcode.app/Contents/Developer}"; export DEVELOPER_DIR
ditto -c -k --keepParent "$B/out/Aasmaan Media.app" "$Z"
xcrun swift sign.swift sign "$KEY" "$Z"
echo "To publish:"
echo "gh release create mac-v$V '$Z' '$Z.sig' --latest=false --title 'Aasmaan Media for Mac $V'"
