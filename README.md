# HeadSet (Neon Player)

A compact, dependency-free **PC Music Widget** built with Java (JDK 17+) and HTML/CSS/JS, featuring automatic album artwork & metadata identification, a 5-band equalizer, and mobile/Wi-Fi playback.

---

## Quick Start (Windows PC Widget)

1. **Double-click `HeadSet.exe`** (or run `START_WIDGET_WINDOWS.bat`).
   - Requires **Java 17 or newer** (auto-detects `JAVA_HOME`, `PATH`, or standard JDK folders).
   - Opens HeadSet in a compact desktop widget window with a system tray icon (`Open Player` / `Quit HeadSet`).
2. **Add Music**:
   - Click **+ Add music** in the player or library panel, or **drag and drop** audio files (`.mp3`, `.m4a`, `.aac`, `.wav`, `.ogg`, `.opus`, `.flac`, `.webm`) directly onto the widget.
   - Or place audio files directly into `HeadSet-Widget-App/music/` (used by `HeadSet.exe`) or `music/`.

---

## Automatic Album Cover, Artist & Metadata Identification

- **Embedded Tags**: Automatically reads embedded ID3v2 (`MP3`), MP4/M4A atoms, and FLAC Vorbis comments + embedded cover art.
- **Online Lookup**: When an uploaded or scanned song is missing cover art, album, or album artist, HeadSet automatically queries iTunes Search and caches high-resolution (`600×600`) album artwork and metadata under `music/.headset-cache/`.

---

## Repository Structure

| File / Folder | Purpose |
|---|---|
| `HeadSet.exe` | One-click Windows launcher for the compact PC Widget (`Launcher.cs`). |
| `START_WIDGET_WINDOWS.bat` | Batch launcher for the compact PC Widget (`run.bat widget`). |
| `run.bat` | Unified launcher (`run.bat widget` or `run.bat build`). |
| `MusicServer.java` | Dependency-free Java HTTP server, tag/artwork parser, and auto-identification backend. |
| `public/` | Web frontend (`index.html`, `style.css`, `app.js`, `favicon.svg`, `manifest.json`). |
| `music/` | Default music library folder when running `MusicServer.java` from the root. |
| `HeadSet-Widget-App/` | Widget runtime directory used by `HeadSet.exe` and `run.bat widget` (contains its own `MusicServer.java`, `public/`, and `music/`). |
| `Launcher.cs` | C# source for `HeadSet.exe`. |

> **Note:** If you edit `MusicServer.java` or `public/` in the root folder, copy those changes into `HeadSet-Widget-App/` as well so `HeadSet.exe` picks them up.

---

## Phone / Same Wi-Fi Access

When the server starts, it prints a **Phone/other** URL (for example `http://192.168.1.8:8080`). Open that address in your phone's browser on the same Wi-Fi network to stream your PC library.

For the **standalone offline Android app**, see the separate Android project folder (`../HeadSet/HeadSet.apk`).

---

## Keyboard Shortcuts (PC)

- `Space`: Play / Pause
- `←` / `→`: Seek backward / forward 5s
- `N` / `P`: Next / Previous track
- `S` / `R` / `M`: Shuffle / Repeat / Mute
- `L` / `E` / `Esc`: Toggle Library / Sound Settings / Close panels

---

## Running from IntelliJ IDEA / VS Code

1. Open the `neon-player` folder with **JDK 17+**.
2. Run `MusicServer.java` directly (`java MusicServer.java [port] [musicDir] [publicDir]`).
   - Set environment variable `HEADSET_WIDGET=1` to launch in compact widget mode; otherwise it opens in your default browser.
3. Edits to `public/*.html`, `style.css`, or `app.js` apply on browser refresh; edits to `MusicServer.java` require restarting the server.
