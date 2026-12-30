# Architecture — `openbot-satellite-android` (`OpenBot Orbit`)

> **Status:** Architecture v0.2 (aligned with M0 scaffold; no heavy feature implementation yet)  
> **Package / App ID:** `ai.openbot.satellite`  
> **License:** Apache-2.0 ([LICENSE](../LICENSE), [NOTICE](../NOTICE), [REUSE_INVENTORY.md](REUSE_INVENTORY.md))  
> **Platform Target:** Lean native Android (Kotlin `2.2.10` + AGP `9.2.1`, classic Views / hardware `Canvas` on platform `Activity` — zero Compose/WebView/Flutter runtime), `minSdk 26` (Android 8.0 Oreo, `armeabi-v7a` + `arm64-v8a`), `compileSdk 37` / `targetSdk 37`, JVM toolchain 17

---

## 1. Goals & Architectural Principles

Repurpose older Android phones into dedicated, 24/7, visually sharp home-assistant appliances backed by **OpenBot** (Windows host, WSL-first Docker stack, Tailscale tailnet) and **Home Assistant (HA)**—without WebView, Flutter, or React Native runtime overhead on 1–2 GB RAM devices.

Core principles:
1. **Local-first, per-stage pluggable:** Keep wake word, VAD, offline Tier-0 commands, and optional local STT/TTS on the phone (`ExecutionLocality.ON_DEVICE`), while letting the user delegate any stage to a standards-based remote backend (`ExecutionLocality.REMOTE_BACKEND`: Wyoming, OpenAI-compatible HTTP/SSE, HA Assist, ESPHome Native API, or OpenBot Gateway) with automatic `offlineFallbackToLocal`.
2. **Standards-based ecosystem discovery:** Speak Home Assistant's native voice-satellite protocols (**ESPHome Native API** via `_esphomelib._tcp.local.` primary, **Wyoming** via `_wyoming._tcp.local.` secondary, plus **HA WebSocket** for live widget entities) so the device is auto-discovered without custom HA forks. See [ECOSYSTEM_STANDARDS.md](ECOSYSTEM_STANDARDS.md).
3. **Appliance-grade 24/7 reliability:** Full device takeover via runtime-toggleable Home Launcher (`KioskHomeLauncherAlias`), optional ADB Device Owner LockTask (`KioskDeviceAdminReceiver`), `FLAG_KEEP_SCREEN_ON`, crash/boot recovery, and Android 14/15-compliant microphone foreground-service startup (`VoiceSatelliteService`).
4. **OLED-first visual craft with strict idle discipline:** True black (`#000000`), **0 Hz event-driven idle redraws** across all tiers, bounded pixel/quadrant burn-in shifts, modular idle widget slots, LCD backlight floor fallback, and active-only Canvas animations governed by `VisualTuningConfig`.
5. **Strict privacy & zero public exposure:** No audio streams before wake word; Tailscale-only remote gateway links; secrets exclusively in Android Keystore; explicit confirmation gates for high-impact OpenBot actions.

---

## 2. System Topology

```mermaid
flowchart LR
    subgraph Phone["Dedicated Android Phone — ai.openbot.satellite (minSdk 26)"]
        UI[":feature:ambient-ui\n0 Hz Idle Widgets + Burn-In Guard\nReactive Canvas Animations"]
        Kiosk[":feature:kiosk + :app\nLauncher Alias / Device Owner\nBoot Recovery + FGS Lifecycle"]
        Voice[":feature:voice-local\nAudioRecord + AEC + Wake Word\n(microWakeWord / sherpa-onnx)\nSilero VAD + Local STT/TTS"]
        Contracts[":core:contracts\nSPI Interfaces, Routing Profile\nPerformanceTier & Widget Contracts"]
        HAProto[":feature:protocol-ha\nESPHome Native API (TCP 6053)\nWyoming TCP + HA WebSocket"]
        OBProto[":feature:protocol-openbot\nOpenBot Gateway WSS (Tailscale)\nOpenAI-Compatible HTTP/SSE"]
    end

    subgraph Tailnet["LAN / Tailscale Tailnet (Zero Public Internet Exposure)"]
        GW["OpenBot Phone Gateway\n(WSL Docker, WSS + TLS)"]
        HA["Home Assistant\n(Optional: ESPHome + Assist + Entities)"]
        WY["Local Speech / LLM Services\n(Optional: Wyoming Whisper/Piper, Ollama)"]
        OB["OpenBot Host\n(Agents, Routines, Approvals, Audit Log)"]
    end

    Voice --> Contracts
    Contracts <--> UI
    Contracts <--> HAProto
    Contracts <--> OBProto
    Kiosk --- UI
    Kiosk --- Voice
    OBProto <-->|"WSS (JSON + Binary PCM)"| GW
    OBProto <-->|"HTTPS / SSE"| WY
    HAProto <-->|"TCP 6053 (Protobuf + Noise PSK)"| HA
    HAProto <-->|"WS /api/websocket"| HA
    HAProto <-->|"TCP JSONL + PCM"| WY
    GW <-->|"Signed Webhook / Local MCP-HTTP"| OB
    GW <-->|"HA WS / REST (Server-held token)"| HA
```

