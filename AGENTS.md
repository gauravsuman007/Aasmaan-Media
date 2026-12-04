# Aasmaan Media (Android): agent notes

This repository is PUBLIC. Keep server addresses, device ids, credentials and
anything from the owner's library out of code, tests and commit messages.
CI is `.github/workflows/build.yml`.

Locally, build with `./build.sh`, never with `./gradlew` directly. It puts every
artifact and cache on `/Volumes/Data/mux-shell-build`, which the owner asked
for. Unit tests: `./build.sh testDebugUnitTest`.

Versions are pinned to what compiles against **SDK 36**, the newest platform
installed. androidx core 1.19 / lifecycle 2.11 / compose 1.11 need SDK 37.
Don't bump them without installing that platform.

## Rules that have a reason

- **The video is a SurfaceView, and nothing above it is ever transformed.**
  Any alpha, transform or filter on an ancestor turns it into a GPU texture,
  which shows up washed out and softer. That is the bug riven's web player had
  (see riven-tpdb-frontend AGENTS.md, "Never put a CSS transform…"). Zoom
  scales the AspectRatioFrameLayout that HOLDS the surface. SurfaceFlinger
  moves and crops the hardware layer, so the colours stay the same zoomed in.
  Controls are siblings of PlayerView, never parents.
- **One finger means the same thing zoomed or not.** Panning is two-finger
  only; one-finger panning disabled seek, brightness and volume while zoomed.
  After a second finger lands, that whole touch is zoom/pan.
- **Gestures leave the outer 28 dp alone**, so the OS back swipe works over
  the video. Riven's overlay ate it once; don't repeat that.
- **One identity for every HTTP stack.** OkHttp uses the WebView's
  CookieManager in both directions (`MuxHttp`). Behind the multiplexer, every
  native-player bug under the Jellyfin client came from the native side being
  a cookie-less second client.
- **Background requests carry `X-Mux-Client`.** The multiplexer uses that
  header to NOT treat them as "the user switched to this app". Without it, a
  download finishing would steal the device's active app. It and the password
  are added in a NETWORK interceptor, only for the server's own address, so a
  video source or a redirect to one gets neither.
- **Downloads store a resolve URL, never a media URL**, and resolve again on
  every start and resume. Tokens and debrid links expire while the phone
  waits for Wi-Fi.
- **The filesystem is the source of truth.** `.muxmeta.json` beside each
  download; "Rescan" rebuilds the index. There is no database to lose.
- **Plain-file DocumentFile appends a MIME extension** to names it creates
  ("x.mkv" became "x.mkv.mkv"). `Storage.fileIn` uses java.io.File for those.
- **No `/*` inside a KDoc.** `"video/*"` or `/api/native/*` in a comment
  opens a nested comment, and the whole file fails with "Unclosed comment" a
  long way from the cause. This happened twice.
- **Never hand an external player a playlist file.** `audio/x-mpegurl` is the
  HLS type. Send a typed intent per file, with MX's `video_list` extra.
- **Starting a foreground service from the background is refused** on
  Android 12+, and that's exactly when a Wi-Fi-only download wakes up.
  `safeForeground` swallows it; the download continues without its
  notification.

## Not verified on a device yet

This was built and unit-tested with no phone or emulator available. Check
these first, with `adb logcat | grep -iE "mux|ExoPlayer|MediaCodec|WorkManager"`:
pinch zoom staying sharp and correctly coloured; SAF nested folders on the
chosen tree; resume after killing the process mid-download; PiP; and the
media notification.

## HTTP Basic auth (server reached over the Internet)

Username and password are set in Settings, or saved from the WebView's own prompt.
They go to the server's host ONLY (`MuxHttp.isMuxUrl`), never to a CDN:

- **WebView:** `onReceivedHttpAuthRequest` tries the saved pair once per
  page, and asks again on a second challenge instead of looping.
- **OkHttp** (player, downloader, posters, progress sync): a pre-emptive
  `Authorization: Basic` header, added only when the request carries no
  Authorization of its own.
- **External players:** `user:pass@host` in the URL (VLC and most others),
  plus an `Authorization` header in MX's `headers` extra. That does give the
  password to the other app. It's the only way it can fetch the file.
- A probe answering **401 is "wrong password", not "offline"**. The start-up
  check loads the page anyway so the prompt can appear.

