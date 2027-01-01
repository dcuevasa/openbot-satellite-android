# Deployment: STT / Agent / TTS Endpoints

> Applies to `openbot-satellite-android` (`OpenBot Orbit`, package `ai.openbot.satellite`, `minSdk 29`).
> The phone can run fully on-device, talk to an OpenAI-compatible HTTP server, or talk to an
> OpenBot Gateway over WebSocket. This guide covers the two remote options. The Gateway itself is
> a **protocol spec only** — no Gateway server ships with this repo yet (see
> [GATEWAY_PROTOCOL.md](GATEWAY_PROTOCOL.md)). Until a Gateway server exists, use the
> OpenAI-compatible endpoints below, or on-device mode.

## 1. Choose a backend mode

In **Customize → Hub & Voice**, the backend mode is one of:

| Mode | Effect |
|---|---|
| `Offline Local` (default) | Wake word, VAD, Tier-0 commands, and (where configured) local STT/TTS run on the phone. No network calls. |
| `OpenAI-Compat` | STT, agent (LLM), and TTS call your OpenAI-compatible server over HTTP/SSE. |
| `OpenBot Gateway` | STT and agent go over the Gateway WebSocket (`wss://`/`ws://`). TTS still uses the OpenAI-compatible base URL if one is set, otherwise on-device. |

Per-stage routing is resolved automatically from the mode and whatever URLs are set; a stage with
no usable endpoint falls back to on-device (`offlineFallbackToLocal`).

## 2. OpenAI-compatible endpoints

### Configuration fields

Set the shared base URL, then override per stage if a stage lives on a different host:

| Field | Meaning | Default if blank |
|---|---|---|
| OpenAI base URL | Base for all three stages, e.g. `https://<host>:<port>` (the app appends `/v1/...` unless the URL already ends in `/v1`) | — |
| LLM model | Model name sent to chat completions | `gpt-4o-mini` |
| System prompt | System message for the agent | "You are OpenBot Orbit, a concise, helpful home voice assistant…" |
| STT model | Model sent to transcriptions | `whisper-1` |
| TTS model / voice | Model and voice sent to speech | `tts-1` / `alloy` |
| Device ID | Identifier sent to the Gateway | `orbit-satellite` |
| Gateway WS URL | Full WebSocket URL, e.g. `wss://<host>.<tailnet>.ts.net:<port>/ws/satellite` | — |

| Per-stage override (enable "per-stage overrides" first) | Stage choice (`Auto`, `Gateway WS`, `OpenAI HTTP`, `Wyoming TCP`, `On-Device`) | Base-URL override for that stage |
|---|---|---|
| STT | defaults to mode-driven choice | used for `/v1/audio/transcriptions` |
| LLM (agent) | defaults to mode-driven choice | used for `/v1/chat/completions` |
| TTS | defaults to mode-driven choice | used for `/v1/audio/speech` |

If per-stage overrides are enabled but a stage override URL is blank, the shared base URL is used.
Turn **per-stage overrides** off to return to mode-driven routing.

### API keys

Keys are stored only in the Android Keystore-backed secret vault (AES-256-GCM) — never in the
plain settings, logs, or the UI beyond a masked preview. There is one shared OpenAI-compatible
key plus optional per-stage keys; a per-stage key wins for its stage, otherwise the shared key is
used. The Gateway token is a separate Keystore entry.

| Secret | Used for |
|---|---|
| Gateway token | `Authorization: Bearer <token>` on the Gateway WebSocket upgrade |
| Shared OpenAI-compatible API key | Fallback key for STT, LLM, and TTS HTTP calls |
| STT / LLM / TTS API key | Per-stage override of the shared key, when set |

These are sent as `Authorization: Bearer <key>` headers only. If your server needs no key, leave
the field blank — the header is then omitted.

### What the app calls

| Stage | Request | Notes |
|---|---|---|
| STT | `POST <base>/v1/audio/transcriptions`, multipart form: `file=utterance.wav` (16 kHz WAV), `model`, `response_format=json`, optional `language` | Reads the transcript from the JSON `text` field |
| Agent (LLM) | `POST <base>/v1/chat/completions`, JSON `{model, stream, messages:[system?, user]}`, `Accept: text/event-stream, application/json` | SSE streaming is tried first; on HTTP 400/422/501 it retries once with `stream:false` and parses a plain JSON reply |
| TTS | `POST <base>/v1/audio/speech`, JSON `{model, input, voice, response_format:"wav"}` | Decodes the returned WAV/PCM and plays it; falls back to on-device Android TTS if the call fails |

