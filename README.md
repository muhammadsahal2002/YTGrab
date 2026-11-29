# YTGrab

Android YouTube downloader built on NewPipeExtractor + FFmpeg. It's a port of a Termux yt-dlp script.

## Features
- Share a YouTube link into the app (or paste it)
- Video or playlist (folder named after the playlist, files numbered `01 - Title.mkv`)
- Optional start time and "skip last X seconds" trim (stream copy, no re-encode)
- Up to 1080p H.264 video, plus Bengali + English audio tracks when the video has both
- Embedded chapters, English subtitles, cover image
- cookies.txt support (`/storage/emulated/0/YouTube/Cookies/cookies.txt`)
- 4 parallel connections per stream
- Saves to `/storage/emulated/0/YouTube/Video/`

## Build
Push to GitHub -> Actions -> "Build APK" -> download the artifact `YTGrab-debug-apk`.

## If YouTube breaks
Bump `NewPipeExtractor` in `app/build.gradle.kts` to the newest release tag and rebuild.

## License
Uses NewPipeExtractor (GPLv3), so this project must be GPLv3 too. Add a LICENSE file (GitHub: Add file -> Create new file -> name it LICENSE -> "Choose a license template" -> GPL-3.0).
