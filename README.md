# Snow Window

Turn a **camera looking outside**, or just **one photo**, into a photorealistic, real-time **snow-covered window** on your TV — either as a **standalone native Android TV app (no laptop needed)** or via the **web studio** over AirPlay 2 / Chrome Cast.

Zero npm runtime dependencies. OpenGL ES 3.0 / WebGL2 GPU rendering. Strict Bring-Your-Own-Key (BYOK) privacy with zero embedded secrets.

---

### What it can show

- **Any camera with RTSP**, the video address many wired and plug-in cameras offer. Type the camera's address and the app looks for the video itself (Tapo, Reolink, Hikvision, Dahua, Amcrest, Axis, Uniview, Hanwha, Foscam, Ezviz, Eufy). For anything else, paste the whole `rtsp://` address. H.264 is the safest choice; H.265 depends on the TV.
- **An old phone** running a camera app that offers RTSP.
- **One photo.** No camera needed.
- **The demo yard**, with nothing to set up.

No camera yet? A wired [TP-Link Tapo](https://www.tapo.com/) is a good inexpensive choice, and is what this is built and tested with. Most battery cameras have no RTSP, and neither do Ring, Nest, Arlo or Blink. Encrypted `rtsps://` addresses, camera passwords containing `@`, and USB webcams on the TV are not supported.

---

## Option 1: Standalone Sony Android TV App (`android-tv/`, Zero Laptop)

Built specifically for **Sony Bravia 4K UR2** (Android TV 9 / API 28) and **Sony XR-55A80J OLED** (Google TV / API 29+) — and any Android TV / Google TV running Android 8.0+ (API 26+):

- **Hardware RTSP Decoding:** `Media3 ExoPlayer` decodes the camera's stream over TCP straight into an OpenGL `SurfaceTexture` (near-zero CPU copy), with **automatic fallback to the camera's smaller video** after 3 failed attempts, for example when two TVs share one camera (for makes whose smaller video is known).
- **1080p → Sony X1/XR 4K Upscale:** OpenGL ES 3.0 composite shader with aspect-ratio cover UV cropping + **3,200 tumbling, wind-swirled instanced snowflakes** in a single draw call (velocity-aligned shutter motion blur, power-law depth stratification with soft near-lens bokeh, 5-tap wide porch-light/streetlight halos, muted dark night sky) + optional **3D depth map occlusion** + crystalline window frost.
- **Day + Night Snow Twins & Native Screensaver:** Supports separate Day and Night Snow Twin slots (`auto` / `day` / `night` crossfade), **persistent `state.json`** across TV restarts, and a native **`DreamService` screensaver** selectable under **Settings → System → Ambient Mode / Screen Saver → Snow Window**.
- **No Typing Passwords With a TV Remote:** Serves a mobile setup & couch remote with **live Server-Sent Events (SSE)** sync, **QR code + 4-digit Pairing PIN** (`PinGuard` constant-time checks with 60s per-IP lockout after 6 wrong attempts, HTTP `429`), and D-pad **New PIN** rotation.
- **Works Without the Camera:** While the camera is connected and the app or screensaver is on screen, the TV keeps one picture per hour of the day (at most 24, about 10 MB, never leaving the TV). If the camera goes silent, the picture closest to the current time takes over, with the snow still falling, until the camera returns.
- **Built-In Demo Backyard:** Launches immediately with pixel-locked **Day** and **Night** snowy backyard demo assets before you even connect a camera.

### Install the APK via ADB (~2 minutes per TV)

1. Download **`snow-window-tv-<version>.apk`** from the [GitHub Releases](https://github.com/noahsw/snow-window/releases) page (built automatically by GitHub Actions on every `v*` tag with a persistent release signing key so future versions upgrade in place without wiping your settings or Snow Twins).
2. On your Sony TV:
   - Go to **Settings → System → About → Android TV OS build** and press **OK 7 times** to unlock Developer Options.
   - Open **Settings → System → Developer Options** and enable **USB debugging** (and **Network debugging** if shown).
   - Note your TV's IP address under **Settings → Network & Internet**.
3. From your Mac or PC on the same Wi-Fi (install `adb` on Mac with `brew install android-platform-tools`):
   ```bash
   adb connect <tv-ip>:5555
   # Accept the "Allow USB debugging?" prompt on your Sony TV screen
   adb install -r snow-window-tv-<version>.apk
   ```
4. Launch **Snow Window** from your Sony TV app row (or choose **Snow Window** as your Sony TV Screensaver under **Settings → System → Ambient Mode / Screen Saver**).
5. Set it up from your phone in three steps:
   1. **Scan the code** on the TV.
   2. **Choose your view:** a camera, a photo or the demo yard. A photo is cropped to the TV's shape on your phone and kept on the TV. Its snowy pictures are separate from the camera's, so you can switch back and forth. For a Tapo camera, the address is under *Device Info* and the user name and password are under *Advanced Settings → Camera Account* in the Tapo app.
   3. **Make it snow:** paste a Gemini or OpenAI key and tap once. The TV makes the snowy picture and the depth picture. If you let it keep the key, it makes the matching night (or day) picture by itself later.

### An Evening That Runs Itself

Once set up, there is nothing to operate. The yard is white at every hour, and only the falling snow changes: flurries at dusk, steady snow through the evening, and a quiet night from bedtime. The day shows the full look.

- It follows the clock, so a TV switched on at 8 PM joins the evening where it should be.
- Dusk is estimated from the date and time zone, usually to within about half an hour. No location is used. You can set the start time under **Advanced → Evening and light**.
- Picking a scene or moving a slider holds that look until the next evening begins. **Evening** on the TV, or **Go back to the evening now** on the phone, resumes it.
- The full look is your own. Tune it under **Advanced → Fine tuning**, then tap **Make this my everyday look**.

### TV Remote
- **Left / Right:** Pick another scene
- **Center / OK:** A gust of wind
- **Up / Menu:** Quick bar (Evening, scenes, Gust, Sound, Phone, and an Advanced button for Day/Night, Before/After and New PIN)
- **Down:** Show or hide the phone code and PIN
- **Play / Pause:** Start or stop *Blizzard Buildup*
- **Back:** Close what is open (press twice to exit)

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

Optional camera (RTSP) bridge on laptop (**zero-CPU H.264 fragmented MP4 passthrough** over `/ws/fmp4` + MSE with MJPEG fallback, plus automatic `stream1 → stream2` dual-TV fallback):
```bash
npm run install-ffmpeg   # or: brew install ffmpeg
```

---

## How the 1-Image AI Snow Twin & 3D Depth Occlusion Work (v1.4.0)

Since a mounted camera stays pointed at the same scene, you only generate **one** camera-locked snowy photo per lighting slot (**Day Twin**, plus an optional **Night Twin** for darker evening lighting) using **`gemini-nano-banana-3` (native 2K 16:9, falling back to `gemini-nano-banana-2.1` / `gemini-2.5-flash-image`)** or **`gpt-image-2.6-sunburst` (high quality, falling back to `gpt-image-2.6-flare`)**. Before you generate a Snow Twin, the app displays your **clean live camera video with falling snow and optional frost**. You can also generate an optional **1-click 3D Depth Map** (`1K` / `medium` quality, ~3¢ via Nano Banana 3) so distant snow falls *behind* trees, houses, and railings while close flakes drift in front — and open sky shows the **real live night/day sky** cleanly through. The slot defaults to **Auto** (matches current brightness automatically), both the Web Studio and TV phone companion display live previews, and optional **Auto-Capture** (off by default) can fill a missing Day or Night slot after 5 continuous minutes of steady lighting with a **hard lifetime cap of 2 images total** (~5¢ each):
- **Real-time lighting tracking & tumbling light-cone snow:** Compares live camera brightness/color against the base snapshot with highlight protection so clouds, dusk, and headlights tint the snow naturally — while falling irregular snow clumps swirl in coherent wind eddies, streak along their velocity vector, glow warmly inside 5-tap porch-light/streetlight spill cones, and stay subtle against dark night skies.
- **3D depth map occlusion & live sky preservation (optional):** Pixel-aligned grayscale depth map (`white = close foreground`, `black = flat solid open sky`) softly occludes distant snow layers behind nearby roofs, branches, and railings while preserving the real live dark sky at night (toggleable in both TV phone companion and Web Studio).
- **Camera stability & alignment:** Periodic brightness-invariant Sobel edge NCC alignment auto-corrects micro-shifts (`±3px` sub-pixel UV offset) during daylight so your Snow Twin stays locked onto the live scene.
- **Solid motion-gated pass-through:** A 9-tap coherent trimmed-mean + headlight spike cutout backed by a quantization-safe 4 Hz background model keeps moving cars, headlights, people, pets, and birds crisp and opaque while rejecting swaying branch flutter and sky cloud drift.
- **Progressive 0% → 100% buildup:** Organic drift noise dusts grass tips and railing tops first before burying the ground.

---

## Security & API Keys (BYOK)

Built safe for a **public GitHub repository** — zero embedded keys, zero telemetry:

1. **Use Once & Forget (RAM-only):** This is the default in the Web Snow Twin Wizard. On the TV, setup offers to keep the key so the second picture can follow by itself; untick that box to use the key once. A Gemini (`AIza…`) or OpenAI (`sk-…`) key used once is held in memory for that one job and discarded immediately — never written to disk, browser `localStorage`, or cookies.
2. **Optional Encrypted Local Vault (AES-256-GCM):** Opting into saving stores keys encrypted in `data/secrets.enc.json` (master key in `data/.vault-key`, owner-only `0600` permissions) on the host, or inside app-private encrypted storage on the TV.
3. **Optional `.env` / CLI Setup (Web Studio):** Run `npm run setup` for hidden masked terminal entry writing `.env` (`0600`), or copy `.env.example` to `.env`.
4. **Access Controls & Rate Limiting:** On the web server, `GET/POST/DELETE /api/secrets` are strictly **loopback-only** (`127.0.0.1` / `::1`, no proxy headers — LAN clients get `403`). On the Android TV app, all `/api/*` endpoints require the **4-digit Pairing PIN** with constant-time comparison and per-IP 60s lockout (`HTTP 429`) after 6 wrong attempts, plus one-click D-pad **New PIN** rotation.
5. **Secret Scrubbing:** Logs and error messages automatically redact Gemini keys, OpenAI keys, and RTSP passwords with `[REDACTED]`.

---

## Running Tests & CI

Every push and pull request runs Node.js and Android TV unit tests plus the APK build in [GitHub Actions](.github/workflows/ci.yml); pushing a `v*` tag automatically attaches `snow-window-tv-<tag>.apk` to a GitHub Release.

```bash
# Node.js web server, WebSocket, fMP4, alignment, QR, and secret vault tests
npm test

# Android TV Kotlin unit tests
cd android-tv && ANDROID_HOME=/path/to/android-sdk gradle testDebugUnitTest
```

## License

MIT — see [LICENSE](LICENSE).
