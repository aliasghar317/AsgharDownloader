# AsgharDownloader — source audit and build notes

## Runtime / yt-dlp

The app uses `io.github.junkfood02.youtubedl-android:library:0.18.1` and its
matching FFmpeg module. This library bundles an Android-compatible Python
runtime and yt-dlp package. Runtime updates must use
`YoutubeDL.getInstance().updateYoutubeDL(context, YoutubeDL.UpdateChannel._NIGHTLY)`.
Do not copy a generic upstream standalone `yt-dlp` zipapp into the library's
private runtime directory. That breaks its embedded Python launcher and can
cause `libpython.so: can't find '__main__' module` errors.

The previous standalone upstream binary is retained under `tools/` for source
history only; it is not packaged into the APK and is not used at runtime.

## YouTube

YouTube downloads use the library-managed yt-dlp runtime with QuickJS enabled.
The app no longer forces legacy `android,ios,tv_embedded` player clients; yt-dlp
selects its supported clients and challenge flow. User-provided Netscape cookies
remain optional and are passed only when present. Some videos may still require
valid signed-in cookies or may be unavailable due to platform restrictions.

## Other platforms

Facebook, Instagram, TikTok, X/Twitter, SoundCloud and other supported HTTP(S)
URLs continue through the shared yt-dlp download service. Platform support
remains dependent on upstream extractor support and each site's access rules.

## UI fixes

- Welcome dialog now places the animated gradient ASGHAR DOWNLOADER title above
  a bold, clearer usage / rights message.
- Home screen URL field height and spacing are reduced; quality label is now
  anchored below the YouTube sign-in panel to prevent overlap.
- Downloads screen displays the actual runtime yt-dlp version reported by the
  library, rather than a guessed version or `Unknown` placeholder.
- Update action uses the library's own NIGHTLY updater and reports successful,
  already-current, offline, and failed states separately.
- Internal Python/runtime file paths are not shown as user-facing download errors.

## CI build fix

The GitHub Actions workflow must not invoke `:app:downloadLatestYtDlp`. That
Gradle task is not registered by this project and caused the reported
`Task not found` failure. The workflow now proceeds directly to
`assembleDebug`; yt-dlp updates remain an in-app runtime operation through
`YoutubeDL.updateYoutubeDL(...)`.

## Verification

Run `./gradlew :app:assembleDebug` (or `./gradlew assembleDebug`) in an Android
build environment with dependency access. Then test a public YouTube video,
a Facebook video, and a second supported platform on a real ARM64 Android device.
A successful ZIP check and XML parse do not replace an APK build or real-device
network test.

## Latest fixes (6 reported problems)

1. **Start delay / stage texts** - "Extracting info", "Resolving streams", "Preparing player" are gone; only
   "Starting…" is shown until the transfer begins. yt-dlp now uses a persistent `--cache-dir`
   (filesDir/ytdlp-cache) so solved YouTube player data is reused by later downloads.
2. **Wasted data before the download** - the background page fetch (social sites) now reads only the
   `<head>` (max ~200 KB) and is skipped on resume; YouTube never triggers it.
3. **Pause/Resume size doubling** - size is tracked per stream file name (`StreamTracker`), so a stream is
   counted once. Progress % comes from real bytes. A stale thread can no longer mark a resumed task failed.
4. **Folder total MBs** - the real file size is read BEFORE the file is moved to Downloads (it used to be
   read afterwards = 0). Old entries are repaired from the published file.
5. **"Merging" as a title** - status words are never stored as a title; final title comes from the real
   video title / output file name. Old "Merging" entries are repaired automatically.
6. **Custom cookies** - pasted cookies are normalised to strict Netscape format (tabs, LF, JSON export,
   decimal expiry) and validated; clear, specific failure messages (no cookies / expired / blocked /
   bad format) are shown on the failed download. Default cookies logic is untouched.

## Round 2 fixes

1. **Slow start / 2-3 MB before download** - root cause found in yt-dlp's source: with cookies every YouTube
   download re-downloads the ~3 MB player (preprocessed-player cache is disabled in yt-dlp) and solves the JS
   challenge with QuickJS. YouTube now tries a FAST route first (visionOS client, no cookies, no JS, no webpage:
   starts in seconds, tiny data) and automatically falls back to the full cookie route if YouTube refuses it
   before any data arrives. Start watchdog: fast route 60 s, full route note after 30 s and a clear failure
   after 240 s (never "Starting" forever).
2. **MB jumping near the end** - yt-dlp now announces the real combined size (video+audio) before downloading
   (`--print before_dl:`), so the total is fixed from the first moment. Progress % / bar use real bytes.
3. **Cookies / VPN reasons** - clear messages: no cookies + blocked (VPN hint), expired/rotated cookies
   (export from private window), invalid format, start timeout.
4. **Audio folders** - MP3 downloads go to "<Platform> Audios" (YouTube Audios, Facebook Audios, ...) with
   their own count and total size.
5. **Progress bar** - same colours/animation as the "ASGHAR DOWNLOADER" title (sky-blue/violet/pink flow,
   pink glow, white-yellow streak); smooth time-based glide, never jumps back; moving light while "Starting".