### Local vs. Remote Boundaries
| Stage / Responsibility | Default Placement | Optional Delegation & Fallback |
|---|---|---|
| Wake word (`WakeWordEngine`) | **On-device (always)** (`microWakeWord` LiteRT INT8 or `sherpa-onnx` Zipformer KWS) | Never streamed pre-wake |
| Voice Activity Detection (`VadEngine`) | **On-device** (Silero VAD via `sherpa-onnx`) | Optional server end-of-speech assist |
| Tier-0 commands (`stop`, `cancel`, `mute`, volume, timers, time) | **On-device (works offline)** | — |
| Speech-to-Text (`SttProvider`) | **On-device** (`sherpa-onnx`, default in `PipelineRoutingProfile`) or **Remote** on low-RAM phones | Wyoming Whisper, OpenAI-compatible `/v1/audio/transcriptions`, or HA Assist; `offlineFallbackToLocal` supported |
| Intent routing & agent (`ConversationAgent`) | **Hybrid:** Tier-0 local → Tier-1 HA Assist fast path → Tier-2 `OPENBOT_GATEWAY` | User-selectable (`HA_ASSIST`, `OPENBOT_GATEWAY`, `OPENAI_COMPATIBLE`); degrades to `OFFLINE_DEGRADED` + Tier-0 offline |
| Text-to-Speech (`TtsProvider`) | **On-device** (`sherpa-onnx` Piper/Kokoro or Android `TextToSpeech` fallback) | Wyoming Piper, OpenAI-compatible `/v1/audio/speech`, or HA Assist TTS |
| Home Assistant long-lived tokens & OpenBot agent execution | **Server only** (OpenBot Gateway / HA host) | — |
| Ambient display, widgets, burn-in guard | **On-device** (cached widget payloads pushed/pulled from HA & Gateway) | Stale indicator shown in `OFFLINE_DEGRADED` |

---

## 3. Gradle Module Structure

Matches the committed 7-module scaffold (see [README.md](../README.md) and [ROADMAP.md](ROADMAP.md)):

| Module | Owner / Milestone | Responsibility | Planned Dependencies (Apache-2.0 / MIT / BSD-3) |
|---|---|---|---|
| `:app` | Mobile Engineer (`M0+`) | Application shell (`MainActivity`, `KioskHomeLauncherAlias`, `VoiceSatelliteService`, `BootRecoveryReceiver`, `KioskDeviceAdminReceiver`), dependency wiring, pipeline state-machine orchestration, settings/pairing UI | `:core:contracts`, all `:feature:*`, AndroidX DataStore & Lifecycle, Kotlinx Coroutines |
| `:core:contracts` | Mobile Engineer + Solution Architect (`M0`) | Pure Kotlin (JVM-testable) SPI contracts, routing models, session states, widget slot contracts, and `PerformanceTier` / `VisualTuningConfig` invariants | Pure Kotlin stdlib (+ JUnit tests) |
| `:feature:kiosk` | Mobile Engineer (`M1`) | Runtime-toggleable Default Home Launcher, optional ADB Device Owner LockTask enrollment, Android 14/15-safe `onResume()` FGS startup, `BatteryManager` telemetry, crash/boot recovery, OEM battery checklist | `:core:contracts`, Android `DevicePolicyManager` |
| `:feature:ambient-ui` | Mobile Engineer (`M2`) | Event-driven (0 Hz idle) classic Views / hardware `Canvas` widget grid (`CLOCK`, `WEATHER`, `CALENDAR`, `HA_ENTITY_TILES`, `LAST_ANSWER`, `DEVICE_HEALTH`), OLED Lissajous pixel shift + quadrant shift, LCD dim floor + scheduled blanking, reactive active animations | `:core:contracts`, Android Canvas / Views |
| `:feature:voice-local` | Mobile Engineer (`M3`) | `AudioRecord` capture + pre-roll ring buffer, `AcousticEchoCanceler` + barge-in, `microWakeWord` (LiteRT INT8), `sherpa-onnx` streaming KWS / Silero VAD / optional local STT & TTS, Android `TextToSpeech` fallback; split ABIs (`arm64-v8a`, `armeabi-v7a`) | `:core:contracts`, LiteRT (Apache-2.0), `sherpa-onnx` (Apache-2.0), `microWakeWord` models (Apache-2.0) |
| `:feature:protocol-ha` | Mobile Engineer (`M4`) | ESPHome Native API server (`_esphomelib._tcp.local.`, TCP `6053`, MIT `api.proto` + Noise `NNpsk0`), Wyoming TCP JSONL+PCM adapter (`_wyoming._tcp.local.`), HA WebSocket (`/api/websocket`) for idle widget entities & Assist pipeline | `:core:contracts`, `protobuf-kotlin-lite` (BSD-3-Clause), OkHttp (Apache-2.0), `kotlinx-serialization-json` (Apache-2.0), permissive Noise impl (Apache-2.0/MIT) |
| `:feature:protocol-openbot` | Mobile Engineer (`M5`) | OpenBot Gateway WebSocket client over Tailscale (25 s ping, exponential backoff, sequence resume, Android Keystore auth), OpenAI-compatible HTTP/SSE adapters, hybrid per-stage locality/fallback router, push announcements & remote control | `:core:contracts`, OkHttp (Apache-2.0), `kotlinx-serialization-json` (Apache-2.0), Android Keystore |

