# Deployment: Home Assistant (optional)

> Home Assistant support is **optional and disabled by default**. The phone works standalone
> against on-device mode or the endpoints in [DEPLOY_ENDPOINTS.md](DEPLOY_ENDPOINTS.md) with HA
> never enabled. This guide covers turning the HA module on.
>
> **Verification status:** code-complete with host-side interop tests (ESPHome Noise and Wyoming
> Python clients). **On-device + real Home Assistant verification is pending** — discovery inside
> a real HA instance, announcements, entity tiles, the Assist fast path, and live voice have not
> yet been confirmed against a live HA deployment. Treat the steps below as the intended setup,
> not a verified walkthrough.

## 1. Enable HA in the app

In **Customize → Hub & Voice → Home Assistant**, enable Home Assistant. Nothing starts until
this is on: with HA disabled, the module opens no sockets and publishes no discovery records.
Into the HA WebSocket URL field enter your instance, e.g.
`wss://<ha-host>:8123/api/websocket` (see §4 for the cleartext rule), and paste a
**long-lived access token** — it is stored only in the Android Keystore vault, masked in the UI,
and never logged.

Two behaviour toggles sit next to it:

- **Assist fast path** (on by default): when HA is enabled and connected, Tier-1 HA Assist gets
  first attempt at an utterance before the OpenBot agent; a miss escalates to the normal path.
- **Show entity tiles**: surfaces the optional `HA_ENTITY_TILES` card fed by HA state; hidden
  until HA is configured.

## 2. ESPHome Native API discovery

The primary HA path is the phone presenting itself as an ESPHome device, so HA discovers it with
zero custom integrations:

- The app runs an ESPHome Native API server on TCP **6053** (configurable, 1024–65535).
- Advertising is a **separate opt-in**: with mDNS enabled, the app publishes
  `_esphomelib._tcp.local.` (via `NsdManager`) with the node name, friendly name
  (`Reboot Assistant`), platform `ANDROID`, and — when a Noise PSK is set — the encryption
  attribute. Leave mDNS off if your network hygiene forbids advertisement; HA can still be
  pointed at the phone manually.
- In HA, accept the discovered ESPHome device; it exposes Assist Satellite
  (`assist_satellite.announce`, and `ask_question` on HA Core 2025.7+), media playback, and
  device entities (screen switch/brightness, mic mute, battery %, thermal status).

## 3. Noise PSK (ESPHome encryption)

- Keep **Require Noise encryption** on (default). The phone then accepts only Noise `NNpsk0`
  sessions (`0x01`) and rejects plaintext (`0x00`) connections.
- The PSK is a **32-byte base64** `noise_psk` stored in the Keystore vault (masked preview only).
  Enter the same PSK in the HA ESPHome device's encryption settings — a mismatch fails the
  handshake before any audio flows.
- Turning Noise off re-enables plaintext ESPHome framing. Only do this on a physically isolated
  lab LAN; it has no confidentiality or authentication.

## 4. HA WebSocket and the long-lived token

The HA token travels **over TLS only**: a `ws://` URL is refused unless the separate
**allow insecure local HA** opt-in (off by default) is enabled *and* every resolved address is
loopback or a Tailscale/VPN address (the app resolves with a restricted DNS that drops any other
answer). The same restriction applies to media fetched from HA: only audio from the configured
HA origin, without redirects, bounded in size.

> Prefer proxying through a Gateway so the token stays server-side. If you enable the insecure
> opt-in, anyone who can reach the HA port on that tailnet path can read the token in transit —
> see the cleartext warning in [DEPLOY_ENDPOINTS.md](DEPLOY_ENDPOINTS.md) §3.

If HA itself fronts a reverse proxy, use its `wss://` endpoint and keep the opt-in off.

## 5. Wyoming

Wyoming is the pluggable STT/TTS/intent path (Whisper/Piper/etc.), **not advertised over mDNS** —
only the ESPHome service is published.

- Wyoming has **no TLS and no built-in auth**. The phone's Wyoming satellite server (default TCP
  **10700**) therefore binds only to loopback or the device's Tailscale/VPN address, and accepts
  connections only from an **allow-list**: the explicit comma-separated client list in settings,
  or, if that is blank, the host in the HA WebSocket URL. Keep this list to your HA host only.
- An optional Wyoming token can be required, but note: **Home Assistant's Wyoming integration
  cannot send a token**, so in practice the IP allow-list above is the control that protects the
  Wyoming port. Leave the token unset for stock HA, and unset it deliberately — do not imagine
  the allow-list is a secret.
- For outbound Wyoming STT/TTS *clients* (calling your Whisper/Piper services), set the endpoint
  fields in the HA section; blank means unused. Wyoming stages also become selectable per-stage
  in Hub & Voice once HA is enabled (see DEPLOY_ENDPOINTS.md §2).

## 6. Live mic streaming

**Live voice streaming** (off by default) streams mic audio to HA during a turn instead of the
record-then-send path: ESPHome voice stream first, Wyoming second. Enable it only once the
ESPHome/Wyoming path above is working end-to-end — with it off, turns use the standard pipeline
and the generated reply still plays locally.

## 7. After enabling — checklist and honest limits

1. Enable HA, set the `wss://` URL and token, run the HA connection test; expect the HA status
   to report the ESPHome listener (port and Noise/plain state) alongside the WS result.
2. Enable mDNS only if you want discovery; confirm the device appears in HA's ESPHome
   integrations and completes the Noise handshake.
3. Say a wake word and a light command: with the Assist fast path on, HA should answer locally;
   an unmatched utterance escalates to the normal agent path.
4. **Pending real-world verification** (see banner): discovery in a real HA, announcements and
   `ask_question`, entity tiles, live voice, Keystore storage on device, and VPN-interface
   detection have not yet been exercised on a phone against a live HA. Report discrepancies
   rather than assuming this guide is wrong or the code is.
