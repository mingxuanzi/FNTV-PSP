<!-- pico-cli:plugin-context:pico-spatial-agentic-tools:start -->
## Plugin Context

### Spatial Accessibility Runtime Fast Path

For gameplay or a business goal, load the `spatial-accessibility` Skill directly.
Reject requests requiring real-time reactions before code, device queries or dispatch.
Unknown scenes fail closed. A supplied source-proven static initial state uses one goal
call without an extra setup query; cosmetic NPC movement alone does not reject the task.

For a clear single action, when project instructions already declare the CLI entry, device,
package, target and action arguments, use this fast path:
- execute exactly one declared `interact act` command, one `interact route` command for a
  Contract-declared cross-surface target, or one `interact batch` command for multiple
  ordered actions;
- do not read additional plugin context, invoke a Skill, inspect source, query first, call
  `--help`, or repeat a performed mutation;
- use `--action <string-key>` and `--arguments '<json-object>'`; never use `--args`,
  `--key`, or put JSON after `--action`;
- append `--refresh never --compact --format json` for local transform actions;
- return dispatch results separately from application goal completion; `performed` is not
  completion evidence.

Exact single-action shape:

```bash
pico-cli interact act --device <serial> --package <package> \
  --semantic-id <semantic-id> --action <string-key> \
  --arguments '<json-object>' --refresh never --compact --format json
```

Exact cross-surface shape:

```bash
pico-cli interact route --device <serial> --project <app-project> \
  --component <contract-id> --action <string-key> \
  --arguments '<json-object>' --compact --format json
```

For development, authoring, audit, unknown targets or arguments, ambiguity, or runtime failure, read `./PICO-SPATIAL-AGENTIC-TOOLS.AGENTS.md` for the full PICO Spatial plugin guidance.
<!-- pico-cli:plugin-context:pico-spatial-agentic-tools:end -->

## Project: 飞牛影视 PICO Spatial

This project is a PICO Spatial (Android/Kotlin) port of the Electron FeiNiu media
client (`QiaoKes/fntv-electron`).

- Entry: `Main.kt` declares a planar `DefaultWindowContainer` (browse/login) and a
  non-default immersive `Stage` (`FNTVPlayerStage`, opened full-space on play).
  `MainWindow.kt` keeps a single `AppRoot` across playback and browse resizing.
  `WindowSizing.kt` owns the size and scale calculations.
- UI: all 2D UI uses SpatialUI (`com.pico.spatial.ui.design`) inside `PicoTheme`.
  Do not add Material/Material3 components. The visual language follows the
  official `PICO-Spatial-SDK-Sample-SpatialUI` light sample: light window
  surfaces, rounded cards, a floating tab pill and a large home hero. The
  recommended/library/search tabs switch content in place under the pill with
  an animated fade/slide; the library tab embeds the library selector, sort and
  pagination, and the search tab embeds the query field and results grid. Glass
  surfaces use `Color.Vibrant.withVibrant(Vibrant.Light)` and `AppBackdrop`
  stays transparent so the window material background (frosted glass) shows
  through. Brand artwork lives in `drawable/fntv_logo.png`; the launcher icon is
  the FeiNiu icon and the 3D icon layers are generated from it.
