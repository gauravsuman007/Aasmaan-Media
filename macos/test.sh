#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
export DEVELOPER_DIR="${DEVELOPER_DIR:-/Applications/Xcode.app/Contents/Developer}"
B="${MAC_BUILD_ROOT:-/Volumes/Data/aasmaan-mac-build}"; mkdir -p "$B/obj"
files=(); for f in Sources/*.swift; do case $f in */App.swift|*/SelfTest.swift) ;; *) files+=("$f");; esac; done
cat > "$B/obj/stubs.swift" <<'S'
import AppKit
@MainActor final class AppDelegate { static var shared: AppDelegate?; var web: WebShell?
    func show(_ t: Tab, app: String? = nil, offline: Bool = false) {}; func goOnline() {}; func openPage(_ u: String) {} }
enum Tab { case web, apps, downloads, settings }
S
xcrun swiftc -swift-version 5 -parse-as-library -module-cache-path "$B/obj/cache" -o "$B/obj/tests" "${files[@]}" "$B/obj/stubs.swift" Tests/Tests.swift
"$B/obj/tests"
