# Architecture — `openbot-satellite-android` (`Reboot Assistant`)

> **Status:** Architecture v1.0 (Finalized product decisions — ready for Milestone 1)  
> **Package / App ID:** `ai.openbot.satellite`  
> **License:** Apache-2.0 ([LICENSE](../LICENSE), [NOTICE](../NOTICE), [REUSE_INVENTORY.md](REUSE_INVENTORY.md))  
> **Platform Target:** Lean native Android (Kotlin `2.2.10` + AGP `9.2.1`, classic Views / hardware `Canvas` on platform `Activity` — zero Compose/WebView/Flutter runtime), **`minSdk 29`** (Android 10, `arm64-v8a` + `armeabi-v7a`), `compileSdk 37` / `targetSdk 37`, JVM toolchain 17

---

## 1. Goals & Architectural Principles

Repurpose older OLED Android phones into dedicated, **always-plugged-in 24/7**, visually sharp home-assistant appliances backed primarily by an **OpenBot** host over a private LAN or Tailscale tailnet, with modular **Home Assistant (HA)** discovery ready whenever HA is deployed—without WebView, Flutter, or React Native runtime overhead.

Core principles:
1. **Standalone OpenBot-first, modular HA later:** Out of the box, the phone works as a standalone appliance paired directly to **OpenBot Gateway** over Tailscale (zero Home Assistant prerequisite). Every pipeline stage remains pluggable (`ExecutionLocality.ON_DEVICE` vs `REMOTE_BACKEND`: OpenBot Gateway, OpenAI-compatible HTTP/SSE, Wyoming, ESPHome Native API, HA Assist) with automatic `offlineFallbackToLocal`.
2. **Accurate, clash-free on-device wake word:** Default to high-accuracy, Apache-2.0 **`microWakeWord` v2** paired with its v2 `vad` speech gate—excluding mainstream smart-speaker triggers (`Alexa`, `Echo`, `Hey Google`, `Hey Siri`) while preserving the modular `WakeWordEngine` SPI.
3. **OLED-first visual craft with 0 Hz idle discipline:** True black (`#000000`), **0 Hz event-driven idle redraws** across all tiers, `DisplayCutout` edge-to-edge layout, bounded Lissajous pixel drift + quadrant swaps, modular idle widgets, optional LCD fallback, and active-only Canvas animations governed by `VisualTuningConfig`.
4. **24/7 plugged-in appliance reliability & thermal safety:** Full device takeover via `RoleManager` (`ROLE_HOME`) / `KioskHomeLauncherAlias`, optional ADB Device Owner LockTask (`setLockTaskFeatures`), `FLAG_KEEP_SCREEN_ON`, crash/boot recovery, Android 14/15-compliant microphone FGS startup, and native `PowerManager` thermal throttling + AC-loss alerting for continuous-charge mounts.
5. **No legacy compromises (`minSdk 29`):** Versatility across older hardware without blocking modern kiosk, cutout, TLS, or thermal APIs; newer Android APIs (30–35+) layer cleanly via `Build.VERSION.SDK_INT` progressive enhancement.
6. **Strict privacy & zero public exposure:** No audio streams before wake word; Tailscale-only remote gateway links; secrets exclusively in Android Keystore; explicit confirmation gates for high-impact OpenBot actions.

---

## 2. `minSdk` Policy Evaluation (`26` → `29` Finalized)

Target-device policy: stay versatile for older phones, but cut any Android version that blocks core appliance features or forces degraded fallbacks.

| Candidate `minSdk` | What It Guarantees Natively | What It Cuts / Trade-Off | Verdict |
|---|---|---|---|
| `26` (Android 8.0, 2017) | Basic LockTask, `NotificationChannel`, Tailscale floor | **Blocks/degrades core appliance features:** no `setLockTaskFeatures()` (rigid kiosk UI), no `DisplayCutout` (OLED notch letterboxing), no `RoleManager` (`ROLE_HOME` onboarding), no `PowerManager` Thermal HAL 2.0 (crude battery-temp polling only), no platform default TLS 1.3. | **Cut** |
| `28` (Android 9.0, 2018) | `setLockTaskFeatures()`, `DisplayCutout`, modern HW Canvas | Still lacks `PowerManager.OnThermalStatusChangedListener` (critical for 24/7 plugged-in mounts), `RoleManager` (`ROLE_HOME`), and platform default TLS 1.3. Only adds ~2017–2018 devices stuck on Android 9 (8–9 years old, heavily aged OLEDs/batteries). | **Skip** |
| **`29` (Android 10, 2019)** | **`setLockTaskFeatures()`, `DisplayCutout`, `RoleManager` (`ROLE_HOME`), `PowerManager.OnThermalStatusChangedListener` (Thermal HAL 2.0), native platform TLS 1.3, `AudioAttributes.ALLOW_CAPTURE_BY_NONE`** | Covers virtually all 2018–2026 OLED phones (Galaxy S9/Note 9+, Pixel 2/3+, OnePlus 5+, Mi 8/9+, Redmi Note 8–13 AMOLED+). Zero compromises on newer Android. | **Selected (`minSdk 29`)** |
| `30+` (Android 11+, 2020) | `WindowInsetsController`, `Surface.setFrameRate` (API 30), `RenderEffect` (API 31) | Unnecessarily drops strong Android 10 OLED drawer phones (e.g., Galaxy S9/Note 9, OnePlus 5T) even though API 30/31+ features work cleanly as zero-degradation progressive enhancements. | **Progressive enhancement only** |

