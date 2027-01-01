# Ecosystem Standards & Discovery Assessment

Checked: 2026-12-30.

## 1. Home Assistant Discovery & Voice Protocols

| Standard | mDNS / Transport | Direction | Role in `Reboot Assistant` | Status |
|---|---|---|---|---|
| **OpenBot Gateway WebSocket** | `wss://<tailnet-host>/...` over Tailscale | Satellite <-> OpenBot host | **Primary out-of-the-box backend.** Standalone voice/agent execution, standalone widget feeds, push announcements, and remote visibility/control from OpenBot. | Planned (M4) |
| **OpenAI-Compatible HTTP/SSE** | HTTPS `/v1/audio/transcriptions`, `/v1/chat/completions`, `/v1/audio/speech` | Satellite connects to any server | Zero-vendor-lock-in delegation to Ollama, vLLM, LocalAI, llama.cpp, or cloud APIs per pipeline stage. | Planned (M4) |
| **ESPHome Native API** (`esphome/esphome` MIT `api.proto`) | `_esphomelib._tcp.local.` / TCP `6053` | Satellite advertises; HA discovers automatically | **Primary optional HA integration path.** Exposes Assist Satellite, media player/announce target, screen switch/brightness, wake-word selector, battery %, temperature, and custom controls in HA without custom integrations. | Planned (M5 — Modular) |
| **Wyoming Protocol** (`OHF-Voice/wyoming`, MIT) | TCP JSONL + raw PCM (the app does not advertise `_wyoming._tcp`) | Bidirectional (HA or local STT/TTS servers) | **Modular stage delegation.** Connect STT (Whisper), TTS (Piper), or intent endpoints speaking Wyoming; optionally advertise satellite endpoints. Note: `rhasspy/wyoming-satellite` Python repo was archived in early 2026 in favor of ESPHome voice protocol. | Planned (M5 — Modular) |
| **Home Assistant WebSocket & Assist API** | `ws://<ha>:8123/api/websocket` | Satellite connects to HA | Real-time state subscriptions for modular idle widgets (`HA_ENTITY_TILES`, weather/calendar helpers) and fast rule-based Assist pipeline calls. | Planned (M5 — Modular) |

## 2. SmartThings & Google Home Discoverability (Honest Assessment)

### Facts
- Home Assistant's native Matter integration acts as a Matter **controller** (and passes through existing Matter devices); it does **not** natively bridge arbitrary non-Matter HA/ESPHome entities outward to SmartThings or Google Home.
- Community Matter bridges—specifically **`Luligu/matterbridge` (`matterbridge-hass` plugin)** and community forks of **Home Assistant Matter Hub** (original repo entered End of Maintenance; e.g., RiDDiX fork)—expose HA entities outward over local IPv6/UDP multicast Matter multi-admin to Google Home, SmartThings, Apple Home, and Alexa.
- Pairing a local software Matter bridge into Google Home or SmartThings requires a physical ecosystem hub / border router on the same LAN segment (e.g., Google Nest Hub / SmartThings Hub v3 or Station).
- Android's official Matter SDK supports commissioning/controlling Matter devices, not turning a standard Android phone into a certified standalone Matter voice-assistant accessory.

### Inferences & Recommendation
- **Do NOT try to turn the Android APK into a direct Matter device or Matter voice satellite.** There is no standard Matter voice-satellite device type covering wake-word/STT/TTS pipelines, and production attestation requires CSA Device Attestation Certificates (DAC/PAA) plus IPv6 multicast hardware hub prerequisites.
- **What Google Home & SmartThings CAN realistically see (via Home Assistant):**
  1. Register `Reboot Assistant` in Home Assistant via **ESPHome Native API**.
  2. Expose selected companion entities—**screen on/off & brightness (as a Light/Switch), Do-Not-Disturb/Mute switch, announce trigger button/scene, battery level, and ambient sensors**—outward to Google Home and SmartThings through **`Matterbridge` (`matterbridge-hass`)** (recommended) or HA's SmartThings/Google Assistant integrations.
  3. **Voice streaming / full agent answers / custom OLED widgets** remain HA + OpenBot features; neither Google Home nor SmartThings will see the phone as a native Nest/Echo speaker replacement.