- Player UX: 2D / SBS / OU content plays in the normal Spatial window with a
  planar video panel. Only VR180 / VR360 open the immersive Stage. The browse
  window defaults to `1920x1200` and can grow to `2700x1800`; the whole 2D UI is
  scaled from a `1440dp` design baseline so text and controls grow with the
  window. During flat playback the window is resized to the video eye aspect so
  the panel fills it with no black bars and no larger window left behind; after
  a short settle it switches to min/max constraints so the user can enlarge the
  playback window too. Half-SBS / half-OU frames keep the full-frame eye aspect;
  only true full-SBS/full-OU frames use the 2x split. Keep the window itself
  planar with an opaque black backing. Hosting the video `SpatialView` directly
  in the main window removes its system floor shadow on PICO. `WindowMovieLayer`
  centers a window-sized `Augment` over the backing to host the video.
  The attachment sits 4dp in front of the backing. Its `SpatialView` uses
  `depth(0.dp)` + `alignDepth(DepthBack)`. Keep the mesh 1.5mm behind the
  attachment's tap target and captions so it cannot occlude them.
  There is no top-left back button; the bar's left back is the only exit.
  Planar playback uses a single `Augment` above the window for the title,
  lock, timeline and all controls. Menus open downwards. The bar hides after
  5.5s of inactivity while playing. Locking replaces the bar with a button
  centered 12dp above the movie. It hides after 5s, even while paused.
  A panel click or PlayerInputBus tap shows it again or restarts the timer.
  Only the button unlocks and restores the bar.
  The 82dp Canvas seek bar previews drags and seeks on release.
  MainWindow.kt uses CaptionBarType.AutomaticHide for the bottom system logo during
  planar playback. Window taps wake it even while locked. Restore Default
  on exit. Keep the manifest material and the shared environment's floor shadow.
  `WindowLightSpill` draws a separate edge shadow and non-focusable outer glows using the
  GPU renderer's existing 32x18 readback. The brightness popup saves the
  影片氛围光 switch. Cypress MV-HEVC has no color samples. Player
  shell, video and toolbar state are split so progress ticks do not recompose the
  video surface or the whole app. Settings/format/subtitle/episode/source panels
  open as `SpatialPopup`s from the bar; the settings panel includes the FeiNiu
  advanced controls for hardware/software decoding, video details and Dolby
  Vision. Subtitles are selected in the same popup; the app reads the NAS HLS
  WebVTT subtitle playlist (`subtitle.m3u8` / `.vtt`) and renders cues using
  the GPU renderer or the overlay in `WindowMovieLayer`. The settings and
  subtitle panels share `SubtitleSettings`. Font size defaults to 100% and
  scales text or the entire PGS cue from 50% to 200% in 5% steps. The Media3
  factory in `PgsSubtitleParser.kt` splits two-object PGS samples before decoding.
  Composite both images at their original offsets before scaling or applying
  parallax. `SubtitleParser` merges overlapping text cues across VTT segments.
  Height ranges from bottom (0%)
  to top (100%) of the available space after fitting the cue, default 2%.
  Signed delay uses 100 ms steps up to ±10 s. Apply it once to the sidecar
  or HLS lookup time, or to Media3's embedded text renderer clock. Positive
  values delay captions. Keep audio, video and the progress clock unchanged.
  Opening from
  the detail page starts at 0; continue-watching resumes; an item within the
  last 5% (at least 30 seconds) restarts from 0. Playback auto-resumes after a
  background pause, and the bar is not composed while the immersive Stage is
  open. The home header shows only the brand and a top-right avatar entry;
  tapping it opens the dedicated account page (profile, connection info with
  show/hide, switch account, playback preferences/cache, change password,
  appearance, downloads, server/user/library/task pages) instead of a popup.
  The account page's settings gear contains FN Connect connection preference,
  clear App cache, App log report and logout. Light/dark/system appearance
  switches the app palette through `AppThemeState`/`AppColors`. Login uses one
  submit button for direct server login and FN Connect authorization, selected
  by the entered address.
  Admin pages follow the native fnOS web/Flutter endpoints: server settings
  loads/saves `/v/api/v1/server/info` (+ `/server/gpu/list`) for server name,
  language, GPU/CPU decode, direct-link and file-monitor switches; user
  management uses `/manager/user/list|create|:guid|unlock` and
  `/manager/template/permission` for add/edit/delete/unlock and library
  permissions; media-library management uses
  `/v/api/v1/mdb/list|:guid|create|scan|scanall|refresh` plus authorized dirs
  from `/server/getAppAuthorizedDir`, with clickable detail, scan/refresh,
  edit, delete and add forms; task plans show `/task/schedule/list` and the
  global `/task/schedule/getSetting|set` switch.
  Offline downloads are implemented in `data/download/OfflineDownloadManager.kt`
  with `FntvOfflineDownloadResolver.kt` and `OfflineDownloadStore.kt`, separate
  from `playback_cache`: the detail page「下载」opens `DownloadSheet` (episode
  selection for TV/Season and quality from `/download/resolution/:guid`,
  default 原画), stores files under the app's external `FeiNiuDownloads`
  directory and indexes tasks in `downloads_index.json` using the native
  `MediaDownloads` field names. Original quality is a range-resumable
  `/media/range/:mediaGuid` download; server transcoded qualities request
  `/play/play` and concatenate the returned HLS segments. A 1.5s filesystem
  reconciler updates tasks/episode cards dynamically when a local file is
  deleted/damaged (「本地文件不存在」) or restored (「已下载」).「我的下载」shows
  downloaded and active/abnormal tabs with pause/resume/retry/delete.
  Regression coverage: `OfflineDownloadTest.kt`.
- `LoadLibraryPreviewsUseCase.kt` loads home previews in parallel and publishes
  them in library order. `HomeFeed.kt`
  selects first-screen images and `HomeShelf.kt` prefetches the next shelf and
  two cards ahead. Keep their sizes aligned with `PosterImage.kt`. The session's
  `PosterLoader` shares decoded bitmaps across tabs and reads original images
  from the private 128 MiB, three-day `PosterDiskCache`. Debug `HomeViewModel`
  preload timings measure image readiness, not presentation or scroll FPS.
