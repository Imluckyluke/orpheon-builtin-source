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
  include playable YouTube results from the built-in source (`yt_<videoId>`) after the catalog's
  own (originals, which find lyrics), the same recording only once.
- `base/app/src/main/java/com/music/spotui/video/YouTubeSource.kt`: YouTube search drops
  covers / remixes / lyric videos / karaoke / slowed variants unless the query asks for them, and
  ranks the artist's own art track ("Artist - Topic") and VEVO channels first; the automatic
  match is stricter (80% of the title's words, an official or the same artist's channel, length
  within seconds) so a wrong cover is no longer played in a song's place.
- `base/app/src/main/java/com/music/spotui/nativeaudio/BuiltinAudio.kt` (more): a refused stream
  is checked against another client and another audio stream before being handed to the player,
  and the artist / title are cleaned for the row and the lyrics lookup.
- `base/app/src/main/java/com/music/spotui/data/api/BuiltinHome.kt` (new): Home without a music
  account, built from the accountless catalog (albums and artists from a few broad searches, the
  user's recent artists first).
- `base/app/src/main/java/com/music/spotui/data/api/Api.kt`: an album / artist page of a catalog
  provider opens without a Spotify account, and Liked Songs shows the likes kept on the phone.
- `base/app/src/main/java/com/music/spotui/data/preferences/LocalLikes.kt` (new): liked songs kept
  on this phone for the built-in source's own results (`yt_<videoId>`) and catalog tracks
  (`deezer.<id>`), which Spotify's library cannot take.
- `base/app/src/main/java/com/music/spotui/di/SongPlayer.kt`: a like of a local / catalog track is
  kept in [LocalLikes] instead of being sent to Spotify and undone.
- `base/app/src/main/java/com/music/spotui/ui/components/LyricsShare.kt` / `ShareCard.kt` /
  `LyricsShareSheet.kt`: the picked lyric lines render as a 1080x1920 card and can go straight to
  Instagram's Story composer (or any app through the system chooser), besides sharing as text.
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