**Progressive enhancement on API 30+ (zero degradation on newer devices):**
- **API 30+:** `WindowInsetsController` for flicker-free immersive mode; `Surface.setFrameRate()` to lower idle refresh rate on high-Hz / LTPO OLED panels.
- **API 31+:** Hardware `RenderEffect` blur/glow on `TIER_2_HIGH_CRAFT` (Canvas shader fallback on API 29–30).
- **API 34+:** Visible `TOP` Activity startup sequence before `FOREGROUND_SERVICE_TYPE_MICROPHONE`.

All Android modules enforce `minSdk 29`, preserving `armeabi-v7a` and `arm64-v8a` ABI support for both 32-bit and 64-bit Android 10+ devices.

---

## 3. System Topology

```mermaid
flowchart LR
    subgraph Phone["Dedicated Android Phone — ai.openbot.satellite (minSdk 29, Always Plugged In)"]
        UI[":feature:ambient-ui\nOLED-First 0 Hz Idle Widgets\nBurn-In Guard + Reactive Canvas"]
        Kiosk[":feature:kiosk + :app\nROLE_HOME / Device Owner LockTask\nThermal Guard + Boot/FGS Recovery"]
        Voice[":feature:voice-local\nSingle-Owner AudioRecord + AEC\nmicroWakeWord v2 + VAD\nOptional Local STT/TTS"]
        Contracts[":core:contracts\nSPI Interfaces, Routing Profile\nPerformanceTier & Widget Contracts"]
        OBProto[":feature:protocol-openbot (Primary)\nOpenBot Gateway WSS (Tailscale)\nOpenAI-Compatible HTTP/SSE"]
        HAProto[":feature:protocol-ha (Optional / Later)\nESPHome Native API (TCP 6053)\nWyoming TCP + HA WebSocket"]
    end

    subgraph Tailnet["LAN / Tailscale Tailnet (Zero Public Internet Exposure)"]
        GW["OpenBot Phone Gateway\n(Containerized Service, WSS + TLS 1.3)"]
        OB["OpenBot Host\n(Agents, Routines, Approvals, Audit Log)"]
        LLM["Optional Self-Hosted Speech / LLM\n(Wyoming Whisper/Piper, Ollama)"]
        HA["Home Assistant (Future / Optional)\n(ESPHome Satellite + Assist + Entities)"]
    end

    Voice --> Contracts
    Contracts <--> UI
    Contracts <--> OBProto
    Contracts <-.->|"Enabled when HA paired"| HAProto
    Kiosk --- UI
    Kiosk --- Voice
    OBProto <-->|"WSS (JSON + Binary PCM)"| GW
    OBProto <-->|"HTTPS / SSE"| LLM
    GW <-->|"Signed Webhook / Local HTTP"| OB
    HAProto <-.->|"TCP 6053 (Protobuf + Noise PSK)"| HA
    HAProto <-.->|"WS /api/websocket"| HA
    HAProto <-.->|"TCP JSONL + PCM"| LLM
```

### Local vs. Remote Boundaries (Standalone OpenBot-First Default)
| Stage / Responsibility | Default Out-of-the-Box Placement | Optional Delegation & Fallback |
|---|---|---|
| Wake word (`WakeWordEngine`) | **On-device (always):** `microWakeWord` v2 (`okay_nabu` default + `hey_jarvis` 1-tap toggle) + v2 `vad` gate | Never streamed pre-wake; modular SPI also supports `sherpa-onnx` open-vocab KWS or user-imported models |
| Voice Activity Detection (`VadEngine`) | **On-device:** `microWakeWord` v2 `vad` + Silero VAD (`sherpa-onnx`) for end-of-speech | Optional server end-of-speech assist |
| Tier-0 commands (`stop`, `cancel`, `mute`, volume, timers, time, dim) | **On-device (works offline)** | — |
| Speech-to-Text (`SttProvider`) | **On-device** (`sherpa-onnx` on Tier 1/2) or **Remote** on low-RAM Tier 0 phones | OpenBot Gateway, OpenAI-compatible `/v1/audio/transcriptions`, or Wyoming Whisper; `offlineFallbackToLocal` supported |
| Intent routing & agent (`ConversationAgent`) | **OpenBot-first:** Tier-0 local → `OPENBOT_GATEWAY` (WSS over Tailscale) | Optional `OPENAI_COMPATIBLE` direct mode; once HA is deployed, Tier-1 `HA_ASSIST` fast path slots in ahead of OpenBot; degrades to `OFFLINE_DEGRADED` + Tier-0 offline |
| Text-to-Speech (`TtsProvider`) | **On-device** (`sherpa-onnx` Piper/Kokoro or Android `TextToSpeech` fallback) | Gateway streamed audio, OpenAI-compatible `/v1/audio/speech`, or Wyoming Piper |
| OpenBot agent execution & future HA long-lived tokens | **Server only** (OpenBot Gateway / Host) | — |
| Ambient display, widgets, burn-in & thermal guard | **On-device** (standalone widgets pushed/pulled via OpenBot Gateway; HA tiles hidden until HA paired) | Stale indicator shown in `OFFLINE_DEGRADED` |

---

## 4. Gradle Module Structure & Milestone Sequencing

Matches the committed 7-module scaffold (see [README.md](../README.md) and [ROADMAP.md](ROADMAP.md)), with **M4/M5 execution priority updated for Standalone OpenBot-first** (build `:feature:protocol-openbot` before `:feature:protocol-ha` since HA is not deployed yet):

