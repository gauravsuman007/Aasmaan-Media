# Aasmaan Media (macOS)

A universal (Apple silicon and Intel), macOS 13+ build of the Android app: the
multiplexer in a web view with `window.MuxNative`, a libmpv player with
VideoToolbox decode, downloads with offline browsing, app locks and updates.

```bash
./build.sh      # "Aasmaan Media.app" under /Volumes/Data/aasmaan-mac-build/out
./test.sh       # the pure rules
./release.sh    # test, build, zip, sign; prints the publish command
```

Needs Xcode. `MAC_BUILD_ROOT` moves the build folder.

## Updates

- **App:** releases tagged `mac-vX.Y.Z`, never marked "latest" (the Android updater reads that).
- **Video engine** (libmpv + FFmpeg + libass, from MPVKit's LGPL build): releases
  tagged `engine-<MPVKit tag>`, made by `.github/workflows/mac-engine.yml`. The app
  downloads a newer one by itself and uses it from the next start; one that fails to
  load is skipped in favour of the shipped one.
- Both must be signed with the key whose public half is `update-key.pub`. The
  private half is NOT in the repository (`~/.config/aasmaan-mac/update.key`, and
  the Actions secret `MAC_UPDATE_KEY`). Losing it means installed apps cannot update.

The app is signed ad hoc, not notarised: a copy downloaded with a browser must be
allowed in System Settings > Privacy & Security.

## Where it differs from Android

| Android | Mac |
|---|---|
| Picture-in-picture | a small floating window |
| Screen brightness gesture | brightens or dims the picture |
| Wi-Fi only | unmetered networks only (not hotspots or Low Data Mode) |
| Background downloads | run while the app is running (closing the window keeps it running) |
| External players | VLC, IINA, mpv; request headers cannot be handed over |
| YouTube app | opens youtube.com |
| HDR display mode, rotation, foldables | HDR is left to the display pipeline; the others do not apply |
| Software audio setting | all audio is decoded by FFmpeg already |
| Earlier files left behind by Android 0.5.0 | not recovered |
| ClearKey with several keys | the first key only |
