# Built-in audio source (fork note)

This fork of Orpheon (GPL-3.0, upstream: https://github.com/kota-zo/Orpheon) adds a built-in
audio source and download source, so songs listed by the public catalogs can be played and
downloaded without any extension, account or server.

Changes on top of upstream:

- `base/app/src/main/java/com/music/spotui/nativeaudio/BuiltinAudio.kt` (new): resolves the
  song's audio from YouTube with the NewPipeExtractor the app already uses for music videos
  (`YouTubeSource.findSong` / `findAudio` / `info`), picking the best M4A (AAC) stream. Cached
  in memory for 20 minutes.
- `base/app/src/main/java/com/music/spotui/extensions/Extensions.kt`: `audio()` falls back to
  the built-in source when no `audio-source` extension answers; `hasAudioSource()` and
  `hasDownloadSource()` are true while the built-in source is available. With no audio-source
  extension the built-in source is asked directly (no ISRC lookup or startup wait).
- `base/app/src/main/java/com/music/spotui/extensions/ExtensionAudio.kt`: preloads upcoming
  queue songs (up to 3 on Wi-Fi, 1 on mobile data) and resolves the first page's songs in
  parallel, so taps and skips start quickly.
- `base/app/src/main/java/com/music/spotui/nativeaudio/BuiltinAudio.kt`: keeps resolved stream
  addresses for hours (persisted across launches, until their googlevideo `expire`), retries a
  refused (403/410) address with a fresh YouTube client stream (visionOS / iOS, which need no
  PoToken), and falls back to title-only search when the catalog's artist metadata matches
  nothing.
- `base/app/src/main/java/com/music/spotui/ui/viewmodel/SearchViewModel.kt`: search results
  include playable YouTube results from the built-in source (`yt_<videoId>`), alongside the
  catalog's results.
- `base/app/src/main/java/com/music/spotui/extensions/MediaDataSource.kt`: a stream's own
  User-Agent header is kept (the system agent is only a fallback), so googlevideo addresses
  tied to a client's user agent play instead of returning HTTP 403.
- `base/app/src/main/java/com/music/spotui/data/offline/OfflineDownloader.kt`: a song no
  `download-source` extension takes is fetched from its YouTube stream (M4A); the existing
  checks (length, audio track) and encryption stay in place.

Lyrics, catalogs, equalizer and every other Orpheon feature are upstream's, unchanged.

Build: `.github/workflows/apk.yml` (debug APK artifact), or locally `cd base && ./gradlew
:app:assembleDebug`.

License: GPL-3.0, as upstream. Modifications are published under the same license.