The app name is "Aasmaan Media". `applicationId` is `aasmaan.player` (since 0.13.0;
it was `dev.mux.shell`). Changing it again installs a second app with no data.

## Video route: direct from the source, or through the server

`PlayRequest.parts` is ALWAYS the route through the server. An app adds
`routes: [{id:"direct", label, parts}]` when the same files can be fetched
straight from their origin, and `directUnavailable` explains why when they
can't. The player picks a route by `Prefs.routeMode`: "auto" goes direct only
when `MuxHttp.isRemote()` (the server address isn't LAN/CGNAT/.local). The
route chip in the player shows the current route and switches it mid-video,
keeping the position.

- **A failed direct stream falls back to the server by itself.** Direct links
  can be IP-bound, geo-blocked or expired in ways only the source knows.
- Basic-auth credentials never go to a direct origin (`isMuxUrl` gate). The
  WebView's cookies for that origin would, which is correct.
- Downloads still go through the server. Their resolve URLs are app routes.

## Progress tracking is route-independent, and on the server's clock

The player reports by title key in whole-title seconds (`ProgressStore`),
whether the bytes came direct or through the server. On the direct route the
server never sees the stream, so this POST is the ONLY record that it was
watched. Two things keep it working:

- **`X-Client-Time` on every sync.** The server moves each entry's `at`
  onto its own clock before comparing against what it has. Without it, a
  phone clock 20 s slow had every update after the first refused as stale.
- **Reloads keep the resume point.** A route switch or a direct-to-server
  fallback saves first, and a reload position under 1 s (a failure on
  start-up) falls back to the title's own resume point instead of 0.

## Web links and OnlyFans direct: looked up lazily

A scraped video arrives with `directResolve` (an app URL) instead of a ready
route, because finding the origin URL means scraping the site again. The
player asks it only when it's about to go direct: at start when the route
setting says so, or when the route button is tapped. The answer carries the
headers the CDN needs (Referer, User-Agent), which ExoPlayer sends, and
`note: "skips the VPN"` when playback is normally tunnelled. That note is
shown on the route chip. Any lookup failure shows its reason and plays
through the server.

## Foldables: no activity is recreated on a screen switch

Every activity declares the full `configChanges` set (including density,
colorMode and smallestScreenSize, which a fold changes), so the WebView page,
the playing video and its buffer, and the offline screen's tab survive moving
between screens. Add a new activity with the same line. The player's XML does
not re-inflate, so width-dependent layout lives in `adaptToWidth`, and zoom is
re-clamped from a layout-change listener. On sw>=600dp the player doesn't force
an orientation.

## Downloads: partial playback, the mount prefix, system bars (0.2.0)

- **A download plays while it arrives.** `muxdl://<id>/<part>` is read by
  `GrowingFileDataSource`, which reports the final length and WAITS for bytes
  not there yet. An MP4 with `moov` at the end (and MKV Cues) gets that range
  fetched first into `<name>.tail` (`Mp4Index`); without it nothing plays
  until the last byte.
- **The page cannot tell its mount from its URL** over the Internet address
  (bare paths). Riven's server reads `x-mux-base` and the page prefixes every
  URL it hands over. Downloads filed under "app" before this are adopted.
- Entry points to downloads: the Downloads launcher shortcut (works offline),
  riven's Downloads page, and the automatic offline screen.
- **Screens are padded clear of the system bars**; only video is full screen.
- A page script failing to load clears the WebView cache and reloads (once a
  minute at most): a wrong reply cached as a script left pages dead.

## 0.3.0: keep download features in the app (owner's instruction)

- **Direct downloads need nothing new from servers.** `DirectSource` derives
  the lookup from the resolve URL (play request's `direct` route, or
  `direct-source`). The server resolve still gives names, sizes and order; a
  direct source must report the same size or it is not appended to. Any direct
  failure falls back to the server for that run.
- **A copy on the phone is what plays**, finished or not (`playCopies`, used by
  `play` and `playLocal`); several copies ask which. A second copy comes from
  "Download the current version too" on the downloads screen.
- **Badges are injected by the app** (`BadgeScript.kt`) onto links to pages a
  download is known by (`DownloadMeta.pages`, learned from the page that
  queued or played it).

## Offline details and artwork (0.4.0)

- `Enricher` stores `Details` (in the sidecar) and `poster`, `backdrop`,
  `creator`, `creator-banner` images beside each download. It runs at enqueue
  (not waiting for Wi-Fi or the video), from the worker, at app start and when
  the downloads screen finds the server reachable, so old downloads backfill.
- The addresses are derived from the resolve URL (`/api/native/meta/...`).
  Another app adopts this by serving the same `Details` shape.
- No poster anywhere: a frame of the video; until then a tile with the title.
- `DownloadStore.update` is synchronized: worker and enricher both rewrite the
  sidecar.
- Web links sit in the Library section; OnlyFans is a grid of creators.

## 0.5.0: pages that match the web, pause controls, privacy

- `offline/Pages.kt` copies riven's title page and the OnlyFans add-on's
  performer header; colours in `Ui.kt` are their theme values. Change them
  when those pages change. OnlyFans creators are round tiles; a creator's
  videos are tiles (tap plays, ⋮ details).
- Pause/resume sits on every unfinished tile and page, plus Pause all /
  Resume all. A CANCELLED worker must not write state: the IOException from a
  cancelled read once re-queued a download the user had just paused.
- Recent apps shows no preview (`setRecentsScreenshotEnabled(false)`;
  FLAG_SECURE below Android 13).
- `.nomedia` is always written (root and each download). App storage is
  private to the app; a user-chosen folder stays browsable by file managers.

## 0.6.0: a title has SOURCES; nothing overwrites one with another

- **Data loss that happened:** a changed release rewrote a half-finished
  download's file list, leaving 5 GB on disk and out of the app.
  `DownloadStore.keepAndSplit`: if the app offers different files than ones
  with bytes here, that copy is paused, marked `superseded` and KEPT; the new
  files get their own entry and folder. `recoverOrphans` brings back files
  left behind earlier.
- **Never share a folder between entries** (`freePath`): two same-titled web
  videos would have overwritten each other's record, and delete removes the
  folder.
- A transfer never truncates or appends to a file whose size the source does
  not match, whether or not it honoured Range.
- Entries group into a title by app+key or a shared `/details/` page
  (`Sources.group`); the page lists sources last-played first with origin and
  size. Each source has its own resume position (`dl:<id>`).

## 0.7.0

- **Route text:** anything TorBox shows as just "TorBox" (`Sources.routeText`,
  applied when shown, so stored routes read right too).
- **An app's `/downloads` page is a doorway:** `openOffline` steps it off the
  WebView's history, or Back from the downloads lands on a page nobody chose.
- stremio-tv and live-tv hand playback over through `play()` (their
  `native-shell.ts`).

## 0.8.0: web links are resolved on the phone

- **No scraper code lives here, on purpose.** The scrapers' repository is
  private and this one is public. Its CI generates a bundle that ships inside
  the scraper package on the user's server; Web Links (>= 0.14.0) serves it at
  `.../plugin/web-links/app`, found from a row's own `resolve.m3u8?...` URL
  (`direct/WebLinks`). A new or fixed scraper needs no new APK. Never commit a
  copy, and never bake one into a build.
- `direct/ScraperRuntime` runs it in a hidden WebView with network loads
  blocked. Its one way out is `__aasmaanFetch` -> `PublicNet`: public
  addresses only, no cookies, none of the app's headers. The contract is
  versioned (`BRIDGE`).
- That WebView is never attached to a window, so `view.post` on it never runs
  (0.8.0: every lookup timed out). Reply through a main-looper `Handler`.
- The resolved link's headers go on EVERY player request. That is all the
  relay's playlist rewriting was for in a native player.
- Video route "auto" means direct for web links even on the home network,
  because the server route relays them (and tunnels them). "Through the
  server" still wins. A refused direct stream falls back to the server.
- Server-only: whatever the bundle marks so (a scraper needing `node:vm`),
  live channels, and torrents. Some hosts refuse the phone's address; that is
  the fallback's job.


## 0.9.0: Stremio TV downloads, and saving streaming playlists

- A download whose resolve answers ONE part with a `label` picks among
  sources: `parts[0]`, then `alternates`. Each is tried direct (web links
  resolve on the phone), then through the server. Once bytes are here the
  source is `pinned`: another's bytes are never appended.
- `HlsDownload` joins a playlist's segments into `<name>.hls` (AES-128 is
  decrypted; copy protection, live and separate audio are refused), then
  `Remux` copies them into an MP4. Joined fMP4 can't be sought, which is why
  the MP4 step exists. If it fails, the joined file is kept. It plays
  while arriving as `muxhls://`: `SegmentDataSource` serves a VOD playlist over
  the saved segments and waits for the rest. The player HOLDS those files
  (`LiveReaders`); they're discarded once it lets go.
