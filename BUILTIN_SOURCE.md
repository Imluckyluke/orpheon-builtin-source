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
  `hasDownloadSource()` are true while the built-in source is available.
- `base/app/src/main/java/com/music/spotui/data/offline/OfflineDownloader.kt`: a song no
  `download-source` extension takes is fetched from its YouTube stream (M4A); the existing
  checks (length, audio track) and encryption stay in place.

Lyrics, catalogs, equalizer and every other Orpheon feature are upstream's, unchanged.

Build: `.github/workflows/apk.yml` (debug APK artifact), or locally `cd base && ./gradlew
:app:assembleDebug`.

License: GPL-3.0, as upstream. Modifications are published under the same license.
