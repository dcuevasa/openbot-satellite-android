# OSS Reuse Inventory & License Hygiene

`openbot-satellite-android` is licensed under **Apache-2.0**. Every direct dependency, vendored snippet, schema, and bundled model weight must be license-compatible (Apache-2.0, MIT, BSD-2/3-Clause, or public domain).

Checked: 2026-12-30.

## 1. Direct Runtime Dependencies (Planned per Milestone)

| Library / Project | License | Milestone | Role & Rationale |
|---|---|---|---|
| `k2-fsa/sherpa-onnx` | Apache-2.0 | M3 | Open-vocabulary streaming Zipformer `KeywordSpotter` (text-defined wake words without retraining), Silero VAD, optional local streaming STT & Piper/Kokoro TTS (`arm64-v8a` & `armeabi-v7a`). **Verify individual pre-trained model checkpoint cards before bundling.** |
| `com.google.ai.edge.litert:litert:1.4.2` | Apache-2.0 | M3 *(Active)* | Ultra-low-RAM INT8 runtime for `microWakeWord` v2 (~34–60 KB `.tflite` models; `arm64-v8a` + `armeabi-v7a`). |
| `kahrendt/microWakeWord` & `esphome/micro-wake-word-models` | Apache-2.0 | M3 *(Active)* | Bundled v2 wake-word & speech-gate models (`okay_nabu`, `hey_jarvis`, `vad` — Open Home Foundation). |
| TensorFlow Lite Micro Frontend (`microfrontend/lib`) | Apache-2.0 | M3 *(Active)* | Fixed-point 40-channel mel spectrogram extractor compiled into `liborbit_microfrontend.so`. |
| `mborgerding/kissfft` | BSD-3-Clause | M3 *(Active)* | Fixed-point FFT dependency used by TensorFlow Lite Micro Frontend. |
| `Kenney Interface Sounds 1.0` (`kenney.nl/assets/interface-sounds`, WAV mirror `Calinou/kenney-interface-sounds`) | CC0-1.0 (Public Domain) | M4 *(Active)* | Bundled default studio UI sound pack (13 PCM16 WAV clips under `feature/ambient-ui/src/main/assets/sfx/kenney_interface/`, verbatim `LICENSE.txt`; attribution: Created/distributed by Kenney, www.kenney.nl). |
| `com.squareup.okhttp3:okhttp:4.12.0` | Apache-2.0 | M4 *(Active)*–M5 | WebSocket client (OpenBot Gateway, HA `/api/websocket`) and HTTP/SSE (OpenAI-compatible APIs). Test-only `mockwebserver:4.12.0`. |
| `org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.0` | Apache-2.0 | M4 *(Active)*–M5 | Lightweight reflection-free DOM JSON parsing for Gateway envelopes, OpenAI payloads, and future Wyoming/HA frames (R8-friendly). |
| `com.google.zxing:core:3.5.3` | Apache-2.0 | M6 *(Active)* | On-device QR decoding for setup pairing (no Google ML Kit). |
| AndroidX CameraX `1.7.0` (`camera-camera2`, `camera-lifecycle`, `camera-view`) | Apache-2.0 | M6 *(Active)* | Camera preview and frames for the QR scanner. |
| `org.bouncycastle:bcprov-jdk18on:1.87` | Bouncy Castle Licence (MIT-style) | M5 *(Active)* | X25519 and ChaCha20-Poly1305 for the ESPHome Noise transport (JCA lacks X25519 on API 29). |
| `com.google.protobuf:protobuf-kotlin-lite` | BSD-3-Clause | M5 *(Active)* | Lite protobuf codegen for optional ESPHome Native API messages (`api.proto`). |
| `org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2` | Apache-2.0 | M4 *(Active)* | Structured concurrency for streaming delegation, Gateway reconnect loops, and state flows. |
| AndroidX `datastore-preferences` / `lifecycle` | Apache-2.0 | M1–M2 | Atomic settings/widget-layout persistence and lifecycle-safe state collection. |

## 2. Code & Protocol Schemas to Adapt or Reference (With `NOTICE` Attribution)

| Upstream Project | License | What We Reuse | What We Do NOT Copy |
|---|---|---|---|
| **`brownard/Ava`** *(original upstream ONLY)* | Apache-2.0 | Kotlin + TFLite `microWakeWord` audio streaming / ring-buffer patterns and ESPHome Native API Kotlin framing (`minSdk 29` host). | Do **not** pull any commits or code from `knoop7/Ava-Pro` (see exclusions). |
| **`home-assistant/android`** (`:microwakeword`) | Apache-2.0 | Reference for Android audio capture pipeline and `microWakeWord` v2026.2.3+ integration. | Do **not** fork the monolith (Lovelace WebView, 100+ sensors, Wear/Auto coupling). |
| **`esphome/esphome`** (`components/api/api.proto`) | **MIT** (schema/Python) | `api.proto` schema definition for Home Assistant voice satellite discovery & message framing. | **Strictly exclude** all ESPHome C++/`.h` firmware code (GPL-3.0). |
| **`OHF-Voice/wyoming`** | MIT | JSONL + raw PCM wire protocol specification and Zeroconf service conventions (`_wyoming._tcp.local.`). | Archived Python `wyoming-satellite` runtime (replaced by ESPHome protocol in HA ecosystem). |
| **`Nailik/rhasspy_mobile`** | MIT | Reference for Android foreground microphone service state machines and audio preemption edge cases. | Do **not** adopt KMM/Compose shell or Porcupine integration. |

## 3. Explicitly Excluded Projects & Models

| Project / Artifact | License / Issue | Reason Excluded |
|---|---|---|
| **`knoop7/Ava-Pro`** | **CC BY-NC-ND 4.0** | Core Pro additions forbid commercial use and derivative works. Never copy or fork. |
| **`Domi04151309/AlwaysOn`** | **GPL-3.0-only** | Strong copyleft incompatible with Apache-2.0 relicensing. Native OLED pixel-shifting is ~250 LoC clean-room Kotlin. |
| **ESPHome C++ firmware runtime** | **GPL-3.0** | Incompatible with Apache-2.0; only MIT `api.proto` schema is used. |
| **`dscripka/openWakeWord` pre-trained `alexa_v0.1.onnx`** | **CC BY-NC-SA 4.0** | Pre-trained weights carry NonCommercial/ShareAlike restrictions. Framework code itself is Apache-2.0, so users may optionally **import** their own models at runtime without bundling NC weights in this repo. |
| **Picovoice Porcupine** | Proprietary | Requires console `AccessKey` with active-device caps (~3 devices free tier; expensive annual commercial plans). |
| **`TheTimeWalker/wallpanel-android`** | MIT (Archived May 2025) | Last release `v0.12.0` (Oct 2023); WebView-heavy shell unsuitable for old Android RAM budgets. |
| **Vosk (`vosk-android`)** | Apache-2.0 | Full continuous ASR (~40–50 MB model, 100–200+ MB RAM); 5–10x heavier than dedicated KWS for 24/7 wake word. |