- A route or `DirectRef` marked `preferred` (stremio-tv: cached debrid) is
  taken by "auto" even on the home network.
- Poster status is `PosterBar` and `BADGE_SCRIPT`: a bar at the bottom, with
  the percentage or "On this device" above it. A group (programme, season) is
  the AVERAGE of its files (`Sources.status`), because queued files have no
  size yet.
- Episodes never group as sources of one title. `meta.kind`/`show`/`season`
  drive the show page. A page marks an episode's picture with
  `data-aasmaan-key`.
- `offline/StremioPages.kt` copies stremio-tv's title page and colours.

## 0.10.0: the app's own bottom bar

- **Apps / Downloads / Settings** (`shell/BottomBar.kt`) belongs to the phone
  app, on every screen but the player and first run. It hides for full-screen
  video and the keyboard.
- **Apps** (`shell/AppsActivity.kt`) lists `/__mux/apps` (needs that
  multiplexer version). Hidden apps are shared with the web picker through its
  `mux.device.v1` storage (`MainActivity.syncHiddenApps`). The injected
  `#mux-launcher` button is hidden by CSS from the app, not removed server-side,
  so other clients keep it.
- **Sessions:** on opening, every signed-in app is requested in the background
  (`MuxApps.refreshSessions`), or its manifest's `keepAlive` page. No redirects:
  a bare one would go to whichever app is in front. No passwords are involved; an
  expired login stays expired.
