# IING STD Video — thumbnail candidate 0.2

Baseline `3f0d81b` is preserved at `backup-before-thumbnail-refresh`. The
thumbnail candidate is on `thumbnail-refresh`. Existing ExoPlayer and LibVLC
playback, gesture handling, controls and grid style are retained.

The home grid binds MediaStore identities including modification generation,
size and path grouping. It schedules visible cells on one background worker,
tries Android thumbnails and alternate frames, and uses an isolated FFmpeg
7.1.3 decoder when Android cannot find a usable frame. Images are bounded to
256×192, cached in a 6 MiB RAM cache and an approximately 32 MiB disk cache.
MediaStore changes trigger a debounced rescan and stale thumbnail cleanup.
Failed decodes are subject to an in-memory cooldown rather than permanent
failure markers. Work pauses during public playback or when the activity stops.
Private video storage and its thumbnail routine stay separate.

Build on Linux with JDK 17, Gradle 8.9, Android SDK 35 and NDK r27c. Run
`gradle :app:testDebugUnitTest :app:assembleDebug`. The build fetches the pinned
FFmpeg revision from the official mirror. To rebuild/relink the isolated
LGPL thumbnail decoder, run `tools/prepare-thumbnail-ffmpeg.sh SOURCE` and
`tools/build-thumbnail-ffmpeg.sh SOURCE NDK_LLVM_BIN BUILD LIBRARY` with bash.
No FFmpeg libraries are loaded by the player.

Physical validation is pending on Redmi Note 13 Pro Plus. First test MP4 and
legacy AVI/MPEG, then scroll, relaunch, and add/move/remove an indexed video.
A genuinely dark clip can still have a dark thumbnail. Unsupported codecs,
nonseekable providers, corrupt files, and Android media indexing can limit
thumbnail availability. The ARM64 candidate requires Android 8 or newer.

## 0.3 — physical feedback and thumbnail throughput

The 0.2 APK displayed AVI covers on the Redmi with a 715-item library, but
part of the grid loaded slowly. The 0.2 source is preserved in
`backup-thumbnail-physical-tested`.

The existing FFmpeg AVI decoder now runs first for AVI files. It reads the
opening frame without a full metadata probe when the container header gives
the codec and dimensions. Android and alternate-frame fallbacks remain.
Viewport requests are throttled instead of repeatedly postponed on scroll.
A single worker fills the rest of the cache gradually when the viewport is
idle, with a pause during playback, battery saver or moderate thermal load.
Successful covers move from the previous cache into persistent app storage
when possible. Cache remains capped at 96 MiB or 6,000 entries, and key
changes purge outdated images. Failed inputs are skipped temporarily across
restarts; a changed file gets a new key and can be tried immediately.