- Shared services live in `platform/AppGraph.kt`: encrypted config, API client,
  repositories, loopback auth playback proxy and the single `PlayerController`.
  The window and Stage are separate Compose trees, so do not recreate these per
  composition. `AppViewModel`, `PlayerWindowViewModel` and `PlayerStageViewModel`
  share that controller. Keep attachment and detachment tied to the composables.
- Playback uses `CypressMediaPlayer` + `VideoPlayerComponent`. Auth-protected
  media goes through `LocalPlaybackProxy`; never hand a NAS URL with credentials
  directly to the SDK player. The proxy must swallow client connection resets:
  a seek/teardown closes the loopback socket and an uncaught exception would kill
  the app process. For HDR / Dolby Vision / 10-bit / 8K sources the repository
  asks the NAS for a compatibility transcode (`/v/api/v1/play/play`, H.264 +
  SDR) and the proxy rewrites the returned HLS playlist so every segment is
  fetched through the same authenticated loopback session. The direct
  `/media/range` stream remains the fallback. The same player is shared by the
  window panel and the Stage, so switching between 2D and VR formats keeps the
  playback position; the Stage is opened/closed by `AppRoot` based on
  `VideoFormat.isImmersive`.
- Verified against a fnOS NAS over LAN: login, continue-watching items,
  libraries, posters and playback stream relay all work. A Dolby Vision
  10-bit 4K sample episode is transcoded to 1080p H.264 SDR and plays in
  the normal window with `onPrepared 1920x1080` /
  `onStarted`; the compact floating `Toolbar` and top-left back attachment are
  visible on the headset, and playback auto-resumes after the headset wakes.
  An 8192x4096 VR180 SBS sample opens the Stage, is transcoded to
  4K and reaches `onPrepared 3840x1920` / `onStarted`; the window toolbar is
  not composed while the Stage is open. The emulator's 2D
  mirror does not capture the full-space Stage XR layer, so final video/HUD
  rendering still needs a real PICO headset.
- fnOS groups multi-file movies (VR180 episodes are the common case) into a
  virtual `Directory` item. Opening that folder must send
  `ancestor_guid=<media-db root>`, `parent_guid=<folder>` and
  `exclude_grouped_video=0`; sending only `ancestor_guid=<folder>` returns an
  empty list. `AppScreen.Library` carries `ancestorGuid`/`isFolder` through
  `LibraryViewModel` for this.