Test the same server from any shell before blaming the phone (replace host, port, model, and key):

```bash
curl -s https://<host>:<port>/v1/models -H "Authorization: Bearer <api-key>"
curl -s https://<host>:<port>/v1/chat/completions -H "Authorization: Bearer <api-key>" \
  -H "Content-Type: application/json" \
  -d '{"model":"<llm-model>","messages":[{"role":"user","content":"Say hello in one short sentence."}]}'
curl -s https://<host>:<port>/v1/audio/transcriptions -H "Authorization: Bearer <api-key>" \
  -F file=@utterance.wav -F model=<stt-model> -F response_format=json
```

## 3. TLS, and the cleartext warning

**Use `https://` / `wss://` whenever you can.** The app requires TLS for any host outside the
local ranges below, and refuses to follow a redirect from TLS down to cleartext.

Cleartext (`http://` / `ws://`) is accepted **only** when *every* resolved address of the host is
one of:

- loopback (`127.0.0.0/8`, `::1`)
- RFC 1918 private (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`)
- link-local (`169.254.0.0/16`, `fe80::/10`)
- IPv6 unique-local (`fc00::/7`, which includes Tailscale's `fd7a:115c:a1e0::/48`)
- shared address space / CGNAT and Tailscale (`100.64.0.0/10`)

This is enforced in app code (`CleartextPolicy`) at connect time — including on every redirect
hop and every DNS answer — because Android's network security config cannot express private IP
ranges. A hostname that resolves to even one public address is refused ("…is not a LAN or
Tailscale address; use https:// or wss://"), as is an unresolvable hostname in cleartext mode.

> **Warning — `Unencrypted (LAN/Tailscale)`.** Whenever a configured endpoint (Gateway, OpenAI
> base, or a per-stage override) uses cleartext, the app shows a persistent warning naming the
> affected endpoint(s). Cleartext means any device that can reach the path between the phone and
> the host can read the audio and the Bearer tokens in transit. Treat LAN/Tailscale cleartext as
> a convenience for trusted networks only; use TLS (or Tailscale itself, §4) when the traffic
> matters.

## 4. Tailscale setup (recommended path to the host)

Running the phone and the endpoint host on the same tailnet gives private addressing **and**
WireGuard encryption, so endpoints resolve inside `100.64.0.0/10` and cleartext, if used, never
traverses the public internet.

1. Install Tailscale on both the phone and the endpoint host, and sign both into the same tailnet.
2. Give the host a stable name. Prefer its MagicDNS name (`https://<host>.<tailnet>.ts.net:<port>`)
   over its `100.x` address — the app resolves the name and checks every answer against the
   cleartext policy above.
3. For TLS on that name, obtain a certificate on the host:

   ```bash
   tailscale cert <host>.<tailnet>.ts.net
   ```

   Then point the endpoint at `https://<host>.<tailnet>.ts.net:<port>` (or
   `wss://<host>.<tailnet>.ts.net:<port>/ws/satellite` for the Gateway). Instances whose
   certificates chain to a CA the phone does not trust will fail the handshake — use a
   system-trusted certificate.
4. Restrict reachability with a tailnet ACL so satellite phones can reach only what they need,
   for example (adapt ports/hosts to your deployment):

   ```json
   {
     "acls": [
       { "action": "accept", "src": ["tag:voice-node"], "dst": ["<endpoint-host>:<port>"] }
     ]
   }
   ```

   Do **not** use Tailscale Funnel for these endpoints: they must stay tailnet-only, with zero
   public exposure.

Verify from the host's own shell that the name resolves to a tailnet address before testing from
the phone:

```bash
tailscale status
tailscale ping <host>.<tailnet>.ts.net
```

## 5. Importing configuration (QR / file / pasted config)

> **Status:** first-run onboarding and config import are being implemented in M6 item 3 and are not in the app yet. Until they ship, enter these values manually in **Customize -> Hub & Voice**.

First-run onboarding ("Connect your Gateway") imports one compact UTF-8 JSON format — the same
format for a scanned QR code (JSON encoded directly), an imported config file (`.orbitconfig`
or `.json`, picked via the system document picker — no storage permission), and pasted config
text. Scanning, importing, or pasting **never auto-connects**: a successful parse opens a review
screen showing each endpoint's role, normalized URL, and security status, where the bearer token
is entered separately (below). Camera permission is requested only when you tap "Scan QR code";
denying it leaves import/paste available and does not block setup.

```json
{
  "format": "openbot.orbit.pair",
  "version": 1,
  "name": "Home Gateway",
  "expiresAt": "2027-01-01T00:00:00Z",
  "endpoints": [
    { "kind": "gateway", "url": "wss://<host>.<tailnet>.ts.net/ws/satellite" },
    { "kind": "api", "url": "https://<host>.<tailnet>.ts.net" }
  ]
}
```

### Schema

| Field | Required | Rules |
|---|---|---|
| `format` | yes | Exact marker `openbot.orbit.pair` |
| `version` | yes | Integer; only `1` is supported in M6 |
| `endpoints` | yes | Array of 1–2 endpoints (below) |
| `name` | no | Display name for the config |
| `expiresAt` | no | ISO-8601 UTC timestamp; a missing expiry is **not** treated as expired |

Endpoint objects carry `kind` and `url`:

- `gateway` — required **exactly once**; `url` must be `ws://` or `wss://`.
- `api` — optional, **at most once**; `url` must be `http://` or `https://`. This is the
  OpenAI-compatible base URL of §2.
- Any other `kind` is unsupported in M6 — the whole config is rejected, not partially imported.

Input-size caps: QR payloads up to **8 KiB**, config files/paste up to **64 KiB**.

### Validation (before anything is saved or connected)

1. UTF-8 JSON only, exact `format` marker, `version` = 1. Malformed JSON, missing required
   fields, duplicate endpoint kinds, extra endpoints, and invalid timestamps are each rejected
   with their own error (see the error table below). An `expiresAt` in the past is expired.
2. Every URL must be a valid absolute URL with a host. Fragments, user-info, unsupported
   schemes, and whitespace/control characters are rejected; blank paths are rejected only where
   the endpoint contract requires one. URLs are normalized for display, with valid path/query
   preserved.
3. **Cleartext gate:** `CleartextPolicy.errorFor()` runs off the main thread for every
   `http://`/`ws://` URL (§3). Cleartext is allowed only if resolution succeeds and **every**
   resolved address is loopback, RFC 1918, link-local, IPv6 ULA, or `100.64.0.0/10`
   (shared/CGNAT & Tailscale). Unresolved, mixed local/public, or public cleartext targets are
   rejected with the policy's actionable "use HTTPS/WSS" reason. `https://`/`wss://` URLs are
   accepted without the local-address restriction. The cleartext check is re-run at connection
   time and on redirects — a DNS change or redirect to a disallowed address blocks the request.
4. **No credentials in the config.** Embedded credential fields (`token`, `bearerToken`,
   `authorization`, URL user-info) are rejected rather than silently imported. The
   QR/config contains endpoint addresses only — never a token. Pairing codes and
   token-exchange flows are **not supported in M6**; they are deferred until a Gateway server
   exists to exchange with, so manual token entry (below) is the path for now.

Errors are shown inline, associated with their fields; non-secret form input is retained for
correction. Raw QR/config contents, endpoint query secrets, and token values are never logged.

### Import error messages

| Condition | Message shown |
|---|---|
| Bad/unsupported QR contents | "This isn't a valid Orbit setup code. Scan another code or import a config file." |
| Unsupported schema version | "This setup code uses an unsupported version. Ask for a version 1 Orbit config." |
| Expired QR/config | "This setup code has expired. Ask for a current code or config." |
| Cleartext policy rejection | "This unencrypted address isn't on a permitted local network. Use HTTPS/WSS or a loopback, private-LAN, link-local, ULA, or Tailscale address." |
| Invalid URL | "Enter a valid absolute Gateway/API URL using the supported protocol." |
| Unsupported endpoint kind | "This config includes an endpoint type not supported yet. Use a Gateway and optional API endpoint." |
| Camera permission missing | "Camera access is off. Import or paste a config instead, or enable camera access in app settings." |

### Token entry (separate from the config)

On the review screen, enter the bearer token in the masked password field ("Enter bearer
token" — paste supported, visibility toggle, never announced by accessibility services):

- A non-empty token is required for **Save & test**. Leading/trailing whitespace is trimmed;
  embedded whitespace or control characters are rejected ("Enter a bearer token without spaces
  or line breaks.") and never echoed back in validation errors.
- The token is stored only in Android Keystore-backed storage — never in the config/QR data,
  preferences, files, logs, analytics, backups, or UI summaries. (API keys for the `api`
  endpoint are entered separately in Hub & Voice, §2, likewise Keystore-only.)
- If the endpoint rejects the token (HTTP/WebSocket auth rejection), the rejected value is
  deleted from the Keystore and you are returned to the token field to enter a current one:
  "This bearer token was not accepted. Enter a current token and try again."
- A saved cleartext endpoint carries the persistent **"Unencrypted (LAN/Tailscale)"** warning
  (§3) on the review screen and in Hub & Voice. Later endpoint edits (Customize → Hub & Voice)
  require explicit validation and save; a replacement token is committed to the Keystore only
  when you select Save & test. Disconnecting is a separate confirmed action.

## 6. Verifying with Test Connection

**Customize → Hub & Voice → Test Connection** probes each *configured and in-use* endpoint and
reports latency or the failure reason, with credentials redacted:

- Gateway WebSocket: opens the socket with the Bearer token (5 s connect/read timeout, 6 s
  overall) and reports `Gateway WS: OK (<ms>ms)`, `FAIL (HTTP <code> …)`, or `TIMEOUT`.
- OpenAI-compatible base: `GET <base>/v1/models` and reports `OK HTTP <code> (<ms>ms)` or the
  HTTP status.
- If nothing remote is configured (Offline Local), it reports that no endpoint is set rather
  than passing silently.

Run it after every change to URL, port, model, or token. A pass means the phone can reach the
endpoint and the key is accepted for that probe — it does not prove STT/agent/TTS succeed; follow
up with one spoken wake-word turn.

During first-run onboarding the same test runs from **Save & test**: "Gateway connected" is
shown only after the actual remote test succeeds — never on syntactic URL validity alone. An
unreachable endpoint leaves the config **Saved • Offline** (with Try again / Edit endpoint /
Continue in Offline mode); a typed offline exercise is labelled "Local test — Gateway still
offline" and never implies a remote round trip. If the token is rejected, it is deleted from the
Keystore and you are asked for a replacement (§5).

## 7. Troubleshooting

| Symptom | Likely cause | Fix |
|---|---|---|
| "…is not a LAN or Tailscale address; use https:// or wss://" | Hostname resolves to a public address (or a public+private mix); cleartext refused by design | Use `https://`/`wss://`, or a name/address inside the ranges in §3 |
| "Cannot resolve <host>; use https:// or wss://" | Cleartext hostname did not resolve on the phone | Check DNS/MagicDNS on the phone; or switch to TLS |
| Persistent "Unencrypted (LAN/Tailscale)" warning | A configured endpoint uses `http://`/`ws://` | Expected for LAN/Tailscale cleartext; switch to TLS to clear it |
| Test Connection: `Gateway WS: FAIL (HTTP 401/403 …)` | Gateway token missing or wrong; the client stops reconnecting on 401/403 | Re-enter the token in Hub & Voice; check it matches the server's per-device token |
| Test Connection: `Gateway WS: TIMEOUT` / `FAIL` with no HTTP code | Host/port unreachable: wrong port, host firewall, tailnet ACL, or Tailscale not up on the phone | `tailscale ping` from the phone's network context; open the port in the host firewall and ACL |
| `OpenAI API: FAIL HTTP 404` on `/v1/models` | Server has no `/v1/models` route, or base URL already includes a path the server doesn't serve | The app appends `/v1` unless the base already ends with `/v1` — trim the base to the server root, e.g. `https://<host>:<port>` |
| STT returns empty transcripts | Server ignores the multipart fields it doesn't recognize, or `model` name doesn't exist on it | Match model names to what the server advertises (`GET /v1/models`); keep `response_format=json` |
| Agent answers appear only after a pause, or streaming never starts | Server rejects SSE | Expected fallback: on HTTP 400/422/501 the app retries with `stream:false`; verify the non-streaming path with the `curl` example in §2 |
| TTS silent, on-device voice speaks instead | `/v1/audio/speech` failed and the app fell back to Android TTS by design | Check the TTS model/voice names against the server; check Test Connection output |
| Works on LAN, fails over Tailscale (or vice versa) | Endpoint bound to one interface only, or the name resolves differently per network | Bind the server to the tailnet address (or all interfaces behind the ACL) and use the MagicDNS name on both |
| Everything times out after wake word | Backend mode is `Offline Local`, or per-stage override points at an unconfigured stage | Set the mode and URLs in Hub & Voice; confirm the status pill shows the expected STT/LLM/TTS protocols |

See also [ARCHITECTURE.md](ARCHITECTURE.md) §6/§10 for the transport and security design, and
[GATEWAY_PROTOCOL.md](GATEWAY_PROTOCOL.md) for the Gateway wire format.