- **Downloads lock** (`lock/`): an app answering `/app/<slug>/api/lock/offline`
  gets its own lock on its downloads, same code, idle time and cooldown, checked
  offline (`Scrypt.kt` matches Node's `scryptSync`). Only that app's section is
  covered; the All tab leaves its items out and notifications drop its titles.
  A screen lock only. It is learned the first time the server answers.
- **Stremio show pages** list every episode from `Details.episodes`; ones not on
  the phone read "Not downloaded" and are dimmed.

## Next episode, and loading art (0.11.0)

A `PlayRequest.nextUrl` answers `{title,label,thumbnail,play}`; `play` with
`native=1` answers the next PlayRequest, so the page's server picks the source.
`player/NextEpisode.kt` fetches it a minute before the end, the card shows for
the last 45 seconds, and the end of the file moves on by itself. With no server
answer the next downloaded episode is used. The poster covers the picture until
the first frame.

## YouTube is looked up on the phone (0.12.0)

`PlayRequest.ytId`/`ytBundles`: `ScraperRuntime.youtube` runs the server's
YouTube.js script, falling back to the last one that worked. Route mode
"direct" never falls back to the server. When nothing plays, the dialog offers
the YouTube app; `Prefs.youtubeMode` can send every such video there.

## Updates from GitHub (0.14.0)

Settings > About checks this repository's latest release (`update/Updater.kt`,
its own HTTP client, nothing of the server's sent). A release must carry an APK
signed with the SAME key as the installed app, with a higher `versionCode`, and
no "throwaway" in its name. Without the `SIGNING_KEYSTORE_BASE64` secret CI
cannot publish one: re-sign its APK locally and attach that.

## The Mac app (`macos/`)

Same page contract and sidecar format as Android; change both together. Build
with `macos/build.sh`, test with `macos/test.sh`. See `macos/README.md`.

- The engine is `dlopen`ed so it can update alone. A change to `engine/shim.c`'s
  exports needs a new ABI number there and in `Engine.swift`.
- Never `DispatchQueue.main.sync` from anything the engine calls: the main thread
  may be waiting on the engine (it deadlocked under Rosetta).
- The player reads server files through `Proxy.swift`, so the password and cookies
  never follow a redirect to a CDN.
- `AASMAAN_SELFTEST` (with `AASMAAN_HOME`) drives the real app for testing.
