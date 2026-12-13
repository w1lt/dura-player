# Dura Player

A small, D-pad-friendly music player for the Kyocera DuraXV Extreme (E4810, Android 9, 240x320, non-touch flip phone). No AndroidX, no Gradle: plain framework APIs and a PowerShell build script.

## Features
- Songs, Artists, Albums, Singles; search for songs, artists or albums from the bar at the top of the menu
- Cover art everywhere (read from each file's embedded art), Spotify-style album page
- Artist page: Play all, then albums, then singles
- Resumes the last song, position, shuffle and repeat on launch
- Uses the phone's native bottom softkey bar (Kyocera `KCfpSoftkeyGuide`, via reflection; falls back to an on-screen bar elsewhere)

## Keys
Up/Down move, OK opens/plays, 2-9 jump to a letter, 0 jumps to search. On Now Playing: OK play/pause, Left/Right previous/next, 4/6 seek 10s, 1 shuffle, 2 repeat, right softkey toggles shuffle, CLR goes back.

## Build
Needs a JDK 17 and the Android SDK (platform 34, build-tools) under `%LOCALAPPDATA%\AndroidDev` (see the paths at the top of `build.ps1`).

```powershell
.\build.ps1 -Project . -Out out\DuraPlayer.apk
adb install -r out\DuraPlayer.apk
```

The script creates a debug keystore (`debug.keystore`) on first run; it is git-ignored.
