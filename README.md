# Snow Window

Turn a stationary **TP-Link Tapo 2K+ camera** (such as the Tapo C120) looking outside into a photorealistic, real-time **snow-covered window** on your **Sony TV** — either as a **standalone native Android TV app (no laptop needed)** or via the **web studio** over AirPlay 2 / Chrome Cast.

Zero npm runtime dependencies. OpenGL ES 3.0 / WebGL2 GPU rendering. Strict Bring-Your-Own-Key (BYOK) privacy with zero embedded secrets.

---

## Option 1: Standalone Sony Android TV App (`android-tv/`, Zero Laptop)

Built specifically for **Sony Bravia 4K UR2** (Android TV 9 / API 28) and **Sony XR-55A80J OLED** (Google TV / API 29+) — and any Android TV / Google TV running Android 8.0+ (API 26+):

- **Hardware RTSP Decoding:** `Media3 ExoPlayer` decodes the Tapo C120's H.264 stream over TCP straight into an OpenGL `SurfaceTexture` (near-zero CPU copy).
- **Locked-60fps 1080p → Sony X1/XR 4K Upscale:** OpenGL ES 3.0 composite shader + **1,400 instanced volumetric snow particles** in a single draw call (far mist, tumbling mid flakes with wind streaks, foreground lens bokeh) + crystalline window frost.
- **No Typing Passwords With a TV Remote:** The app serves a lightweight mobile setup & couch remote web page directly from the TV with a **QR code and 4-digit Pairing PIN** (`X-Snow-Pin` protects all API routes).
- **Built-In Demo Backyard:** Launches immediately with a pixel-locked snowy backyard demo before you even connect a camera.

### Install the APK via ADB (~2 minutes per TV)

1. Download **`snow-window-tv-v1.0.0.apk`** from the [GitHub Releases](https://github.com/noahsw/snow-window/releases) page (or build it from `android-tv/` below).
2. On your Sony TV:
   - Go to **Settings → System → About → Android TV OS build** and press **OK 7 times** to unlock Developer Options.
   - Open **Settings → System → Developer Options** and enable **USB debugging** (and **Network debugging** if shown).
   - Note your TV's IP address under **Settings → Network & Internet**.
3. From your Mac or PC on the same Wi-Fi (install `adb` on Mac with `brew install android-platform-tools`):
   ```bash
   adb connect <tv-ip>:5555
   # Accept the "Allow USB debugging?" prompt on your Sony TV screen
   adb install -r snow-window-tv-v1.0.0.apk
   ```
4. Launch **Snow Window** from your Sony TV app row!
5. Scan the **QR code** shown on your TV with your phone to:
   - Connect your **Tapo C120** (*Camera Settings → Advanced Settings → Camera Account* in the Tapo app), and
   - Create your **1-image AI Snow Twin** (RAM-only default, encrypted local vault option, or free manual upload).

### Sony TV Remote Shortcuts
- **Left / Right:** Cycle weather presets (`Light Flurries`, `Cozy Snow`, `Heavy Drift`, `Blizzard Buildup`, `Morning After`)
- **Center / OK:** Trigger an immediate **Wind Gust**
- **Up / Menu:** Open the D-pad quick bar (Presets, Gust, Split Before/After, Shader/Twin, Audio, Phone QR)
- **Down:** Toggle the phone pairing QR code & 4-digit PIN
- **Play / Pause:** Start/pause *Blizzard Buildup*
- **Back:** Dismiss overlay (press twice to exit)

### Build the Android TV APK From Source
Requires JDK 17+, Android SDK Platform 34, and Gradle 8.8:
```bash
cd android-tv
ANDROID_HOME=/path/to/android-sdk gradle testDebugUnitTest assembleDebug
# Output: android-tv/app/build/outputs/apk/debug/app-debug.apk
```

---

## Option 2: Web Studio (Mac / PC + AirPlay 2 or Chrome Cast)

```bash
npm start
```

Open:
- **Studio & Setup:** `http://localhost:3456`
- **Clean Fullscreen Sony TV View:** `http://<your-computer-ip>:3456/tv`
- **Phone Couch Remote:** `http://<your-computer-ip>:3456/remote`

Optional Tapo RTSP bridge on laptop:
```bash
npm run install-ffmpeg   # or: brew install ffmpeg
```

---

## How the 1-Image AI Snow Twin Works

Since a mounted Tapo C120 stays pointed at the same scene, you only generate **one** camera-locked snowy photo of that angle (re-run only if the camera is bumped):
- **Real-time lighting tracking:** Compares live camera brightness/color against the base snapshot so clouds, dusk, and headlights tint the snow naturally.
- **Live motion pass-through:** Moving people, cars, pets, and birds punch cleanly through the snow layer.
- **Progressive 0% → 100% buildup:** Organic drift noise dusts grass tips and railing tops first before burying the ground.
- **Real-Time Shader Mode (zero API key):** Available in both the web studio and Android TV app using sky exclusion, upward-facing ledge detection, and lawn affinity.

---

## Security & API Keys (BYOK)

Built safe for a **public GitHub repository** — zero embedded keys, zero telemetry:

1. **Use Once & Forget (Default — RAM-only):** Pasting a Gemini (`AIza…`) or OpenAI (`sk-…`) key in either the Web Snow Twin Wizard or the TV companion page uses it in memory for that single image call and discards it immediately — never written to disk, browser `localStorage`, or cookies.
2. **Optional Encrypted Local Vault (AES-256-GCM):** Opting into saving stores keys encrypted in `data/secrets.enc.json` (master key in `data/.vault-key`, owner-only `0600` permissions) on the host, or inside app-private encrypted storage on the TV.
3. **Optional `.env` / CLI Setup (Web Studio):** Run `npm run setup` for hidden masked terminal entry writing `.env` (`0600`), or copy `.env.example` to `.env`.
4. **Access Controls:** On the web server, `GET/POST/DELETE /api/secrets` are strictly **loopback-only** (`127.0.0.1` / `::1`, no proxy headers — LAN clients get `403`). On the Android TV app, all `/api/*` endpoints require the **4-digit Pairing PIN** displayed on the TV screen.
5. **Secret Scrubbing:** Logs and error messages automatically redact Gemini keys, OpenAI keys, and RTSP passwords with `[REDACTED]`.

---

## Running Tests

```bash
# Node.js web server, WebSocket, QR, and secret vault tests
npm test

# Android TV Kotlin unit tests
cd android-tv && ANDROID_HOME=/path/to/android-sdk gradle testDebugUnitTest
```

## License

MIT — see [LICENSE](LICENSE).