| Module | Milestone / Priority | Responsibility | Planned Dependencies (Apache-2.0 / MIT / BSD-3) |
|---|---|---|---|
| `:app` | `M0+` | App shell (`MainActivity`, `KioskHomeLauncherAlias`, `VoiceSatelliteService`, `BootRecoveryReceiver`, `KioskDeviceAdminReceiver`), DI wiring, pipeline coordinator, settings/QR pairing UI | `:core:contracts`, all `:feature:*`, AndroidX DataStore & Lifecycle, Kotlinx Coroutines |
| `:core:contracts` | `M0` | Pure Kotlin (JVM-testable) SPI contracts, routing models, session states, widget slot contracts, and `PerformanceTier` / `VisualTuningConfig` invariants | Pure Kotlin stdlib (+ JUnit tests) |
| `:feature:kiosk` | `M1` | `RoleManager` (`ROLE_HOME`) + runtime-toggleable `KioskHomeLauncherAlias`, optional ADB Device Owner LockTask (`setLockTaskFeatures`), Android 14/15-safe `onResume()` FGS startup, `PowerManager` thermal guard + `BatteryManager` AC-loss telemetry, crash/boot recovery, OEM battery checklist | `:core:contracts`, Android `DevicePolicyManager`, `RoleManager`, `PowerManager` |
| `:feature:ambient-ui` | `M2` | OLED-first event-driven (0 Hz idle) classic Views / hardware `Canvas` widget grid (`CLOCK`, `WEATHER`, `CALENDAR`, `LAST_ANSWER`, `DEVICE_HEALTH`, plus optional `HA_ENTITY_TILES`), `DisplayCutout` edge-to-edge layout, OLED Lissajous pixel drift + quadrant shift, optional LCD fallback, reactive active animations | `:core:contracts`, Android Canvas / Views |
| `:feature:voice-local` | `M3` | Single-owner `AudioRecord` + zero-GC ring buffer (~500 ms pre-roll), `AcousticEchoCanceler` + barge-in, `microWakeWord` v2 (`okay_nabu` + `hey_jarvis` + `vad` via LiteRT INT8), `sherpa-onnx` Silero VAD / optional local STT & TTS / optional open-vocab KWS, Android `TextToSpeech` fallback; split ABIs (`arm64-v8a`, `armeabi-v7a`) | `:core:contracts`, LiteRT (Apache-2.0), `sherpa-onnx` (Apache-2.0), `microWakeWord` v2 models (Apache-2.0) |
| `:feature:protocol-openbot` | `M4 (Primary)` | **Primary out-of-the-box backend:** OpenBot Gateway WebSocket client over Tailscale (TLS 1.3, 25 s ping, exponential backoff, sequence resume, Android Keystore auth), OpenAI-compatible HTTP/SSE adapters, per-stage locality/fallback router, push announcements, standalone widget feeds & remote control | `:core:contracts`, OkHttp (Apache-2.0), `kotlinx-serialization-json` (Apache-2.0), Android Keystore |
| `:feature:protocol-ha` | `M5 (Optional / Modular)` | **Optional/disabled by default until HA is deployed:** ESPHome Native API server (`_esphomelib._tcp.local.`, TCP `6053`, MIT `api.proto` + Noise `NNpsk0`), Wyoming TCP JSONL+PCM adapter (loopback or Tailscale only, not advertised), HA WebSocket (`/api/websocket`) for live widget entities & Tier-1 Assist fast path | `:core:contracts`, `protobuf-kotlin-lite` (BSD-3-Clause), OkHttp (Apache-2.0), `kotlinx-serialization-json` (Apache-2.0), permissive Noise impl (Apache-2.0/MIT) |

**Dependency rule:** Feature modules depend **only** on `:core:contracts` (never on each other). `:app` is the sole composition root.  
**Future split seam (M3+):** Keep these 7 modules canonical through M0–M5; if native binary isolation or orchestration grows at M3, `:core:runtime` and ABI-split `:feature:voice-sherpa` vs `:feature:voice-microwakeword` can split cleanly without changing `:core:contracts`.

---

## 5. Core Contracts (`:core:contracts`), Wake Word & Hybrid Pipeline

### 5.1 Committed SPI Contracts (`ai.openbot.satellite.core.contracts`)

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
- `DisplayPanelType` (`OLED` default, `LCD` optional), `PerformanceTier` (`TIER_0_ULTRA_LIGHT`, `TIER_1_BALANCED`, `TIER_2_HIGH_CRAFT`), and `VisualTuningConfig`.

**Planned non-breaking SPI extensions (M3–M5):**
- Streaming audio/token extensions (`StreamingSttProvider`, `StreamingTtsProvider`, `AgentEvent` stream with `Ack` / `TextDelta` / `RequiresConfirmation`) and `ControlChannel` (inbound `Announce`, `AskQuestion`, `Cancel`, `UpdateWidgets`, `SetConfig`, `Mute` + telemetry reporting).

### 5.2 Finalized Default Wake Word Strategy (`:feature:voice-local`)
Product requirement: maximize detection accuracy (even if fixed to a single phrase), avoid clashes with mainstream smart speakers (`Alexa`, `Echo`, `Hey Google`, `Hey Siri`), stay Apache-2.0, and keep the SPI modular.

