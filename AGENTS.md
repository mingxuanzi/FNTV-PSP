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
- Player UX: 2D, SBS, OU and MV-HEVC use the saved cinema switch.
  Turning it off returns the same player to the system room window and
  preserves position and pause. VR180/360 always use the Full-Space
  Stage (`FNTVPlayerStage`). While the Stage is opening, `AppRoot`
  shows `StageLaunchOverlay` (with Cancel/Back) and waits for `ON_RESUME` + live
  `player.state.value` before calling `openStage` so cold-start wakeups never
  race or bounce back. The browse window defaults to `1920x1200` and can grow to
  `2700x1800`; the whole 2D UI is scaled from a `1440dp` design baseline so text
  and controls grow with the window. Half-SBS / half-OU frames keep the
  full-frame eye aspect; only true full-SBS/full-OU frames use the 2x split.
  The planar window ambient spill (`WindowLightSpill` / 影片氛围光) has been removed;
  the GPU renderer's 32x18 readback (`AmbientLightSampler`) now drives real-time
  screen light bounce inside the Full-Space Immersive Cinema Environments.
  `ImmersiveCinemaRig` rigidly parents `videoEntity` under `cinemaRig.rootEntity`
  (room-local screen slot coords, single-matrix seat teleport, atomic same-frame
  environment+mesh+pose swap, aspect-keyed mesh reuse, and memoized
  `InteractionTargetCache` for zero-JNI `SpatialView.update` on subtitle ticks)
  so screen positioning never jitters when switching seats, environments, or
  bitrate/resolution variants.
  The Stage `PlayerHud` exposes a dedicated「沉浸环境」entry
  (`PlayerPanel.ENVIRONMENT`) with 3 preview cards side-by-side (remembering the
  last-selected environment, defaulting to `IMAX_THEATER`). Rebuild and check
  the v8 rooms using `tools/environments/README.md`. Keep Cycles-authored
  architectural lighting, linear HDR probes (64 px cubemap faces at runtime)
  and real-time movie light separate. Previews use the project's local demo
  film on a temporary screen removed before probe capture and GLB export.
  1) `imax_theater.glb` (7.01 MiB, 13 primitives including both templates)
     and `imax_ibl.hdr` use a curved 15.6 m screen, lit velvet drapes, acoustic
     panels, 4K baked wool carpet, sconces and a projection booth. The 130 seats use
     two `MeshInstancesResource` batches. The nearest 16 use the original
     9,897-triangle Tripo P2.0 template, the other 114 use a 746-triangle
     template. Choose both batches on seat changes, never on head movement.
  2) `penthouse_cinema.glb` (21.95 MiB, 20 primitives, 70,903 triangles)
     and `penthouse_ibl.hdr` use five native Tripo P2.0 furniture/plant assets,
     smoked oak, wool, travertine, walnut, linen, cove lighting, speakers and
     a rear bar. The sofa has 9,257 triangles including 24 armrest repairs in one draw. At the
     rear bar sample its UV1 diffuse bake with the shadow of the woven throw.
     Other seats use the original PBR finish. Six panes engage the bronze
     frame by 18 mm on each edge. Keep the 12,288×4,752 ASTC night backdrop
     (`victoria_peak.ktx`, 14 mips) independent of the dimmer. Retain the
     CC BY-SA 4.0 photo attribution in `assets/credits/VictoriaPeak.txt` and
     the 3,072 px embedded fallback. Load and release the KTX with this room.
  3) `void_cinema.glb` (1.52 MiB, one two-triangle PBR floor) uses no IBL.
     Bounded spotlights fade into black. `ObsidianReflection` uses the existing
     32×18 sampler, combines stereo eyes into 16×9 colours and updates 1,972
     vertex-colour bytes on a blurred virtual reflection of the fitted screen.
  All rooms retain four seat IDs and 15%–135% room brightness. For IMAX and
  Penthouse keep one shadow-free directional light for real-time PBR, UV0
  tiling with clamped UV1 room irradiance where needed, and colour-modulated
  diffuse bakes on matte architecture. `ImmersiveCinemaRig` stages room changes
  while the previous room remains active. Keep the video decoder and surface
  alive during moves and keep movie exposure independent of the room dimmer.
  `CinemaResolution` treats 2560×1440 as the inclusive fnOS 2K limit, allowing
  rotation. Above it on the selected original OR the decoded stream, hide SR,
  persist OFF and render at native size. Unknown dimensions keep SR pending.
  Check this before stereo splitting. Preserve the separate 2D→3D controls.
  `CinemaHandoff` opens a soft spherical iris from the centre outwards.
  During a live change of room, keep a central opening for the movie and
  animate the iris with the architectural light once the new room is ready.
  Keep the bound output and camera fixed. Seat changes stay immediate.
  When resolving a new episode, source or quality inside a revealed cinema,
  retain the SpatialView and its room across the temporary empty playback
  plan. Release the old video binding and bind the new decoder at its own size.
  For native cinema outputs above 4096×2160 pixels,
  `NativeCinemaColorLut` caches the display transform, evaluates high-curvature
  colours and the moving reveal edge directly and
  retains the full output size in eight preemptible strips. Fall back to the
  normal shader on setup failure. The direct YUV path requires a ten-bit
  decoder format, a matching limited-range BT.2020 PQ or HLG frame and
  `GL_EXT_YUV_target`. Keep the RGB path for other buffers, including
  SDR compatibility transcodes. Keep blue noise on texture unit 7 when
  combining AI stereo and 4K SR. Hold the Media3 transport until the first
  reveal, including direct VR180 and VR360 output. Keep the fallback timer
  tied to a usable surface and respect user pause. Never rearm the clock
  hold for seat or environment changes.
  The Stage timeline uses the same Compose seek control in a separate,
  transparent attachment mapped to the measured HUD row. It shares the
  visual HUD parent and holds the hide timer during scrubbing. Keep Android
  setProgress on that control. Never duplicate it on the attachment.
  The room picker and controls share their HUD parent. Only the active
  panel receives input. Keep live progress and telemetry off hidden panels.
  Verify Spatial FPS, PxrMetric and actual film cadence on hardware.
  Regression coverage includes `ImmersiveEnvironmentTest.kt`,
  `StageGroundAnchorTest.kt`, `CinemaHandoffTest.kt`, `SeekBarGestureTest.kt`, `CinemaResolutionTest.kt`, `CinemaSignalTest.kt`,
  `ObsidianReflectionTest.kt`, `CinemaStartTest.kt`, `Stereo2D3DTemporalHarnessTest.kt` and
  `tools/environments/verify_cinema_assets.py`.
  Entering `FNTVPlayerStage` runs a one-shot ground & head-height calibration via
  `StageGroundLocator` (`HMDTrackingProvider` tail-cluster settlement plus optional
  `PlaneTrackingManager` `FLOOR` refinement when `com.picovr.permission.SPATIAL_DATA` is
  granted), anchoring the cinema room/IBL, VR dome, HUD, lock orb and subtitles to the
  viewer's real horizontal pose and measured head-to-floor height (re-anchored on system
  Recenter via `LocalSpatialContainerRecenterManager`, warm `ON_RESUME`, or the HUD「重新定位」
  button). Non-credential immersive settings (cinema mode, environment, per-environment seat,
  per-environment ambient brightness & screen bounce intensity, HUD position) persist in
  `fntv_playback_prefs` with transparent migration fallback from legacy encrypted prefs. Player
  shell, video and toolbar state are split so progress ticks do not recompose the
  video surface or the whole app. Settings/format/subtitle/episode/source panels
  open as `SpatialPopup`s from the bar; the settings panel includes the FeiNiu
  advanced controls for hardware/software decoding, video details and Dolby
  Vision. Subtitles are selected in the same popup; the app reads the NAS HLS
  WebVTT subtitle playlist (`subtitle.m3u8` / `.vtt`) and renders cues using
  the GPU renderer or the overlay in `WindowMovieLayer`. The settings and
  subtitle panels share `SubtitleSettings`. Font size defaults to 100% and
  scales text or the entire PGS cue from 50% to 200% in 5% steps. The Media3
  factory in `PgsSubtitleParser.kt` splits two-object PGS samples before decoding,
  transcodes non-UTF-8 embedded SubRip/SSA/VTT samples and SSA `CodecPrivate`
  headers via `SubtitleTextDecoder`, and strips ASS vector drawing commands
  (`{\p1}...{\p0}`). `FastStartMatroskaExtractor` decompresses Matroska
  `ContentCompression` (default/explicit zlib, `scope=2/3` `CodecPrivate`, text
  header stripping, laced blocks) before Media3 null-truncation and maps legacy
  `S_TEXT/SSA` to `S_TEXT/ASS`. Sidecar `/subtitle/dl` and HLS subtitle fetches
  keep raw bytes before `SubtitleTextDecoder` (UTF-8/16/32, GB18030, Big5,
  Shift-JIS, EUC-KR, Windows-1252).
  Composite both images at their original offsets before scaling or applying
  parallax. `SubtitleParser` merges overlapping text cues across VTT segments
  (regression coverage: `SubtitleParserTest.kt`, `MatroskaSubtitleCompressionTest.kt`).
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
  The bar auto-hides after 5s while playing. A tap on the distant shell
  can also hide it in cinema or VR. Keep controls in front of the shell
  and use the global tap/key bridge to bring the bar back when hidden.
  The cross-shaped anchor supports
  direct dragging only. It moves freely in three Stage axes, faces the viewer
  and saves XYZ in metres on release. Keep the anchor input panel and collider
  fixed in Stage space throughout a pinch. A moving attachment reports its own
  inverse motion as part of local drag deltas. Only the visible HUD and active
  cross move until release. The planar player's advanced settings can restore
  the default if the bar is out of sight.
  Seeking commits on release; `SeekBarGesture` drags relatively from current
  progress while held (tighter `thumbDragSlopPx` on the dot, hover-safe pointer loop,
  and only clicking the track outside the dot jumps), and the
  HUD polls progress at 200ms and holds the seek target until the player reports
  completion (5s cap) instead of snapping back while the NAS transcode catches
  up. Progressive cache `onPlayhead` cancels stale prefetch and idle non-block-0
  in-flight downloads on seek jumps (with a short prefetch cooldown), mid-block
  seeks stream directly, and async MKV `Cues` uses `withoutPlayheadTracking()`.
  Cold Stage entry retries `minimizeWindowContainer("FNTVMainWindow")` via
  `ensureMainWindowMinimized` (40ms poll, deadline measured from `sceneEntryMs`),
  early-converges `StageGroundLocator` with parallel plane loading on entry,
  starts playback as the iris opens, and exiting the Stage calls
  `restoreWindowContainer("FNTVMainWindow")` before `closeStage` so it always
  returns to Home, even when the window was already minimized by a previous Stage entry.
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