**Dependency rule:** Feature modules depend **only** on `:core:contracts` (never on each other). `:app` is the sole composition root that wires feature implementations together.  
**Future split seam (M3+):** Keep these 7 modules canonical through M0–M5; if native binary isolation or orchestration grows at M3, `:core:runtime` (pipeline orchestrator / DataStore / event bus) and ABI-split `:feature:voice-sherpa` vs `:feature:voice-microwakeword` can split cleanly under `:core:*` / `:feature:*` without changing `:core:contracts`.

---

## 4. Core Contracts (`:core:contracts`) & Hybrid Pipeline

### 4.1 Committed SPI Contracts (`ai.openbot.satellite.core.contracts`)

All pipeline stages, UI widgets, and visual profiles are defined in `:core:contracts` and verified by JVM unit tests:

```kotlin
enum class ExecutionLocality { ON_DEVICE, REMOTE_BACKEND }

enum class BackendProtocol {
    ON_DEVICE, WYOMING, OPENAI_COMPATIBLE, HA_ASSIST, ESPHOME_NATIVE, OPENBOT_GATEWAY
}

enum class AssistantSessionState {
    IDLE, WAKE_DETECTED, LISTENING, THINKING, SPEAKING, ANNOUNCING, OFFLINE_DEGRADED
}

data class StageBackendConfig(
    val locality: ExecutionLocality,
    val protocol: BackendProtocol,
    val endpointUri: String? = null,
    val modelOrVoiceId: String? = null,
    val offlineFallbackToLocal: Boolean = true
)

data class PipelineRoutingProfile(
    val wakeWord: StageBackendConfig = StageBackendConfig(ExecutionLocality.ON_DEVICE, BackendProtocol.ON_DEVICE),
    val vad: StageBackendConfig = StageBackendConfig(ExecutionLocality.ON_DEVICE, BackendProtocol.ON_DEVICE),
    val stt: StageBackendConfig = StageBackendConfig(ExecutionLocality.ON_DEVICE, BackendProtocol.ON_DEVICE),
    val agent: StageBackendConfig = StageBackendConfig(
        locality = ExecutionLocality.REMOTE_BACKEND,
        protocol = BackendProtocol.OPENBOT_GATEWAY,
        endpointUri = "wss://openbot.tailnet.internal/ws/satellite",
        offlineFallbackToLocal = true
    ),
    val tts: StageBackendConfig = StageBackendConfig(ExecutionLocality.ON_DEVICE, BackendProtocol.ON_DEVICE)
)

interface WakeWordEngine {
    val engineId: String
    suspend fun initialize()
    fun feedPcm16k(samples: ShortArray, count: Int): String?
    suspend fun release()
}

interface VadEngine {
    val engineId: String
    fun isSpeechActive(samples: ShortArray, count: Int): Boolean
    fun reset()
}

interface SttProvider {
    val providerId: String
    val protocol: BackendProtocol
    suspend fun transcribe(pcm16kMono: ByteArray, languageTag: String? = null): String
}

interface ConversationAgent {
    val agentId: String
    val protocol: BackendProtocol
    suspend fun handleUtterance(utterance: String, sessionId: String): String
}

interface TtsProvider {
    val providerId: String
    val protocol: BackendProtocol
    suspend fun synthesizePcm(text: String, voiceId: String? = null): ByteArray
}
```

Widget and visual-tuning contracts (`AmbientWidgetContracts.kt`, `PerformanceTier.kt`):
- `AmbientWidgetKind`: `CLOCK`, `WEATHER`, `CALENDAR`, `HA_ENTITY_TILES`, `LAST_ANSWER`, `DEVICE_HEALTH`.
- `WidgetSlotConfig(slotId, kind, columnSpan, rowSpan, refreshIntervalSec, configJson)` with span `1..4` and non-negative refresh bounds.
- `AmbientWidgetController`: `renderLayout(slots)`, `updateSessionState(state, displayText)`, `applyVisualTuning(config)`.
- `DisplayPanelType` (`OLED`, `LCD`), `PerformanceTier` (`TIER_0_ULTRA_LIGHT`, `TIER_1_BALANCED`, `TIER_2_HIGH_CRAFT`), and `VisualTuningConfig`.