- **Recommended Default Engine:** **`microWakeWord` v2** (via Google AI Edge LiteRT INT8, ~50–70 KB per model, Apache-2.0 from `esphome/micro-wake-word-models/models/v2/`), always paired with the bundled **v2 `vad.tflite` speech gate** (`vad.json`) to suppress non-speech ambient/TV false triggers before scoring.
- **Recommended Default Wake Phrase:** **`"Okay Nabu"` (`okay_nabu.json`)** for highest out-of-the-box recall and broadest multi-accent training, **bundled side-by-side with `"Hey Jarvis"` (`hey_jarvis.json`, ~60 KB) as a 1-tap Settings alternative** specifically for rooms with nearby Android/Google Home speakers (since `"Okay ..."` can occasionally cross-trigger `"Okay Google"`, whereas `"Hey Jarvis"` has zero mainstream smart-speaker clash).
  - *Note:* If the user already has Google Home/Android `"Hey Google"` always-listening devices in the same room, flip the single-word default in Settings to `"Hey Jarvis"`—no code or model download required.
- **Strictly Excluded from Bundling:** `"Alexa"`, `"Echo"`, `"Hey Google"`, `"Okay Google"`, `"Hey Siri"` (clash risk and/or non-commercial weight licenses such as `openWakeWord` `alexa_v0.1.onnx` CC BY-NC-SA 4.0).
- **Accuracy Enhancer (Optional Two-Stage Verification on Tier 1/2 & Gateway):** To keep recall high without raising `probability_cutoff` so far that casual speech is missed, support an optional second-pass check (local `sherpa-onnx` or Gateway micro-verification window on the ~500 ms pre-roll) inspired by HA's Next-Generation Voice pattern, plus user-configurable `probability_cutoff` and `sliding_window_size`.
- **Modular SPI Preserved:** `WakeWordEngine` continues to support swapping in `sherpa-onnx` open-vocabulary Zipformer KWS (custom phrases) or user-imported `.tflite`/`.onnx` models at runtime.

### 5.3 Session State Machine & Hybrid Intent Routing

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

Three-tier deterministic-first routing (standalone OpenBot-first out of the box):
1. **Tier 0 — On-Device Local Rules (0 ms network, works in `OFFLINE_DEGRADED`):**  
   Grammar/regex intents for `stop`, `cancel`, `mute`, `volume up/down`, `what time is it`, `set timer`, `dim screen`.
2. **Tier 1 — Optional Fast Smart-Home Path (`:feature:protocol-ha`, disabled until HA is configured):**  
   When Home Assistant is paired later, slots cleanly ahead of Tier 2 via HA Assist (`prefer_local_intents` / `hassil`) so deterministic light/switch/scene commands execute locally (< ~300 ms target) without invoking an LLM.
3. **Tier 2 — OpenBot Agent Primary Path (Async, `:feature:protocol-openbot`):**  
   Out-of-the-box primary handler for all non-Tier-0 requests (Q&A, email, info fetching, calendar, routines, server tasks, future smart-home delegations) via `OPENBOT_GATEWAY` (or direct `OPENAI_COMPATIBLE` endpoint).
   - If latency exceeds a configurable threshold (e.g., `1.5 s`), the phone gives an immediate non-blocking acknowledgement (`"Working on it"`) and returns to a subtle active indicator; the final answer is pushed asynchronously tagged with `corr_id`.
4. **Full Visibility & Control from OpenBot:**  
   Every utterance across all tiers emits a lightweight audit/status event (`corr_id`, `device_id`, `tier`, `transcript`, `outcome`, `latency_ms`) to OpenBot Gateway so **all** requests are inspectable and cancellable from OpenBot.

### 5.4 Single-Owner Audio Capture & Ava Decoupling (`:feature:voice-local`)
- **Single-owner `AudioRecord` + zero-GC ring buffer:** Older Android audio HALs reject concurrent `AudioRecord` readers. `VoiceSatelliteService` owns **one** `16 kHz / 16-bit / mono` PCM capture loop writing into a pre-allocated zero-GC ring buffer (~500 ms pre-roll to preserve wake-word boundary audio), fanning frames out sequentially to `WakeWordEngine` → `VadEngine` → `SttProvider`.
- **AEC & barge-in:** Attach hardware `AcousticEchoCanceler` when reported available, paired with TTS playback ducking, an elevated wake-word threshold during `SPEAKING`/`ANNOUNCING`, and an immediate screen tap-to-barge-in fallback.
- **Decoupled from HA/Ava internals:** Small attributed Kotlin audio/framing packages adapted from original `brownard/Ava` (Apache-2.0, `NOTICE` attribution) stay strictly decoupled behind `:core:contracts` (`PipelineRoutingProfile`), treating ESPHome Native API as an optional pluggable adapter rather than the app's core state machine.

---

## 6. Transport & Wire Protocols

### 6.1 OpenBot Gateway WebSocket (`:feature:protocol-openbot`, Primary Control Bus)
- **Transport:** Persistent OkHttp WebSocket over Tailscale (`wss://<host>.<tailnet>.ts.net:<port>/ws/satellite`), native platform **TLS 1.3** (`minSdk 29+`, `tailscale cert`) layered over Tailscale WireGuard, 25 s keepalive ping, exponential backoff reconnect. No Tailscale Funnel; zero public internet exposure.
- **Envelope (Text JSON frame):**
  ```json
  {
    "v": 1,
    "id": "uuid-v7",
    "seq": 42,
    "corr_id": "uuid-v7",
    "ts": "2026-12-30T19:45:00Z",
    "device_id": "kitchen-oled",
    "type": "transcript",
    "payload": {}
  }
  ```
