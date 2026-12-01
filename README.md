# JB Player

A fast, **ad-free** video and music player for Android tablets, phones and Android TV that plays almost anything.

## Why I built this

I got tired of the ads in popular video player apps. Full-screen ads before a video starts, banners over the controls, and "watch an ad to unlock" features. All I wanted was to tap a file and watch it.

So I built my own player. JB Player has **no ads, no tracking, no analytics, and no account**. It only connects to the internet when you open a network stream yourself.

## Features

### Plays (almost) everything
Built on [libVLC](https://www.videolan.org/vlc/libvlc.html), the same engine that powers VLC:

- **Containers:** MKV, MP4, AVI, MOV, WebM, FLV, TS/M2TS, WMV, 3GP, OGG…
- **Video codecs:** H.264, HEVC/H.265, AV1, VP8/VP9, MPEG-2/4, Xvid/DivX… with hardware decoding and a software fallback
- **Audio:** MP3, FLAC, AAC, Opus, Vorbis, WAV, ALAC, APE, AC3, DTS, WMA…
- **Subtitles:** embedded tracks plus external `.srt`, `.ass/.ssa`, `.vtt`, `.sub`
- **Network streams:** HTTP(S), HLS, DASH, RTSP, RTMP, UDP, SMB, FTP
- **HDR:** HDR10, HDR10+, HLG and **Dolby Vision** (including portrait iPhone video) on TVs that support them
- If a device's hardware can't decode a file (for example 4K at 120 fps on some TVs), a message says exactly which format it can't handle

### Library
- Library with **Videos, Music, Folders, Recent and Favourites** tabs, thumbnails, search and sort
- **Swipe left or right** to move between tabs
- **NEW badge** on videos and songs added since you started using the app, until you play them
- **Filter** videos: new, not watched yet, continue watching, 4K, 1080p and above, HDR, portrait or landscape
- **Select several** files at once (long-press → Select) to favourite, share, hide or delete them together
- **Hide** files or whole folders (for example WhatsApp or screen recordings). They move to a "Hidden items" list that can be locked with a PIN
- Grid that adapts to the screen width in portrait and landscape, with resolution and FPS on every video
- "Continue watching" progress bars, and playback resumes where you left off
- **Mini player** bar at the bottom of the library while something is playing
- Long-press any file to **share, rename, delete or favourite** it
- **Favourites** tab, with a ♥ badge on favourite videos

### Player
- **Gestures:** swipe on the left for brightness, on the right for volume, sideways to seek. Double-tap the sides to skip ±10 s. Pinch to zoom.
- **Hold anywhere for 2× speed**, and let go to return to normal
- Playback speed from 0.25× to 4× (voice pitch stays natural)
- **Remembers per video:** speed, audio track, subtitle track and zoom
- **Subtitle style:** size, colour, bold, background box and position
- Audio and subtitle track selection, with sync adjustment for both
- Aspect modes: Fit, Crop, Stretch, 16:9, 4:3, 100%
- Screen lock and rotation buttons on the right, within thumb reach; repeat one/all, playlists, sleep timer
- **Picture-in-picture** floating window
- **Background music** with notification, lock-screen and Bluetooth/headset controls
- Optional background audio for videos
- Shows up under "Open with" for files and links from other apps

### Phones, tablets and Android TV
- One app for all three. Layouts adapt to the screen size.
- **Android TV:** full remote control (left/right to seek, OK to pause, Back to hide controls), a home-screen banner, and TV-safe margins

### Personalise
- **Accent colour:** pick from 18 colours in Settings. The app icon and TV banner change colour too.
- Settings page for the mini player, hardware decoding, background video and the thumbnail cache
- The current version and build number are shown under Settings → About

## Install

Download an APK from the build output (see below) and install it on your device. Most modern tablets and phones need `app-arm64-v8a-*.apk`; many Android TVs need `app-armeabi-v7a-*.apk`.

Requires **Android 7.0 (API 24) or newer**.

## Build from source

Requirements: JDK 17 and the Android SDK (platform 34).

```bash
git clone <this-repo>
cd Videoplayer
./gradlew assembleDebug
```

APKs are written to `app/build/outputs/apk/debug/`, one per CPU type plus a universal APK.

Install on a connected device:

```bash
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
```

## Tech

- Kotlin, Android Views and Material 3
- [libVLC for Android](https://code.videolan.org/videolan/vlc-android) 3.7.2 (16 KB page-size compatible)
- [Media3 ExoPlayer](https://developer.android.com/media/media3/exoplayer) 1.3.1 for Dolby Vision and rotated video on TVs whose decoders need it
- A foreground `MediaSession` service for background playback

## License & credits

Video decoding is powered by **libVLC** by the VideoLAN project, licensed under LGPL 2.1+, and by **AndroidX Media3**, licensed under Apache 2.0.