- 3D/VR: `VideoFormat` + `VideoFormatResolver` decide standard SBS/OU/MV-HEVC and
  180°/360° projection. `SphereMeshFactory` owns the equirectangular sphere and
  hemisphere meshes. Filename tokens include `LR`/`SBS`/`HSBS`, `OU`/`TB`, and
  `VR`/`180`/`360`; a `SAMPLE-..._LR_180.mp4` (8192x4096) resolves to
  `VR180_3D`. 2D→3D uses DA3 Small FP16 on Hexagon HTP V81 with overlapped
  parallel Oryon input prep, a 6-slot MediaCodec-timestamp frame-exact
  presentation queue (240/240 exact depth-video pairing on 24/25/30fps cinema
  with 0 dropped frames, plus 1280×720 JBU RGB re-snapping on 60fps nearest-depth
  frames), and GPU Pass D0–D4 (TAA-style 3×3 neighbourhood-clamped temporal
  stabilization with 3×3 max-RGB motion gating on pixel-aligned 518×518 NPU
  guides, dark-aware ±9-texel geodesic halo stripper with dark-crease/ribbon
  protection so hair wisps and dark outfits never erode into detached ghosts,
  1280×720 pure C∞ 13-tap star JBU, and RGB-guarded 7-tap C² depth-isophote
  tangent spline) feeding the V13 zero-quantization hardware tile-culled
  continuous stereo engine: cached 160×45 disparity-dilated `24×24` tile mask
  (`T1`), 100%-occupancy continuous 3-iter fixed-point interior pass (`M2a`),
  hardware-culled adaptive 10/13/16-step full-span IVT edge pass (`M2b`,
  strictly one-sided vertically-smoothed Jacobian stretch + dark-aware rim
  contamination rejection + purity-verified vertical true-plane lookup +
  anti-streak 3-tap vertical median bokeh + slope-adaptive analytical fold-rim
  AA writing exact continuous edge mask to alpha), and tile-culled 3×3 Sobel
  directional contour AA (`M3a/M3b`) blended smoothly by `stereoTex.a`. On real
  PICO hardware (SM8850P / Adreno 840 / Hexagon HTP V81), DA3 throughput
  measures ~29.6ms (~33.8fps) and the 3840×1080 V13 stereo pass measures
  ~4.18ms on curved cinema @ LIGHT / ~2.34ms cached (`depthD1..D4` ~1.81ms)
  with `qnn_context_priority=low` and `EGL_CONTEXT_PRIORITY_LOW_IMG`. PGS bitmap cues are uploaded to the GL subtitle layer and drawn per eye with the
  `Subtitle3DDistance` parallax.
  The procedural VR sphere/hemisphere is wound outward; its `RawMesh` must set
  `MeshIndexSizeType.UNSIGNED_SHORT`, and the `VideoMaterial` must use FRONT
  culling so the inside back faces are visible (double-sided or mismatched
  winding shows vertical strips). Keep the sphere on the default
  `DisplayMode.NONE`; `VideoDimensionMode.SIDE_BY_SIDE` already provides the
  stereo eye split. VR180 uses a face-varying spherical hemisphere with a
  user-adjustable FOV (90–180°, default 120°) and screen distance (5–30m,
  default 20m), so the dome stays smaller than a
  full 180° by default; VR360 keeps the full sphere. The Stage origin is at the
  user's feet, so the video dome is centered at `y=1.65` (PICO sample eye
  height). The Stage HUD is `panelSize(960.dp, 260.dp)` with CENTER alignment
  at `VrHudPosition.Home` by default, exit button inside
  the bar, subtitles at `(0, 1.33..1.97, -1.40)` according to subtitle height.
  The bar auto-hides after 5s while
  playing; a small “显示控制条” pill remains at the HUD position and a global
  tap/key bridge in `LaunchActivity` brings the bar back, so the next pinch or
  click does not need to hit a specific panel. The cross-shaped anchor supports
  direct dragging only. It moves freely in three Stage axes, faces the viewer
  and saves XYZ in metres on release. Keep the anchor input panel and collider
  fixed in Stage space throughout a pinch. A moving attachment reports its own
  inverse motion as part of local drag deltas. Only the visible HUD and active
  cross move until release. The planar player's advanced settings can restore
  the default if the bar is out of sight.
  Seeking commits on release; the HUD polls progress at 200ms and holds the
  seek target until the player reports completion (5s cap) instead of snapping
  back while the NAS transcode catches up.
  Exiting the Stage always restores `FNTVMainWindow` and returns to Home, even
  when the window was already minimized by a previous Stage entry.
  Media3 direct playback applies the planned or manually selected audio track
  after track discovery. DtsCoreRenderer keeps the FFmpeg decoder on the DTS
  core for audio/vnd.dts packets with intermittent HD extensions. Explicit
  DTS-HD stays intact. See DtsCoreStreamTest for regression coverage.
  HeadsetDownmixAudioProcessor mixes 3–8 channel PCM16
  to stereo with linked peak limiting before AudioTrack. Mono/stereo bypass it.
  See HeadsetAudioTest and AudioTrackSelectionTest for regression coverage.
  2D→3D and 4K SR live behind one “AI 画质” entry (PlayerPanel.AI /
  combined toolbar popup), not inside the picture settings.
- Debug builds expose `debug_server`, `debug_username`, `debug_password`,
  `debug_access_code`, `debug_https`, `debug_trust_all` and `debug_play_guid`
  intent extras for headset/emulator automation. Gate them with
  `AppGraph.debugBuild` (debuggable flag), never in release.
- Player HUD is an `AttachmentPanel` inside the Stage `SpatialView`. Subtitles
  use a client-side HLS WebVTT loader: the SDK player rejects HLS subtitle URIs,
  so the app parses `subtitle.m3u8` / `.vtt` itself. The Stage uses an
  `AttachmentPanel` for its cues.
- FN ID login uses the `FnIdLoginActivity` WebView OAuth helper; direct server
  login remains available.
- Build: `.\gradlew.bat assembleDebug` with the PICO Primer JDK 21.
- Tests: `.\gradlew.bat testDebugUnitTest` covers format detection and subtitle
  parsing.
- Known gaps: real-time 2D→3D, danmaku sources and Cypress audio-track selection. Embedded
  subtitles work through the client HLS WebVTT loader; advanced ASS styling
  (karaoke, effects) is not reproduced. The local PICO emulator runs with the standalone
  `swan_rls_spaceos_oversea` package and the AMD Vulkan ICD; login, home,
  library and search tabs are screenshot-verified there. Playback opens the
  full-space Stage and the auth proxy serves both Range requests and rewritten
  HLS segments, but the emulator video decoder reports `AMediaCodec` errors and
  the 2D mirror does not show the Stage video panel, so final playback rendering
  still requires a real PICO headset.