- **Binary frames:** `16-byte corr_id` header + raw `16 kHz / 16-bit / mono` PCM chunks (for remote STT or streamed TTS).
- **Message types:**
  - Lifecycle: `hello`, `auth.ok`, `ping`/`pong`, `ack` (with `last_seq` for lossless reconnect).
  - Phone → OpenBot: `wake`, `audio.start`, `audio.end`, `transcript`, `intent.result`, `confirmation.reply`, `device.telemetry` (including thermal status & AC-power loss alerts), `error`.
  - OpenBot → Phone: `response.ack`, `response.text`, `response.audio.start|end`, `announce` (one-way TTS + banner), `ask` (TTS prompt + open mic for spoken reply), `cancel`, `widget.push`, `config.patch`, `display.mode`.
- **Gateway ↔ OpenBot Host Integration:**  
  The Phone Gateway bridges satellite WebSocket sessions to the OpenBot host using signed HTTP webhooks for inbound triggers and a loopback-only HTTP control API (`127.0.0.1`) for outbound push (`announce`, `ask`, `widget.push`) and request inspection.

### 6.2 Standards-Based Pluggable Protocols
| Protocol | Module | Status | Transport & Wire Format | Security & Discovery Notes |
|---|---|---|---|---|
| **OpenAI-Compatible HTTP/SSE** | `:feature:protocol-openbot` | **M4 (Active)** | HTTPS `/v1/audio/transcriptions`, `/v1/chat/completions` (SSE), `/v1/audio/speech` | Native TLS 1.3 + Bearer API key in Android Keystore; supports Ollama, llama.cpp, vLLM, LocalAI, or cloud APIs per stage. |
| **ESPHome Native API** | `:feature:protocol-ha` | **M5 (Modular / Disabled until HA set up)** | Server on TCP `6053`, `protobuf-kotlin-lite` (BSD-3-Clause) from MIT `api.proto`, mDNS `_esphomelib._tcp.local.` via `NsdManager` under `WifiManager.MulticastLock` | Interface seams for plaintext (`0x00`) and mandatory **Noise `NNpsk0` PSK** (`0x01`, 32-byte base64 `noise_psk` in Android Keystore). Prefer **TCP `VoiceAssistantAudio` chunks over UDP audio first** for VLAN/Tailscale routing. |
| **Wyoming** | `:feature:protocol-ha` | **M5 (Modular)** | TCP stream: UTF-8 JSON header line (`\n`) + optional JSON data + binary PCM payload; not advertised over mDNS | **No built-in TLS or auth.** The satellite server binds only to loopback or Tailscale and accepts one allow-listed peer. Used for pluggable Whisper/Piper/intent services (note Python `wyoming-satellite` was archived in early 2026 in favor of ESPHome voice protocol). |
| **HA WebSocket & Assist** | `:feature:protocol-ha` | **M5 (Modular)** | `ws(s)://<ha>:8123/api/websocket` | Live `HA_ENTITY_TILES` and Tier-1 Assist fast path once HA exists. Prefer proxying through Gateway so HA long-lived tokens stay server-side; direct LAN token stored in Android Keystore if enabled. |

---

## 7. Home Assistant & Ecosystem Discoverability (Modular / Future HA)

Detailed rationale lives in [ECOSYSTEM_STANDARDS.md](ECOSYSTEM_STANDARDS.md). Because Home Assistant is **not set up yet**, `:feature:protocol-ha` ships cleanly disabled behind feature toggles and activates without architectural changes whenever HA is deployed:

- **Home Assistant (First-Class when enabled in M5):**
  1. **Primary: ESPHome Native API (`_esphomelib._tcp.local.`, TCP `6053`)** — Zero custom HA integrations; exposes Assist Satellite (`VoiceAssistantRequest`/`Response`, `assist_satellite.announce`, `assist_satellite.ask_question` [HA Core 2025.7+]), media playback, and device entities (screen switch/brightness, mic mute, battery %, thermal status, wake-word/tier controls).
  2. **Secondary: Wyoming (configured by host and port, no mDNS)** — Modular STT/TTS backend delegation and optional pure-Wyoming satellite mode.
  3. **Companion: HA WebSocket (`/api/websocket`)** — Real-time state feeds for `HA_ENTITY_TILES` and Tier-1 Assist fast path.
- **Samsung SmartThings & Google Home (Honest Limits):**
  - **Do NOT embed a Matter device stack inside the Android APK.** Matter has no generic "third-party voice satellite / custom AOD dashboard" device type, Android's official Matter SDK is a commissioning/controller SDK rather than a certified standalone Matter accessory stack, and certified Matter devices require CSA attestation (DAC/PAA).
  - **What CAN be exposed realistically once HA exists:** Register `Reboot Assistant` in Home Assistant via ESPHome Native API, then bridge selected entities (**screen on/off & brightness, mic mute / DND switch, announce trigger button, battery %, ambient sensors**) outward to Google Home and SmartThings over local Matter multi-admin using **`Luligu/matterbridge` (`matterbridge-hass`)** (or a maintained Home Assistant Matter Hub fork). HA's native Matter integration is a controller (not an outbound bridge), and local software Matter bridges require a physical ecosystem hub/border router (Nest Hub / SmartThings Hub) on the same LAN segment.

---

## 8. Dedicated 24/7 Always-Plugged-In Appliance Mode (`:feature:kiosk` + `:app`)

