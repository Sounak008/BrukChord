## What's New

- **Lossless & Hi-Res Karaoke** — Karaoke now works across lossless and hi-res streams including Tidal/addon MPEG-DASH (`.mpd` / `/dash/`), HLS (`.m3u8`), FLAC, WAV, ALAC, DSD (DSF/DFF), and SMB shares, plus all PCM bit depths (8-bit, 16-bit, 24-bit packed, 32-bit int, and Float32).
- **Universal Karaoke Decoding** — Added a headless Media3/FFmpeg/DSD decoder fallback with safe software FLAC preference, ALAC-via-FFmpeg routing, and automatic reopening on quality upgrades or rendition changes.
- **Built-In Resampler Fallback** — Added a pure-Kotlin polyphase Blackman-windowed sinc resampler (`48` / `88.2` / `96` / `176.4` / `192 kHz` → `44.1 kHz`) whenever the native resampler is unavailable or returns empty.

## Improvements & Fixes

- Fixed Karaoke getting stuck on **"Loading Standard vocal model…"** and **"Getting the vocals ready"** by clearing status transitions properly, preventing retry loops on failed loads, adding a 64 KB sliding cache read-ahead, and reusing a sequential `StereoStreamReader` across chunks.
- Fixed lossless Karaoke muting playback when the vocal slider was lowered below 100% by subtracting ExoPlayer's `streamOffsetUs` renderer timestamp offset and guarding against zero-padded timestamp mismatches.
- Fixed **Delete models** in Settings to also remove the Karaoke vocal model (`nvs-m-v1.pte`), include its size in the UI, and unload any active in-memory model if deleted.
- Fixed Karaoke on downloaded offline tracks bypassing `AudioCache`.
- Faster STFT/iSTFT processing using bulk `FloatArray` staging buffers.
- Added clear status notes and `TrackLog` diagnostics (visible in **Copy log**) for Karaoke decoding and errors.
- TV app updated to **v1.12.1** alongside the phone app.