**Planned non-breaking SPI extensions (M3–M5):**
- Streaming audio/token extensions (`StreamingSttProvider`, `StreamingTtsProvider`, `AgentEvent` stream with `Ack` / `TextDelta` / `RequiresConfirmation`) and `ControlChannel` (inbound `Announce`, `AskQuestion`, `Cancel`, `UpdateWidgets`, `SetConfig`, `Mute` + telemetry reporting) will be added to `:core:contracts` alongside M3–M5 without breaking M0 interfaces.

### 4.2 Session State Machine & Hybrid Intent Routing

```
IDLE ──(wake word)──► WAKE_DETECTED ──(open mic + pre-roll)──► LISTENING
  ▲                                                                │
  │                                                      (VAD end-of-speech)
  │                                                                ▼
  ├──(done / cancel / barge-in)── SPEAKING ◄──(TTS ready)──── THINKING
  │                                                                │
  ├──(push announce complete)──── ANNOUNCING ◄──(OpenBot/HA push)──┘
  │
  └──(network lost / restored)──► OFFLINE_DEGRADED (Tier-0 + cached widgets remain live)
```

Three-tier deterministic-first routing inside the pipeline coordinator:
1. **Tier 0 — On-Device Local Rules (0 ms network, works in `OFFLINE_DEGRADED`):**  
   Grammar/regex intents for `stop`, `cancel`, `mute`, `volume up/down`, `what time is it`, `set timer`, `dim screen`.
2. **Tier 1 — Fast Smart-Home Path (< ~300 ms target, `:feature:protocol-ha`):**  
   When Home Assistant is configured, routes through HA Assist (`prefer_local_intents` / `hassil`) or direct HA entity intent check so deterministic commands (lights, switches, scenes) execute without invoking an LLM.
3. **Tier 2 — OpenBot Agent Escalation (Async, `:feature:protocol-openbot`):**  
   Unmatched or multi-step requests (email, web lookup, calendar planning, routines, server tasks) escalate to `OPENBOT_GATEWAY` (or an `OPENAI_COMPATIBLE` endpoint).
   - If latency exceeds a configurable threshold (e.g., `1.5 s`), the phone gives an immediate non-blocking acknowledgement (`"Working on it"`) and returns to a subtle active indicator; the final answer is pushed asynchronously tagged with `corr_id`.
4. **Full Visibility & Control from OpenBot:**  
   Every utterance across all tiers emits a lightweight audit/status event (`corr_id`, `device_id`, `tier`, `transcript`, `outcome`, `latency_ms`) to OpenBot Gateway so **all** requests are inspectable and cancellable from OpenBot.

### 4.3 Single-Owner Audio Capture & Ava Decoupling (`:feature:voice-local`)
- **Single-owner `AudioRecord` + zero-GC ring buffer:** Older Android audio HALs (API 26–29) reject concurrent `AudioRecord` readers. `VoiceSatelliteService` owns **one** `16 kHz / 16-bit / mono` PCM capture loop writing into a pre-allocated zero-GC ring buffer (~500 ms pre-roll to preserve wake-word boundary audio), fanning frames out sequentially to `WakeWordEngine` → `VadEngine` → `SttProvider`.
- **AEC & barge-in:** Attach hardware `AcousticEchoCanceler` when reported available, paired with TTS playback ducking, an elevated wake-word threshold during `SPEAKING`/`ANNOUNCING`, and an immediate screen tap-to-barge-in fallback.
- **Decoupled from HA/Ava internals:** Unlike original `brownard/Ava` (which binds `microWakeWord` tightly to ESPHome satellite state + Jetpack Compose and does not publish standalone Maven artifacts), small attributed Kotlin audio/framing packages are adapted cleanly with `NOTICE` attribution while `VoiceSatelliteService` stays driven strictly by `:core:contracts` (`PipelineRoutingProfile`), treating ESPHome Native API as just one pluggable adapter.

---

## 5. Transport & Wire Protocols

### 5.1 OpenBot Gateway WebSocket (`:feature:protocol-openbot`, Primary Control Bus)
- **Transport:** Persistent OkHttp WebSocket over Tailscale (`wss://<host>.<tailnet>.ts.net:<port>/ws/satellite`), TLS (`tailscale cert`) layered over Tailscale WireGuard, 25 s keepalive ping, exponential backoff reconnect. No Tailscale Funnel; zero public internet exposure.
- **Envelope (Text JSON frame):**
  ```json
  {
    "v": 1,
    "id": "uuid-v7",
    "seq": 42,
    "corr_id": "uuid-v7",
    "ts": "2026-12-30T19:30:00Z",
    "device_id": "kitchen-pixel3",
    "type": "transcript",
    "payload": {}
  }
  ```