Manifest components scaffolded in `app/src/main/AndroidManifest.xml`: `MainActivity` (`singleTask`, `showWhenLocked`, `turnScreenOn`), `KioskHomeLauncherAlias` (`CATEGORY_HOME`, disabled until runtime-enabled), `VoiceSatelliteService` (`foregroundServiceType="microphone"`), `BootRecoveryReceiver` (`BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`), and `KioskDeviceAdminReceiver`.

| Capability | Design (`minSdk 29+`) | Honest Android / Hardware Caveats |
|---|---|---|
| **Default Home Launcher** | Runtime-toggleable `KioskHomeLauncherAlias` targeting `MainActivity`, onboarded cleanly via **`RoleManager.createRequestRoleIntent(ROLE_HOME)`** (guaranteed on API 29+) or persistent preferred activity when Device Owner is active. | Guarantees boot-to-app and ensures a visible `TOP` activity exists before starting `VoiceSatelliteService`—**mandatory on Android 14/15+ (API 34+)** where `FOREGROUND_SERVICE_TYPE_MICROPHONE` throws `ForegroundServiceStartNotAllowedException` if started directly from `BOOT_COMPLETED`. |
| **Device Owner & LockTask** | Optional ADB provisioning (`adb shell dpm set-device-owner ai.openbot.satellite/.KioskDeviceAdminReceiver`), `setLockTaskPackages()`, granular **`setLockTaskFeatures()`** (guaranteed API 28+), `startLockTask()`, `setKeyguardDisabled(true)` when no PIN is configured. | Requires a **factory-reset device with zero Google accounts** during initial provisioning. Non-Device-Owner mode remains fully supported (`ROLE_HOME` launcher alias + `FLAG_KEEP_SCREEN_ON`) with reduced lockdown. |
| **Always-Plugged-In Keep-Awake & Thermal/Battery Safety** | Always-on AC assumption removes aggressive battery-saving compromises (`FLAG_KEEP_SCREEN_ON`, `stay_on_while_plugged_in = 3`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, continuous wake-word + 25 s WSS ping). **Primary 24/7 hazard becomes heat & battery swelling:** register **`PowerManager.OnThermalStatusChangedListener`** (guaranteed API 29+) to auto-step down `PerformanceTier` / dim brightness on `THERMAL_STATUS_MODERATE+`, emit `device.telemetry` alerts on AC disconnect or battery temp > 40°C / 45°C, and include an OEM setup guide for enabling **80% charge protection** (e.g., Samsung Protect Battery / Pixel Charging Optimization / Xiaomi Smart Charging). | Continuous 100% trickle charging + warm enclosed mounts accelerates Li-ion swelling over 12–24 months. Software cannot override hardware charge controller limits without root, so OEM charge-limit settings + ventilated mounts + thermal throttling are mandatory operational practices. |
| **Crash & Hang Recovery** | Uncaught-exception handler + scheduled self-restart into `MainActivity`; WebSocket 25 s ping + exponential backoff reconnect; `VoiceSatelliteService` persistent low-priority notification & audio-focus preemption recovery (`Nailik/rhasspy_mobile` MIT reference). | Keeps unattended devices self-healing across weeks. |
| **Power-Loss Recovery** | **Soft reboot / brownout with battery left:** boots directly to `KioskHomeLauncherAlias` → `MainActivity.onResume()` → starts `VoiceSatelliteService`. **AC loss:** immediate alert sent to OpenBot while on battery. **Full 0% drain → AC restored:** hardware/bootloader-dependent. | Standard unrooted Android enters offline charging mode on AC return. Select unlocked devices (Pixel/Motorola) support `fastboot oem off-mode-charge 0`, whereas **Samsung and locked-bootloader phones generally do not**. Mitigation: low-battery alert before 0% or small inline USB UPS/power-bank pass-through if outage auto-boot is required. |

---

## 9. OLED-First Visual Design, Modular Widgets & Performance Tiers (`:feature:ambient-ui`)

### 9.1 OLED-First Burn-In Protection & Display Cutouts
Android system AOD cannot be replaced without root; `MainActivity` renders a full-screen surface over classic Android Views / hardware `Canvas`:
- **0 Hz Idle Invariant:** Enforced in `VisualTuningConfig` (`require(idleFrameRateHz == 0)`). Idle screens draw strictly on discrete clock-minute ticks, widget updates, or burn-in shifts—zero continuous render loops when idle.
- **OLED-First Default (`DisplayPanelType.OLED`):** True `#000000` background, edge-to-edge **`DisplayCutout` (`LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES`, guaranteed API 28+)** safe inset handling so notches/punch-holes blend invisibly into black without letterboxing, thin desaturated typography, bounded Lissajous pixel drift (`pixelShiftAmplitudePx` every `pixelShiftIntervalSec`), and periodic quadrant swaps (`quadrantShiftIntervalMin`).
- **Adaptive Dimming & LTPO Refresh Drop:** Ambient light sensor (`TYPE_LIGHT`) + night schedule + optional room-occupancy blanking; on API 30+, request minimal idle refresh rate via `Surface.setFrameRate()`; instant wake on wake word, tap, or proximity.
- **Optional LCD Fallback (`DisplayPanelType.LCD`):** Available in Settings for non-OLED secondary mounts (disables pixel-shift jitter, enforces low `lcdIdleBacklightFloor`, supports scheduled/proximity blanking).

