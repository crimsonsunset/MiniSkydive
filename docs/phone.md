# MiniSkydive Phone Control (Android Standalone `.apk` & ADB)

MiniSkydive supports two ways to control an Android phone with real-time voice, screen annotations, and instant barge-in:

## Option 1 · Standalone Android App (`.apk`, No Computer or ADB Needed)

1. Download [**`MiniSkydive-Android.apk`**](https://github.com/MiG-NJU/MiniSkydive/releases/latest/download/MiniSkydive-Android.apk) directly onto your Android 11+ (`arm64-v8a`) phone and install it.
2. Open **MiniSkydive** and grant the 3 required permissions:
   - **Accessibility Service** (*MiniSkydive 实时语音控屏*) — on Android 13+, if the switch is grayed out, tap **Allow Restricted Settings** in *App Info → ⋮* first;
   - **Display Over Other Apps** (Floating Capsule & Screen Ink);
   - **Microphone** (built-in offline `SenseVoice-Small int8` + `Silero VAD` are pre-bundled inside the APK — **zero ASR key or model download required**).
3. Paste your OpenAI-compatible **Vision LLM** Base URL, Model ID, and API Key (one-tap **Paste** button next to every field), then tap **Save & Launch Floating Capsule**.

### Build and install from source (phone, XR glasses or emulator)

```bash
android/install_app.sh <adb-serial>              # build, test, install, grant permissions, turn on the service, start
android/install_app.sh <adb-serial> --no-build   # reuse dist/MiniSkydive-Android.apk
```

- Get the serial from `adb devices`. The screen must be on and unlocked, because Android only allows microphone use when the app starts on screen.
- Builds from every worktree are signed with one key, `~/.config/miniskydive/miniskydive-release.jks`, so updates install without an uninstall. Back it up. It is created from the first build if it is missing.
- Enter the model key in the app's settings on the device. To have the script set it, put `MINISKYDIVE_LLM_BASE_URL`, `MINISKYDIVE_LLM_MODEL` and `MINISKYDIVE_LLM_API_KEY` in `~/.cursor/secrets.env` (`chmod 600`). Never put a key in this repo. The script sends it over stdin and never prints it. Without those values, the settings on the device stay as they are.
- Send a typed command from the computer: `printf 'Open Settings' | adb -s <serial> shell content write --uri content://ai.miniskydive.app.adb/command`
- Read the steps and timing of the last command: `adb -s <serial> shell content read --uri content://ai.miniskydive.app.adb/trace`
- Send one raw drag in display pixels, for example to test an XR window handle: `printf '960 200 1300 200' | adb -s <serial> shell content write --uri content://ai.miniskydive.app.adb/drag`. The result is in `adb -s <serial> logcat -d -s MiniSkydive`

### Gemini Live mode (experimental)

Turn on **Gemini Live mode** in the app, enter an OpenRouter key in that section, then tap **Save and start**. Turn it off the same way to return to screenshot mode. No rebuild is needed.

- Your voice and the screen go to Gemini 4 Live from the moment you start talking until the request ends. The badge shows a red **Streaming** during that time. An idle connection may stay open, but no audio or screen is sent on it.
- Say "stop", or tap **Stop**, to end the current request. Losing the connection also ends it.
- Typed commands still use the model in the **Model** section, so that needs its own key.

---

## Option 2 · Control from Desktop via USB or Wireless ADB

1. On your Android phone, enable **Developer Options → USB Debugging** (and *USB Debugging (Security Settings)* on Xiaomi/HyperOS so touch injection is permitted).
2. Connect the phone via USB cable (or wirelessly via `adb connect <phone-ip>:5555`) and tap **Allow USB debugging** on the phone screen.
3. Switch MiniSkydive's **Control Target** to **Android Phone (ADB)** in any of three ways:
   - **macOS App (`.dmg`)**: Open **Settings → General → Control Target** → select **`Android Phone (ADB)`** → click **`Open Live Phone Mirror`**.
   - **Windows App (`.exe`)**: Click **`⚙`** on the Floating Bar → select **`📱 Android Phone (ADB)`** → **Save & Apply**.
   - **CLI / Source**: Run `./start_phone.sh` (or `skydive-agent serve --target phone --live`) and open `http://127.0.0.1:8790/phone`.

## Features

- **100% Bundled Offline Speech Engine**: Pre-packaged `SenseVoice-Small int8` + `Silero VAD` inside the `.apk` — works offline on all Android ROMs without Google Play Services or first-launch HuggingFace downloads.
- **Automatic Orientation Sync**: Tracks portrait (`1080×2400`) and landscape (`2400×1080`) rotation automatically with subpixel touch mapping.
- **Natural Touch Gestures & Screen Ink**: Tap, double-tap, long-press, drag, natural edge-safe touch scrolling, and floating screen annotations (`pen`, `marker`, `circle`, `ellipse`, `label`, `caption`).
- **Chinese / Unicode Input & Direct App Launch**: Native Accessibility `ACTION_SET_TEXT` / clipboard input plus built-in package aliases for 30+ popular apps (`WeChat`, `Alipay`, `Meituan`, `Taobao`, `JD`, `Xiaohongshu`, `Douyin`, `Bilibili`, `Chrome`, `Settings`, etc.).