- **Binary frames:** `16-byte corr_id` header + raw `16 kHz / 16-bit / mono` PCM chunks (for remote STT or streamed TTS).
- **Message types:**
  - Lifecycle: `hello`, `auth.ok`, `ping`/`pong`, `ack` (with `last_seq` for lossless reconnect).
  - Phone → OpenBot: `wake`, `audio.start`, `audio.end`, `transcript`, `intent.result`, `confirmation.reply`, `device.telemetry`, `error`.
  - OpenBot → Phone: `response.ack`, `response.text`, `response.audio.start|end`, `announce` (one-way TTS + banner), `ask` (TTS prompt + open mic for spoken reply), `cancel`, `widget.push`, `config.patch`, `display.mode`.
- **WSL Gateway ↔ OpenBot Host Integration Note:**  
  OpenBot supports signed-HTTP webhook routines (`openbot.create_webhook_routine`) for inbound triggers from the Gateway. For outbound push (OpenBot → phone `announce` / `ask` / `widget.push`) and request inspection, the WSL Gateway exposes a localhost-only REST/MCP endpoint (`127.0.0.1`) callable by OpenBot agents. *(Exact OpenBot-side outbound wiring will be verified against the host's live OpenBot runtime before M5 implementation.)*

### 5.2 Standards-Based Pluggable Protocols
| Protocol | Module | Transport & Wire Format | Security & Discovery Notes |
|---|---|---|---|
| **ESPHome Native API** | `:feature:protocol-ha` | Server on TCP `6053`, `protobuf-kotlin-lite` (BSD-3-Clause, avoiding `protobuf-java` reflection bloat) from MIT `api.proto`, mDNS `_esphomelib._tcp.local.` via `NsdManager` under `WifiManager.MulticastLock` | Interface seams for both plaintext (`0x00` varint framing) and mandatory **Noise `NNpsk0` PSK** (`0x01` encrypted framing, 32-byte base64 `noise_psk` in Android Keystore). Prefer **TCP `VoiceAssistantAudio` chunks over UDP audio first** so routing works across VLANs/Tailscale subnets; manual IP supported over Tailscale. |
| **Wyoming** | `:feature:protocol-ha` | TCP stream: UTF-8 JSON header line (`\n`) + optional JSON data + binary PCM payload; optional `_wyoming._tcp.local.` | **No built-in TLS or auth.** Restrict strictly to trusted LAN or Tailscale interface. Used for pluggable Whisper/Piper/intent services; note Python `wyoming-satellite` was archived in early 2026 in favor of ESPHome voice protocol. |
| **HA WebSocket & Assist** | `:feature:protocol-ha` | `ws(s)://<ha>:8123/api/websocket` | Used for live `HA_ENTITY_TILES` / weather / calendar subscriptions and fast Tier-1 Assist calls. Prefer proxying through Gateway so HA long-lived tokens stay server-side; if direct LAN pairing is enabled by user, store token in Android Keystore. |
| **OpenAI-Compatible HTTP/SSE** | `:feature:protocol-openbot` | HTTPS `/v1/audio/transcriptions`, `/v1/chat/completions` (SSE), `/v1/audio/speech` | Bearer API key in Android Keystore; enables Ollama, llama.cpp, vLLM, LocalAI, or cloud APIs per stage. |

---

## 6. Home Assistant & Ecosystem Discoverability (Honest Evaluation)

Detailed rationale lives in [ECOSYSTEM_STANDARDS.md](ECOSYSTEM_STANDARDS.md). Summary:

- **Home Assistant (First-Class):**
  1. **Primary (`M4`): ESPHome Native API (`_esphomelib._tcp.local.`, TCP `6053`)** — Zero custom HA integrations; exposes Assist Satellite (`VoiceAssistantRequest`/`Response`, `assist_satellite.announce`, `assist_satellite.ask_question` [HA Core 2025.7+]), media playback, and device entities (screen switch/brightness, mic mute, battery %, temperature, wake-word/tier controls).
  2. **Secondary (`M4`): Wyoming (`_wyoming._tcp.local.`)** — Modular STT/TTS backend delegation and optional pure-Wyoming satellite mode.
  3. **Companion (`M4`): HA WebSocket (`/api/websocket`)** — Real-time state feeds for `HA_ENTITY_TILES` and Assist fast path.
- **Samsung SmartThings & Google Home (Honest Limits):**
  - **Do NOT embed a Matter device stack inside the Android APK.** Matter has no generic "third-party voice satellite / custom AOD dashboard" device type, Android's official Matter SDK is a commissioning/controller SDK rather than a certified standalone Matter accessory stack, and certified Matter devices require CSA attestation (DAC/PAA).
  - **What CAN be exposed realistically:** Register `OpenBot Orbit` in Home Assistant via ESPHome Native API, then bridge selected entities (**screen on/off & brightness, mic mute / DND switch, announce trigger button, battery %, ambient sensors**) outward to Google Home and SmartThings over local Matter multi-admin using **`Luligu/matterbridge` (`matterbridge-hass`)** (or a maintained Home Assistant Matter Hub fork). Note that HA's native Matter integration is a controller (not an outbound bridge), and pairing a local software Matter bridge into Google Home or SmartThings requires a physical ecosystem hub/border router (e.g., Nest Hub / SmartThings Hub) on the same LAN segment.
  - Voice streaming, full OpenBot answers, and modular OLED widgets remain HA + OpenBot features.

---

## 7. Dedicated 24/7 Appliance Mode (`:feature:kiosk` + `:app`)

Manifest components already scaffolded in `app/src/main/AndroidManifest.xml`: `MainActivity` (`singleTask`, `showWhenLocked`, `turnScreenOn`), `KioskHomeLauncherAlias` (`CATEGORY_HOME`, disabled until runtime-enabled), `VoiceSatelliteService` (`foregroundServiceType="microphone"`), `BootRecoveryReceiver` (`BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`), and `KioskDeviceAdminReceiver`.

| Capability | Design | Honest Android / Hardware Caveats |
|---|---|---|
| **Default Home Launcher** | Runtime-toggleable `KioskHomeLauncherAlias` targeting `MainActivity`; persistent preferred activity when Device Owner is active. | Guarantees boot-to-app and ensures a visible `TOP` activity exists before starting `VoiceSatelliteService`—**mandatory on Android 14/15+ (API 34+)** where `FOREGROUND_SERVICE_TYPE_MICROPHONE` throws `ForegroundServiceStartNotAllowedException` if started directly from `BOOT_COMPLETED`. |
| **Device Owner & LockTask** | Optional ADB provisioning (`adb shell dpm set-device-owner ai.openbot.satellite/.KioskDeviceAdminReceiver`), `setLockTaskPackages()`, `startLockTask()`, `setKeyguardDisabled(true)` when no PIN is configured. | Requires a **factory-reset device with zero Google accounts** during initial provisioning. Non-Device-Owner mode remains fully supported (standard launcher alias + `FLAG_KEEP_SCREEN_ON`) with reduced lockdown. |
| **Keep-Awake & OEM Survival** | `FLAG_KEEP_SCREEN_ON`, `stay_on_while_plugged_in = 3` (via DPC/ADB), partial wake lock only during active pipeline, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, in-app OEM checklist (`dontkillmyapp`). | `VoiceSatelliteService` runs with a persistent low-priority notification and clean audio-focus/preemption handling (referencing `Nailik/rhasspy_mobile` MIT patterns). |
| **Crash & Hang Recovery** | Uncaught-exception handler + scheduled self-restart into `MainActivity`; WebSocket 25 s ping + exponential backoff reconnect. | Keeps unattended devices self-healing across weeks. |
| **Power-Loss Recovery** | **Soft reboot / brownout with battery left:** boots directly to `KioskHomeLauncherAlias` → `MainActivity.onResume()` → starts `VoiceSatelliteService`. **Full 0% drain → AC restored:** hardware/bootloader-dependent. | Standard unrooted Android enters offline charging mode on AC return. Select unlocked devices (Pixel/Nexus/Motorola) support `fastboot oem off-mode-charge 0`, whereas **Samsung and locked-bootloader phones generally do not**. Mitigation: keep plugged into a small battery-backed USB supply or emit a low-battery HA/OpenBot alert before 0%. |

---

## 8. OLED Visual Design, Modular Widgets & Performance Tiers (`:feature:ambient-ui`)

### 8.1 OLED Burn-In Protection & LCD Fallback
Android system AOD cannot be replaced without root; `MainActivity` renders a full-screen surface over classic Android Views / hardware `Canvas`:
- **0 Hz Idle Invariant:** Enforced in `VisualTuningConfig` (`require(idleFrameRateHz == 0)`). Idle screens draw strictly on discrete clock-minute ticks, widget updates, or burn-in shifts—zero continuous render loops when idle.
- **OLED Mode (`DisplayPanelType.OLED`):** True `#000000` background, thin desaturated typography, bounded Lissajous pixel drift (`pixelShiftAmplitudePx` every `pixelShiftIntervalSec`), and periodic quadrant swaps (`quadrantShiftIntervalMin`).
- **LCD Mode (`DisplayPanelType.LCD`):** Disables pixel-shift jitter (`0 px`), enforces low `lcdIdleBacklightFloor` (`0.015`–`0.025`), and supports scheduled or occupancy/proximity-triggered blanking.
- **Adaptive Dimming:** Ambient light sensor (`TYPE_LIGHT`) + night schedule + optional HA room-occupancy blanking; instant wake on wake word, tap, or proximity.

### 8.2 Modular Idle Widget Grid
Backed by `WidgetSlotConfig` persisted in AndroidX DataStore and editable via protected on-device settings or remote `widget.push` from OpenBot:
1. `CLOCK` — Minimal / typographic / analog clock (offline).
2. `WEATHER` — Cached conditions/forecast from HA or OpenBot (stale indicator in `OFFLINE_DEGRADED`).
3. `CALENDAR` — Upcoming events from OpenBot or HA calendar entity.
4. `HA_ENTITY_TILES` — Pinned room sensors, lights, switches, quick-tap toggles via HA WebSocket.
5. `LAST_ANSWER` — Last transcript + concise answer card (auto-fades back to idle after TTL).
6. `DEVICE_HEALTH` — Battery %, charger state, temperature, Wi-Fi/Tailscale/HA status, mic-mute badge.

### 8.3 Performance Tiers & Per-Device Tuning
Matches `VisualTuningConfig.forTier()` in `:core:contracts` (unit-tested in `PerformanceTierTest.kt`), auto-selected at first launch from RAM/CPU/API level, overridable per device in Settings or from OpenBot, with **automatic thermal step-down** (`PowerManager.ThermalStatus` on API 29+ / `BatteryManager.EXTRA_TEMPERATURE` on API 26–28):

| Tier (`PerformanceTier`) | Target Hardware | Idle FPS | Active Animation FPS | OLED Shift (`amp` / `interval` / `quadrant`) | Glow & Particles | LCD Idle Floor | Local ML Default |
|---|---|---:|---:|---|---|---:|---|
| `TIER_0_ULTRA_LIGHT` | 1–2 GB RAM / old SoC (API 26–28) | **0 Hz** | 15 fps | 4 px / 60 s / 15 min | `false` | `0.015` | Wake word (`microWakeWord`) + VAD only; remote STT, Android TTS |
| `TIER_1_BALANCED` *(default for old phones)* | 3–4 GB RAM (2018–2020 mid-range) | **0 Hz** | 30 fps | 6 px / 60 s / 15 min | `false` | `0.020` | Wake word + Silero VAD + local Piper/Android TTS; remote or small local STT |
| `TIER_2_HIGH_CRAFT` | 4–6+ GB RAM (flagship old / modern OLED) | **0 Hz** | 60 fps | 8 px / 45 s / 12 min | `true` | `0.025` | Full optional on-device `sherpa-onnx` pipeline + rich Canvas orb/glow/particles |

Independent user overrides: `panelType` (`OLED`/`LCD`), `activeAnimationFps`, `pixelShiftAmplitudePx`, `pixelShiftIntervalSec`, `quadrantShiftIntervalMin`, `enableGlowAndParticles`, `lcdIdleBacklightFloor`, night-dim schedule.

---

## 9. Security, Privacy & License Hygiene

### 9.1 Security & Privacy Controls
- **Network isolation:** Tailscale ACLs restrict `tag:voice-node` phones to reach only the WSL Phone Gateway port (and HA if directly paired). Zero public internet endpoints; `android:allowBackup="false"` prevents adb/cloud backup leakage.
- **Keystore-only secrets:** Gateway device bearer token (provisioned via one-time QR code), ESPHome `noise_psk`, OpenAI API keys, and any optional direct HA token live solely in **Android Keystore**-backed encrypted storage. Per-device tokens are individually revocable from OpenBot/Gateway.
- **Action safety & spoken redaction:** High-impact OpenBot actions (sending emails/messages, payments, destructive host commands) require explicit spoken confirmation bound to `corr_id` and still obey OpenBot's approval rules. Spoken replies redact secrets/tokens and summarize sensitive content unless explicitly opened on screen.
- **Microphone & audio discipline:** Hardware/software mute halts `AudioRecord` at the OS level and displays a persistent visual mute indicator. Audio buffers exist only in RAM and are discarded immediately after wake/STT; debug capture is disabled by default.

### 9.2 License Hygiene (Apache-2.0 Repository)
All dependencies, schemas, and bundled weights must be **Apache-2.0, MIT, BSD-2/3-Clause, or public domain** (full audit in [REUSE_INVENTORY.md](REUSE_INVENTORY.md) and [NOTICE](../NOTICE)):
- **Approved / Planned:** `k2-fsa/sherpa-onnx` (Apache-2.0; verify individual checkpoint cards before bundling), LiteRT + `microWakeWord` + `esphome/micro-wake-word-models` (Apache-2.0), `brownard/Ava` upstream ONLY (Apache-2.0), `home-assistant/android` `:microwakeword` reference (Apache-2.0), `esphome/esphome` `api.proto` schema ONLY (MIT), `OHF-Voice/wyoming` (MIT), `Nailik/rhasspy_mobile` FGS reference (MIT), OkHttp / Coroutines / Serialization / AndroidX (Apache-2.0), `protobuf-kotlin-lite` (BSD-3-Clause).
- **Strictly Excluded:** `knoop7/Ava-Pro` (CC BY-NC-ND 4.0), `Domi04151309/AlwaysOn` (GPL-3.0), ESPHome C++ runtime (GPL-3.0), bundled `openWakeWord` `alexa_v0.1.onnx` weights (CC BY-NC-SA 4.0 — runtime user import only, never bundled), Picovoice Porcupine (proprietary), `wallpanel-android` (archived / WebView-heavy), Vosk (excessive RAM for 24/7 KWS).

---

## 10. Verification Strategy, Gaps & Open User Questions

### 10.1 Milestone Verification & Build Workflow
- **WSL-first builds:** `bash scripts/build-wsl.sh` inside Ubuntu WSL (`./gradlew test assembleDebug`); `aapt2` checks confirm `minSdkVersion:'26'`.
- **On-device verification:** Remote ADB tunnel (`ADB_SERVER_SOCKET=tcp:127.0.0.1:15037`) is verified against a **Xiaomi Redmi Note 13 4G** (MIUI/HyperOS, AMOLED, aggressive OEM background management), supplemented by a WSL Android emulator throttled to **1.5–2 GB RAM / API 26** as the low-RAM floor until the user confirms their oldest target phone model. Validates reboot/kiosk recovery (`M1`), 0 Hz idle redraws & active frame budgets (`M2`), `microWakeWord` vs `sherpa-onnx` CPU/RAM/false-wake benchmarks (`M3`), HA ESPHome auto-discovery (`M4`), and hybrid HA + OpenBot end-to-end latency & offline degradation (`M5`). Full criteria in [ROADMAP.md](ROADMAP.md).
- **Review gates:** QA Engineer and Security Reviewer review before merging protocol/auth/kiosk code (`M1`, `M4`, `M5`); Independent Reviewer assesses release readiness.

### 10.2 Verified Facts vs. Open Gaps (Checked 2026-12-30)
- **Verified:** Tailscale Android requires `minSdk 26`; `sherpa-onnx` supports CPU KWS/STT/TTS on `arm64-v8a` & `armeabi-v7a` down to API 24–26; Android 14+ requires a visible `TOP` Activity to start `FOREGROUND_SERVICE_TYPE_MICROPHONE`; ESPHome Native API uses TCP `6053` + `_esphomelib._tcp.local.` + MIT `api.proto` + Noise `NNpsk0`; Wyoming is unencrypted TCP JSONL+PCM; Device Owner requires a factory-reset phone with no accounts; `off-mode-charge` auto-boot is bootloader/OEM-dependent; HA native Matter is controller-only while `matterbridge-hass` needs a local Matter hub/border router.
- **Unverified / Pending Hardware & Host Checks:**
  - Real-device CPU, RAM, thermal drift, and false-wake rate of `microWakeWord` vs `sherpa-onnx` KWS on the user's actual old phones (`M3` benchmark via remote ADB).
  - Exact outbound push interface from OpenBot host to the WSL Phone Gateway (`M5` design check).
  - Selection of the specific Apache-2.0/MIT Kotlin/JVM Noise `NNpsk0` library before `M4` implementation.

### 10.3 Remaining Clarifying Questions for User (`caves`)
1. **Target phones & Device Owner:** Which exact old phone model(s), Android version(s), and panel types (OLED vs LCD) will be tested first, and are they available to factory-reset for full Device Owner LockTask mode (or start with standard launcher alias mode)?
2. **Home Assistant presence:** Is Home Assistant already running on your LAN/WSL host (and which version), or should we prioritize standalone OpenBot Gateway first and wire ESPHome/HA right after?
3. **Day-one wake word & languages:** Which wake word(s) and spoken language(s) (English, Spanish, bilingual) do you want first? *(Note: `"alexa"` via `openWakeWord` requires user-side weight import due to CC BY-NC-SA 4.0; `microWakeWord` / `sherpa-onnx` open-vocab phrases can ship Apache-2.0.)*
4. **Spoken safety policy:** Should irreversible/external OpenBot actions (sending emails/messages, payments, host commands) be blocked from voice entirely, or allowed with spoken confirmation + OpenBot approval?
5. **GitHub remote confirmation:** Confirm creating the private repository `https://github.com/dcuevasa/openbot-satellite-android` (Apache-2.0, codename `OpenBot Orbit`) once GitHub is connected.
