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
