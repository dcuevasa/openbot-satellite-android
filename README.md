# openbot-satellite-android (`OpenBot Orbit`)

Lean, native Kotlin Android voice satellite and OLED-first ambient display shell designed to repurpose older plugged-in Android phones (`minSdk 29`, Android 10+) as dedicated 24/7 standalone home assistants for **OpenBot**, with optional modular **Home Assistant** discovery later.

Licensed under **Apache License 2.0** (see [LICENSE](LICENSE) and [NOTICE](NOTICE)).

## Design Goals

- **Lean native stack:** Kotlin + classic Android Views / hardware `Canvas` (no WebView, Flutter, or React Native runtime overhead on 2 GB RAM phones).
- **Standalone OpenBot-first:** Pairs directly to the OpenBot Gateway over Tailscale out of the box (no Home Assistant prerequisite). Home Assistant (ESPHome Native API, Wyoming, WebSocket) stays cleanly modular in `:feature:protocol-ha` for later deployment.
- **OLED-first modular ambient UI:** Default `DisplayPanelType.OLED` with true `#000000` idle canvas, `DisplayCutout` edge-to-edge layout, bounded pixel shifting + quadrant shifts for burn-in mitigation, customizable widget slots (`CLOCK`, `WEATHER`, `CALENDAR`, `LAST_ANSWER`, `DEVICE_HEALTH`, plus optional `HA_ENTITY_TILES`), optional LCD fallback, and reactive animations only while active.
- **Per-device performance tiers:** `TIER_0_ULTRA_LIGHT` (15 fps active), `TIER_1_BALANCED` (30 fps active), and `TIER_2_HIGH_CRAFT` (60 fps active + glow/particles). All tiers enforce **0 Hz idle redraws** (event/minute-tick driven only).
- **24/7 always-plugged-in kiosk & thermal safety:** `RoleManager` (`ROLE_HOME`) onboarding + runtime-toggleable `KioskHomeLauncherAlias`, optional ADB Device Owner `LockTask` (`setLockTaskFeatures`) with graceful non-DO fallback, hidden 5-tap/long-press + salted-SHA-256 PIN admin escape hatch, `FLAG_KEEP_SCREEN_ON`, `PowerManager.OnThermalStatusChangedListener` throttling + AC-loss/battery-temperature telemetry, and Android 12–15-compliant boot/power-loss recovery (starting the microphone foreground service only from a visible `TOP` activity).
- **Accurate, clash-free on-device wake word:** Default **`microWakeWord` v2 `"Okay Nabu"`** paired with the v2 `vad.tflite` speech gate, plus **`"Hey Jarvis"`** bundled as a 1-tap Settings switch for rooms with Google Home speakers. Mainstream smart-speaker triggers (`Alexa`, `Echo`, `Hey Google`, `Okay Google`, `Hey Siri`) are excluded from bundling; the modular `WakeWordEngine` SPI stays open for `sherpa-onnx` or custom models.
- **Pluggable backends & future HA discovery:** Per-stage execution locality (`ON_DEVICE` vs `REMOTE_BACKEND`) supporting OpenBot Gateway over Tailscale, OpenAI-compatible HTTP/SSE, and optional future ESPHome Native API (`_esphomelib._tcp.local.`), Wyoming (`_wyoming._tcp.local.`), and HA Assist/WebSocket.

## Module Layout

| Module | Responsibility |
|---|---|
| `:app` | Application shell, `MainActivity`, `VoiceSatelliteService`, `BootRecoveryReceiver`, `KioskDeviceAdminReceiver` |
| `:core:contracts` | Pure Kotlin SPI contracts (`WakeWordEngine`, `VadEngine`, `SttProvider`, `ConversationAgent`, `TtsProvider`, `VisualTuningConfig`, `WidgetSlotConfig`, `BundledWakeWord`) and unit tests |
| `:feature:kiosk` | `RoleManager` (`ROLE_HOME`) & `KioskHomeLauncherAlias`, Device Owner `LockTask` (`setLockTaskFeatures`) + fallback, 5-tap/PIN escape hatch, `PowerManager` thermal & AC/battery-temp monitor, boot/FGS start policy, OEM 80% charge checklist |
| `:feature:ambient-ui` | OLED-first modular widget grid, `DisplayCutout` safe insets, burn-in controller, LCD fallback, reactive Canvas animations |
| `:feature:voice-local` | Apache-2.0 on-device audio adapters (`microWakeWord` v2 `okay_nabu`/`hey_jarvis` + `vad`, `sherpa-onnx`, Android TTS fallback) |
| `:feature:protocol-openbot` | **M4 (Primary):** OpenBot Gateway WebSocket (Tailscale) and OpenAI-compatible REST/SSE adapters |
| `:feature:protocol-ha` | **M5 (Modular / Optional):** ESPHome Native API (`api.proto`), Wyoming TCP JSONL+PCM, Home Assistant WebSocket & mDNS |

## Documentation

- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) — System architecture v1.0, `minSdk 29` policy, protocols, security, and plugin boundaries.
- [docs/REUSE_INVENTORY.md](docs/REUSE_INVENTORY.md) — Apache-2.0-compatible OSS reuse matrix and excluded licenses.
- [docs/ECOSYSTEM_STANDARDS.md](docs/ECOSYSTEM_STANDARDS.md) — Home Assistant discovery standards and honest SmartThings / Google Home / Matter evaluation.
- [docs/ROADMAP.md](docs/ROADMAP.md) — Milestones `M0`–`M5` and acceptance checks.

## Building & Testing (Ubuntu WSL)

```bash
# Inside WSL at ~/workspace/openbot-satellite-android
bash scripts/build-wsl.sh
```

Remote ADB verification against a phone tunneled to the host:

```bash
ADB_SERVER_SOCKET=tcp:127.0.0.1:15037 adb devices
ADB_SERVER_SOCKET=tcp:127.0.0.1:15037 adb install -r app/build/outputs/apk/debug/app-debug.apk
```
