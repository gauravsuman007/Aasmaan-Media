# Aasmaan Media (Android)

A lean Android app for the jellyfin-client-multiplexer. It shows the
multiplexer and every app behind it in one WebView, unchanged, and adds what a
web page can't do on its own:

- **Built-in player:** hardware decode onto a SurfaceView (the way MX Player
  draws), ffmpeg audio for AC3/E-AC3/DTS/TrueHD, HDR display mode.
- **Downloads into real nested folders**, which keep working when the phone is offline.
- **One session for everything:** the player and downloader share the WebView's cookies.

## Download and CI

GitHub Actions tests and builds every push (`.github/workflows/build.yml`) and
keeps the APK as a run artifact. With the repository secret
`SIGNING_KEYSTORE_BASE64` (the base64 of the keystore your installed build was
signed with, alias and passwords as in an Android debug keystore), `main` also
publishes it as a release, once per `versionName`. Without the secret the APK
is signed with a throwaway key: it can't update an installed app.

## Build locally

```bash
./build.sh                 # assembleDebug
./build.sh testDebugUnitTest assembleRelease
```

Everything Gradle writes (the caches, `GRADLE_USER_HOME`, build output, the
Kotlin daemon's data) goes to `/Volumes/Data/mux-shell-build`. Nothing is
written into the repo or the system disk. Override the location with
`MUX_BUILD_ROOT`. The APK ends up at
`/Volumes/Data/mux-shell-build/out/app/outputs/apk/{debug,release}/`.

Install over adb:

```bash
adb install -r /Volumes/Data/mux-shell-build/out/app/outputs/apk/debug/app-debug.apk
```

On first launch, enter the multiplexer's address (`http://<server>:8097`).

## Player

| | |
|---|---|
| Rendering | SurfaceView, hardware MediaCodec first, decoder fallback, HDR10/HLG switches the display to HDR |
| Zoom | continuous pinch 1×–6×, snaps to "fill screen", drag with two fingers to pan; scales the surface's frame so the picture stays a hardware layer |
| Gestures | tap: controls · double-tap sides: ±10 s (setting) · double-tap centre: play/pause · drag sideways: seek with preview · left edge-half drag: brightness (remembered) · right half: volume, then boost to 200% · long-press: 2× while held · the outer 28 dp is left free for the OS back gesture |
| Tracks | every audio track (language, channels, codec), embedded and external subtitles (SRT/VTT/ASS/TTML), subtitle size/background/position |
| Quality | HLS/DASH renditions plus Auto, and alternate sources the app offers |
| Also | speeds 0.25–3×, aspect Fit/Crop/Stretch/16:9/4:3, lock, rotation modes, PiP (auto on leave), background play with media notification, sleep timer (minutes or end of file), audio boost up to +10 dB, stats panel, resume with "Start over", multi-file titles as one timeline, prev/next file |
| From stremio-tv / live-tv | info chips, plugin panels (lists whose items seek), live streams with go-to-live, ClearKey DASH, automatic fallback to the next source |
| Hand-off | "Open in…" sends a typed video intent with MX's `video_list` for multi-file titles. It never sends a playlist file |

## Bridge: `window.MuxNative`

Answers only the multiplexer's own origin, and only for the app whose page is
calling (`/app/<slug>/…`). The contract is `Models.kt`, and `ContractTest`
decodes exactly what riven-tpdb-frontend sends.

```ts
MuxNative.version()                 // 1
MuxNative.play(JSON PlayRequest)    // built-in player (or external, per setting)
MuxNative.openExternal(JSON PlayRequest)
MuxNative.enqueue(JSON DownloadRequest | DownloadRequest[])
MuxNative.status(slug) / pause(id) / resume(id) / cancel(id)
MuxNative.registerApp(JSON AppManifest)   // offline sections + actions
MuxNative.openOffline(slug) / openSettings() / defaultPlayer()
```

URLs can be app-relative; the bridge prefixes `/app/<slug>` for them.

## How another app adopts it

1. Call `registerApp` once per page load with its sections and actions.
2. Add a resolve endpoint per downloadable thing, returning
   `{parts:[{url, filename, size?, duration?}], expires?, prepare?}`.
   Return a 4xx with `{message}` for anything it won't let be downloaded.
3. Call `enqueue` / `play` behind a `window.MuxNative` check.

`riven-tpdb-frontend/src/lib/native-shell.ts` is the reference implementation.