### 9.2 Modular Idle Widget Grid (Standalone Out of the Box)
Backed by `WidgetSlotConfig` persisted in AndroidX DataStore and editable via protected on-device settings or remote `widget.push` from OpenBot:
1. `CLOCK` — Minimal / typographic / analog clock (offline, always available).
2. `WEATHER` — Cached conditions/forecast pushed/pulled via OpenBot Gateway (or HA later; stale indicator in `OFFLINE_DEGRADED`).
3. `CALENDAR` — Upcoming events pushed via OpenBot Gateway (or HA later).
4. `LAST_ANSWER` — Last transcript + concise answer card (auto-fades back to idle after TTL).
5. `DEVICE_HEALTH` — Charger/AC state, battery % & temperature, thermal status, Wi-Fi/Tailscale/Gateway status, mic-mute badge.
6. `HA_ENTITY_TILES` *(Optional / hidden by default until HA is configured)* — Pinned room sensors, lights, switches, quick-tap toggles via HA WebSocket.

### 9.3 Performance Tiers & Per-Device Tuning
Matches `VisualTuningConfig.forTier()` in `:core:contracts` (unit-tested in `PerformanceTierTest.kt`), auto-selected at first launch from RAM/CPU/API level, overridable per device in Settings or from OpenBot, with **automatic native `PowerManager.OnThermalStatusChangedListener` step-down** (`minSdk 29+`):

| Tier (`PerformanceTier`) | Target Hardware (`minSdk 29+`) | Idle FPS | Active Animation FPS | OLED Shift (`amp` / `interval` / `quadrant`) | Glow & Particles | LCD Fallback Floor | Local ML Default |
|---|---|---:|---:|---|---|---:|---|
| `TIER_0_ULTRA_LIGHT` | 2 GB RAM / older SoC (API 29+) | **0 Hz** | 15 fps | 4 px / 60 s / 15 min | `false` | `0.015` | `microWakeWord` v2 + v2 `vad`; remote STT, Android TTS |
| `TIER_1_BALANCED` *(default for old OLED phones)* | 3–4 GB RAM (2018–2021 OLED mid-range) | **0 Hz** | 30 fps | 6 px / 60 s / 15 min | `false` | `0.020` | `microWakeWord` v2 + Silero VAD + local Piper/Android TTS; remote or small local STT |
| `TIER_2_HIGH_CRAFT` | 4–6+ GB RAM (flagship old / modern OLED, e.g., Redmi Note 13) | **0 Hz** | 60 fps | 8 px / 45 s / 12 min | `true` (+ API 31+ `RenderEffect` glow) | `0.025` | Full optional on-device `sherpa-onnx` pipeline + rich Canvas orb/glow/particles |

Independent user overrides: `panelType` (`OLED`/`LCD`), `activeAnimationFps`, `pixelShiftAmplitudePx`, `pixelShiftIntervalSec`, `quadrantShiftIntervalMin`, `enableGlowAndParticles`, `lcdIdleBacklightFloor`, night-dim schedule.

---

## 10. Security, Privacy & License Hygiene

> **Cleartext policy (HIGH-1 residual, decided 2027-01-01).** The platform network security config permits cleartext because Android domain-config cannot express private IP ranges for user-entered endpoints. Enforcement happens in the app: `CleartextPolicy` (`:core:contracts`) allows `ws://` and `http://` only when every resolved address is loopback, RFC1918, link-local, IPv6 ULA, or shared/CGNAT & Tailscale (100.64/10, fd7a:115c:a1e0::/48). It checks at connect time through an OkHttp `Dns` wrapper and on every redirect. All other hosts require TLS. Accepted cleartext endpoints show a persistent warning. Home Assistant stays stricter: its token goes over TLS only, with a warned opt-in for loopback or Tailscale. Residual risk: devices on the same LAN can read cleartext traffic to private hosts. Users who need confidentiality should use TLS or Tailscale.


### 10.1 Security & Privacy Controls
- **Network isolation:** Tailscale ACLs (or LAN firewall rules) restrict `tag:voice-node` phones to reach only the Phone Gateway port (and HA if directly paired later). Zero public internet endpoints; `android:allowBackup="false"` prevents adb/cloud backup leakage; native platform **TLS 1.3** (`minSdk 29+`).
- **Keystore-only secrets:** Gateway device bearer token (provisioned via one-time QR code), OpenAI API keys, and future ESPHome `noise_psk` / optional direct HA token live solely in **Android Keystore**-backed encrypted storage. Per-device tokens are individually revocable from OpenBot/Gateway.
- **Action safety & spoken redaction (Default-Safe Policy):** Irreversible or external OpenBot actions (sending emails/messages, payments, destructive host commands) are **blocked from unconfirmed voice execution by default** and require explicit spoken confirmation bound to `corr_id` plus OpenBot's user-approval gate. Spoken replies redact secrets/tokens and summarize sensitive content unless explicitly opened on screen.
- **Microphone & audio discipline:** Hardware/software mute halts `AudioRecord` at the OS level and displays a persistent visual mute indicator. Audio buffers exist only in RAM and are discarded immediately after wake/STT; debug capture is disabled by default; `AudioAttributes.ALLOW_CAPTURE_BY_NONE` (`minSdk 29+`) protects TTS playback privacy.

