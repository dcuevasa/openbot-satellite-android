# openbot-satellite-android (`OpenBot Orbit`)

Lean, native Kotlin Android voice satellite and OLED/LCD ambient display shell designed to repurpose older Android phones (`minSdk 26`, Android 8.0+) as dedicated 24/7 home assistants for **OpenBot** and **Home Assistant**.

Licensed under **Apache License 2.0** (see [LICENSE](LICENSE) and [NOTICE](NOTICE)).

## Design Goals

- **Lean native stack:** Kotlin + classic Android Views / hardware `Canvas` (no WebView, Flutter, or React Native runtime overhead on 1–2 GB RAM phones).
- **OLED-first modular ambient UI:** True `#000000` idle canvas, bounded pixel shifting + quadrant shifts for burn-in mitigation, customizable widget slots (`CLOCK`, `WEATHER`, `CALENDAR`, `HA_ENTITY_TILES`, `LAST_ANSWER`, `DEVICE_HEALTH`), and reactive animations only while active.
- **Per-device performance tiers:** `TIER_0_ULTRA_LIGHT` (15 fps active), `TIER_1_BALANCED` (30 fps active), and `TIER_2_HIGH_CRAFT` (60 fps active + glow/particles). All tiers enforce **0 Hz idle redraws** (event/minute-tick driven only).
- **24/7 kiosk control:** Runtime-toggleable Default Home Launcher (`CATEGORY_HOME` alias), optional ADB Device Owner LockTask, `FLAG_KEEP_SCREEN_ON`, and Android 14/15-compliant boot/power-loss recovery (starting the microphone foreground service only from a visible `TOP` activity).
- **Local-first, pluggable backends:** Per-stage execution locality (`ON_DEVICE` vs `REMOTE_BACKEND`) supporting `microWakeWord`, `sherpa-onnx`, Wyoming, ESPHome Native API, Home Assistant Assist/WebSocket, OpenAI-compatible APIs, and the OpenBot Gateway over Tailscale.
- **HA ecosystem discovery:** Planned native mDNS discovery via `_esphomelib._tcp.local.` (ESPHome Native API) and optional `_wyoming._tcp.local.`.

## Module Layout

| Module | Responsibility |
|---|---|
| `:app` | Application shell, `MainActivity`, `VoiceSatelliteService`, `BootRecoveryReceiver`, `KioskDeviceAdminReceiver` |
| `:core:contracts` | Pure Kotlin SPI contracts (`WakeWordEngine`, `VadEngine`, `SttProvider`, `ConversationAgent`, `TtsProvider`, `VisualTuningConfig`, `WidgetSlotConfig`) and unit tests |
| `:feature:ambient-ui` | Modular widget grid, OLED/LCD burn-in controller, reactive Canvas animations |
| `:feature:kiosk` | Default Home Launcher toggle, LockTask enrollment, boot recovery, OEM battery checklist |
| `:feature:voice-local` | Apache-2.0 on-device audio adapters (`microWakeWord` / LiteRT, `sherpa-onnx`, Android TTS fallback) |
| `:feature:protocol-ha` | ESPHome Native API (`api.proto`), Wyoming TCP JSONL+PCM, Home Assistant WebSocket & mDNS |
| `:feature:protocol-openbot` | OpenBot Gateway WebSocket (Tailscale) and OpenAI-compatible REST/SSE adapters |

## Documentation

- `docs/ARCHITECTURE.md` — System architecture, protocols, security, and plugin boundaries *(authored by Solution Architect)*.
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