### 10.2 License Hygiene (Apache-2.0 Repository)
All dependencies, schemas, and bundled weights must be **Apache-2.0, MIT, BSD-2/3-Clause, or public domain** (full audit in [REUSE_INVENTORY.md](REUSE_INVENTORY.md) and [NOTICE](../NOTICE)):
- **Approved / Planned:** `k2-fsa/sherpa-onnx` (Apache-2.0; verify individual checkpoint cards before bundling), LiteRT + `microWakeWord` v2 + `esphome/micro-wake-word-models` (`okay_nabu`, `hey_jarvis`, `vad` — Apache-2.0), `brownard/Ava` upstream ONLY (Apache-2.0), `home-assistant/android` `:microwakeword` reference (Apache-2.0), `esphome/esphome` `api.proto` schema ONLY (MIT), `OHF-Voice/wyoming` (MIT), `Nailik/rhasspy_mobile` FGS reference (MIT), OkHttp / Coroutines / Serialization / AndroidX (Apache-2.0), `protobuf-kotlin-lite` (BSD-3-Clause).
- **Strictly Excluded:** `knoop7/Ava-Pro` (CC BY-NC-ND 4.0), `Domi04151309/AlwaysOn` (GPL-3.0), ESPHome C++ runtime (GPL-3.0), bundled `openWakeWord` `alexa_v0.1.onnx` weights (CC BY-NC-SA 4.0 — never bundled), Picovoice Porcupine (proprietary), `wallpanel-android` (archived / WebView-heavy), Vosk (excessive RAM for 24/7 KWS).

---

## 11. Verification Strategy, Finalized Decisions & Engineering Gaps

### 11.1 Milestone Verification & Build Workflow
- **Local & CI builds:** `./gradlew test assembleDebug` or `bash scripts/verify-apk.sh` (runs unit tests, builds the debug APK, and verifies `minSdkVersion:'29'` with `aapt2`).
- **Release builds:** `./gradlew assembleRelease` runs R8 and resource shrinking (keep rules in `app/proguard-rules.pro`). It signs the APK when `ORBIT_KEYSTORE_PATH`, `ORBIT_KEYSTORE_PASSWORD`, `ORBIT_KEY_ALIAS` and `ORBIT_KEY_PASSWORD` are set in the environment or `~/.gradle/gradle.properties`, and produces an unsigned APK otherwise. `-Porbit.abiSplits=true` builds one APK per ABI. `./gradlew assembleSmoke` builds the same R8 configuration with an on-device self-test (`app/src/smoke`).
- **Device & emulator matrix:** Verified on physical OLED Android devices (including OEM builds with aggressive background management such as MIUI/HyperOS and One UI) alongside a **2 GB RAM / API 29** Android emulator representing the low-RAM hardware floor. Validates reboot/kiosk recovery + thermal listener (`M1`), 0 Hz idle redraws & OLED burn-in shift (`M2`), `microWakeWord` v2 (`okay_nabu` & `hey_jarvis` + `vad`) CPU/RAM/false-wake benchmarks (`M3`), OpenBot Gateway WSS end-to-end voice + push announce + offline degradation (`M4`), and modular HA ESPHome/Wyoming discovery when HA is enabled (`M5`).
- **Quality & security verification:** Kiosk lockdown, authentication, Keystore storage, and network protocol adapters undergo dedicated QA and security verification before release.

### 11.2 Finalized Product Decisions (2026-12-30)
| Decision Area | Finalized Choice |
|---|---|
| **`minSdk` floor** | **`minSdk 29` (Android 10)** — guarantees `setLockTaskFeatures`, `DisplayCutout`, `RoleManager` (`ROLE_HOME`), `PowerManager` Thermal HAL 2.0, and native TLS 1.3; API 30–35+ features layer via progressive enhancement. |
| **Display target** | **OLED-first** (`#000000`, 0 Hz idle, `DisplayCutout` edge-to-edge, Lissajous + quadrant burn-in protection); LCD retained as optional fallback. |
| **Power profile** | **Always plugged in (24/7 dedicated mount)** — prioritizes continuous responsiveness, thermal throttling, AC-loss alerting, and OEM 80% charge-limit hygiene over battery conservation. |
| **Default wake word** | **`microWakeWord` v2 `"Okay Nabu"` + v2 `vad` gate** (Apache-2.0, highest recall) bundled with **`"Hey Jarvis"` (~60 KB) as a 1-tap toggle** for rooms with Google Home/Android speakers; mainstream wake words excluded; modular `WakeWordEngine` SPI preserved. |
| **Backend priority** | **Standalone / OpenBot-first** (`:feature:protocol-openbot` prioritized ahead of `:feature:protocol-ha`); Home Assistant (ESPHome/Wyoming/HA WS) stays cleanly modular for later. |
| **Repository** | Private GitHub repo `https://github.com/dcuevasa/openbot-satellite-android`, Apache-2.0, codename `Reboot Assistant`. |

### 11.3 Remaining Engineering Checks (Non-Blocking for M1)
- **M1 device onboarding modes:** Validate non-Device-Owner `ROLE_HOME` soft-kiosk operation on everyday phones alongside full ADB Device Owner `LockTask` provisioning on factory-reset dedicated mounts.
- **M3 on-device benchmarks:** Measure real-device CPU, RAM, thermal drift, and false-accept rate of `microWakeWord` v2 (`okay_nabu` vs `hey_jarvis` + `vad`) and optional local `sherpa-onnx` STT/TTS.
- **M4 gateway push contract:** Finalize the outbound push API schema between the OpenBot host service and the Phone Gateway before M4 server implementation.
- **M5 HA encryption prep:** Select the specific Apache-2.0/MIT Kotlin/JVM Noise `NNpsk0` library before implementing ESPHome encrypted framing.
