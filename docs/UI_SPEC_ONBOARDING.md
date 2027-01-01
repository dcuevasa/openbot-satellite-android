# Reboot Assistant — First-Run Onboarding & Pairing UX

## Scope and presentation

Milestone 6 onboarding for a landscape-first Android 10+ appliance, implemented with classic Android Views and `Canvas` (no Compose). Keep the OLED-black Reboot Assistant visual language, readable floating panels, and low-luminance accents from the hub. Lock onboarding to `sensorLandscape`; lay out around system bars and `DisplayCutout` insets, never behind a camera hole. Use a two-column frame on wide displays: a 28% step rail and 72% active panel, with 24 dp minimum safe padding, 16 dp panel gutters, and a 48 dp minimum touch target. On narrow landscape displays, collapse the rail to a compact progress header. All form content remains vertically scrollable within the safe area.

The flow is linear with Back/Continue and a persistent “Exit setup” action. Save progress after each completed step, but never display credentials in summaries. The five-tap top-left M1 admin/kiosk escape remains unchanged.

## First-run screens

### 1. Welcome & microphone

**Title:** “Make this phone your Reboot Assistant”
**Body:** “Reboot Assistant listens on-device for your wake phrase. After wake, your request may be sent to the endpoint you choose.”
**Actions:** “Allow microphone” and “Continue without microphone”.

Show a short rationale before invoking Android’s microphone runtime permission. If denied, continue with voice wake disabled and explain that it can be enabled in Hub & Voice settings. A permanent denial offers “Open app settings” and “Continue without microphone”; do not loop permission prompts.

### 2. Wake phrase

**Title:** “Choose a wake phrase”
**Body:** “You can change this later in Hub & Voice.”
**Choices:** “Okay Nabu” (default) and “Hey Jarvis”; each is a large selectable card with a selected state and accessible radio semantics. Store the selected bundled model ID, not a free-form phrase. If microphone access was declined, retain the choice but label it “Ready when microphone access is enabled.”

### 3. Pair an endpoint

**Title:** “Connect your Gateway”
**Body:** “Scan a setup QR or import/paste a Reboot Assistant config. You’ll enter the bearer token separately.”
**Actions:** “Scan QR code”, “Import config file”, “Paste config”, and “Enter bearer token” on the subsequent review form. Show a short privacy note: “The setup QR/config contains endpoint addresses only—not your bearer token.”

- **Scan QR:** explain camera use, then request camera permission only after “Scan QR code”. CameraX preview has a centered scan frame, torch toggle, and “Import config instead”. Decode with ZXing core. On a permission denial, keep import/paste available; a denied camera must not block setup.
- **Import config file:** use Android’s system document picker for `.rebootconfig` or `.json`; never request broad storage permission.
- **Paste config:** offer a multiline paste field for the same JSON format. “Read config” parses it; never auto-connect on scan, import, or paste.
- Successful parse opens review. Show endpoint role, normalized URL, and its security status; allow replacing/importing the config again. Token entry is a separate masked password field with paste support, a visibility toggle, and no clipboard-read automation.

**Review actions:** "I trust this address" (required before the token field appears), then "Save & test"; "Replace config" and "Back". The token is held in memory until the Gateway accepts it, and only then written to Android Keystore-backed storage (see Security requirements). A saved cleartext endpoint must carry the persistent warning "Unencrypted (LAN/Tailscale)" on this screen and the Hub & Voice connection status.

### 4. Test connection

**Title:** “Test Reboot Assistant”
**Primary action:** “Run connection test”.
With microphone permission, offer “Speak a test” and display “Say: ‘Confirm Reboot Assistant is connected.’” Otherwise offer “Type a test” with the same phrase in a text field. Show progress as “Connecting…”, then one of:

- **Connected:** “Gateway connected. Your endpoint is ready.”
- **Offline/unreachable:** “Reboot Assistant couldn’t reach this endpoint. Check the address and network. The candidate token and proposed settings were discarded; any previous pairing remains unchanged.” Return to the review screen with retry and edit actions.
- **Authentication rejected:** “This bearer token was not accepted. Enter a current token and try again.” Return to the masked token field; discard the candidate without changing any saved pairing or credentials.
- **Offline-mode typed exercise:** accept typed input and show the local `OFFLINE_DEGRADED` result only. Label it "Local test - Gateway still offline"; never imply that the endpoint connected or that a remote round trip succeeded. Preserve existing settings and credentials when the candidate endpoint is unreachable.

Never show a success state based only on syntactic URL validation. Do not claim a spoken round trip when no Gateway is available.

### 5. Optional HOME takeover

**Title:** “Use Reboot Assistant as the home screen?”
**Body:** “Optional. You can keep your current launcher and change this later.”
**Actions:** “Set Reboot Assistant as home app” and “Not now”. Invoke the Android `ROLE_HOME` chooser; never silently take over HOME or enable device-owner/LockTask mode. Return to this screen if the user cancels the system chooser.

### 6. Done

**Title:** “Reboot Assistant is ready”
Show wake phrase and microphone status, plus Gateway state (“Connected”, “Saved • Offline”, or “Not paired”) and cleartext warning when applicable. **Action:** “Open Reboot Assistant”. Link “Hub & Voice settings” for later changes.

## Re-entry and editing

Expose “Gateway connection”, “Wake phrase”, and “Microphone” under **Customize → Hub & Voice** and from the hub’s connection/status card. Re-entry opens the relevant screen without replaying onboarding. Editing an endpoint requires URL validation and an explicit save; replacement token and settings are committed only after the Gateway authenticates the candidate. Unreachable or rejected candidates never overwrite or delete the previous pairing. “Disconnect” is a separate, clearly labeled action that requires confirmation; never clear a working connection merely by opening or backing out of the editor.

## Import format and validation

Use one compact UTF-8 JSON format for QR payloads and config files:

```json
{
  "format": "reboot.assistant.pair",
  "version": 1,
  "name": "Home Gateway",
  "expiresAt": "2027-01-01T00:00:00Z",
  "endpoints": [
    { "kind": "gateway", "url": "wss://assistant.example.ts.net/ws/satellite" },
    { "kind": "api", "url": "https://assistant.example.ts.net" }
  ]
}
```

`format`, integer `version`, and `endpoints` are required; `name` and ISO-8601 UTC `expiresAt` are optional. `gateway` is required exactly once; `api` is optional and may appear at most once. Endpoint kinds outside this set are unsupported in M6. A config file uses this same JSON, named `.rebootconfig` or `.json`; QR encodes the JSON directly. Neither format accepts or carries a token. Reject embedded credential fields (including `token`, `bearerToken`, `authorization`, or URL user-info) rather than silently importing them. Do not support pairing codes or exchange flows in M6.

Validate before saving or connecting:

1. Accept UTF-8 JSON only; cap QR input at 8 KiB and config input at 64 KiB. Require the exact format marker and version `1`; reject malformed JSON, missing fields, duplicate endpoint kinds, extra endpoints, invalid timestamps, and expired `expiresAt` with distinct errors. Do not treat a missing expiry as expired.
2. Require one to two endpoints. `gateway` accepts `ws://` or `wss://`; `api` accepts `http://` or `https://`. Require a valid absolute hierarchical URL with host and valid port; reject query strings (neither contract uses one), fragments, user-info, backslashes, unsupported schemes and whitespace/control characters. Store the canonical form (ASCII or punycode host, default port removed). Typed Hub & Voice endpoints use the same rule.
3. Run `CleartextPolicy.errorFor()` off the main thread for every `http://` or `ws://` URL. Cleartext is allowed only if resolution succeeds and **every** resolved address is loopback, RFC1918, link-local, IPv6 ULA, or 100.64.0.0/10. Reject unresolved, mixed local/public, or public cleartext targets with the policy’s actionable “use HTTPS/WSS” reason. Accept HTTPS/WSS without this local-address restriction.
4. Recheck cleartext resolution at connection time and on redirects; DNS change or a redirect to a disallowed address must block the request. Accepted cleartext remains visibly warned as “Unencrypted (LAN/Tailscale)”.
5. Require a non-empty bearer token for "Save & test"; trim pasted outer whitespace, reject embedded whitespace/control characters, cap at 4096 characters and never echo it in validation errors. Store only in Keystore-backed storage, and only after a protocol-level `auth.ok`. On unreachable or HTTP/WebSocket auth rejection, discard the candidate and preserve the previous settings and credentials.
6. Make endpoint and token validation errors inline, associated with their fields, and retain non-secret form input after correction. Do not log raw QR/config contents, endpoint query secrets, or token values.

## Error copy

| Condition | Message and recovery |
|---|---|
| Bad/unsupported QR contents | “This isn’t a valid Reboot Assistant setup code. Scan another code or import a config file.” |
| Unsupported schema version | “This setup code uses an unsupported version. Ask for a version 1 Reboot Assistant config.” |
| Expired QR/config | “This setup code has expired. Ask for a current code or config.” |
| Cleartext policy rejection | “This unencrypted address isn’t on a permitted local network. Use HTTPS/WSS or a loopback, private-LAN, link-local, ULA, or Tailscale address.” |
| Invalid URL | “Enter a valid absolute Gateway/API URL using the supported protocol.” |
| Invalid token | “Enter a bearer token without spaces or line breaks.” |
| Missing camera permission | “Camera access is off. Import or paste a config instead, or enable camera access in app settings.” |
| Endpoint unreachable | “Reboot Assistant couldn’t reach this endpoint. Check the address and network. The candidate token and proposed settings were discarded; previous settings are unchanged.” |
| Token rejected | “This bearer token was not accepted. Enter a current token and try again.” |
| Unsupported config endpoint kind | “This config includes an endpoint type not supported yet. Use a Gateway and optional API endpoint.” |

## Accessibility

Use the system font scale, clear heading hierarchy, high-contrast text, and concise persistent labels in addition to color/status icons. Make all actions at least 48×48 dp with visible focus and TalkBack order matching the step flow. Announce step changes, scan results, validation errors, connection progress, and terminal status through accessible live regions; avoid announcing every camera frame. Give wake-word cards radio-group semantics and scanner controls explicit labels. Keep focus in the form after validation errors and move it to the error summary after import failure. Mark the token input as password content, suppress its value from spoken feedback, and ensure show/hide state has an accessible label. Respect system font/display scaling without clipping the primary actions.

## Acceptance and test cases

- First launch follows mic permission → wake phrase → pairing → connection test → optional HOME choice → done; Back/Exit and process recreation preserve completed non-secret selections.
- Okay Nabu is the default; Hey Jarvis is selectable. Denying mic permission still permits config import, token entry, and typed offline testing; voice wake remains visibly disabled.
- A valid version 1 QR and equivalent file/pasted JSON produce the same review screen; scanning/import never connects automatically and no token is included in or read from the payload.
- Malformed JSON, wrong format/version, expired timestamp, unsupported kind, duplicate/missing gateway, over-limit payload, credentials in JSON, and invalid URL each fail safely with the corresponding recovery path.
- Cleartext accepts loopback and permitted local address classes; rejects public, unresolved, or mixed DNS answers. HTTPS/WSS remains acceptable. Revalidation blocks a DNS change or redirect that violates policy; accepted cleartext warning persists in Hub & Voice.
- Missing/denied camera permission exposes import/paste alternatives without repeated prompts or a storage permission request.
- Empty, whitespace-containing, and auth-rejected candidates are rejected without logging or display. Only a token accepted by `auth.ok` is newly stored; a failed candidate never deletes or overwrites the previous pairing. Reopening/recreating the UI never reveals the token.
- A reachable test produces “Gateway connected” only after the actual remote test succeeds. An unreachable candidate does not save endpoint settings; typed fallback reports `OFFLINE_DEGRADED` and never a remote success.
- HOME takeover is optional and uses the system role chooser; cancel and “Not now” retain the existing launcher.
- TalkBack can complete every flow, identify inline errors and cleartext warnings, and enter a token without its value being spoken; focus, large text, display cutout, and narrow landscape layout remain usable.

## Security requirements

Added from the Security Reviewer's design review of this document. Where earlier text differs, this section applies.

1. **Imported config is untrusted, not authenticated pairing.** Review shows the canonical origin and ASCII/punycode host prominently, separate from the unverified friendly name, and requires "I trust this address" before token entry. Nothing is labelled "paired" or "verified". "Connected" appears only after the Gateway answers `auth.ok` to `hello`. Nothing connects automatically.
2. **Two-phase token/settings commit.** The candidate token and proposed settings stay transient until the Gateway accepts the token. Unreachable or rejected: discard the candidate and preserve the previous pairing, settings, and credentials. A stored token or API key never follows an endpoint to a different origin, the Gateway token is never copied into an API-key slot, and disconnect removes matching legacy copies before clearing the Gateway slot.
3. **`expiresAt`** is an unsigned claim by the source about freshness, parsed strictly as a UTC instant. It gives no replay protection. Recheck it before every probe and commit. When absent, show "No expiry - verify source".
4. **Parser.** 8 KiB QR and 64 KiB file/paste caps, reading at most cap+1 bytes; strict UTF-8; nesting depth at most 8; unknown fields and duplicate keys rejected at every level; 1-2 endpoints; name at most 128 and URL at most 2048 characters; credential-like keys rejected anywhere; control and bidirectional characters rejected in names; imported text rendered as plain text.
5. **URL rule:** see validation rule 2.
6. **Network policy at every sink.** `CleartextPolicy` off the main thread before saving and before the test; the guarded client at connect time (local-only DNS, literal and peer checks, no proxy for cleartext). The authenticated test follows no redirects and never downgrades TLS.
7. **No secondary token copies:** never in saved state, preferences, files, backups, logs, exceptions, notifications or masked previews. The token field disables view state, Autofill, content capture, suggestions and keyboard learning, reports only "Token entered" or "Token empty" to accessibility, and is cleared/remasked on focus loss, pause, Back, and completion. Disable lock-screen display and use `FLAG_SECURE` while the sensitive review/token screen is on screen.
8. **Clipboard:** no listeners, previews or background reads. Paste is a user action in the field; the app neither logs paste failures nor clears the clipboard.
9. **Ingress.** In-app CameraX/ZXing scanner only, QR format only, one keep-latest analyzer, first result only, then the camera and torch are released; frames are never saved; camera permission is asked only after the scan action and the camera stops on pause or focus loss. Validate the original QR byte segments as strict UTF-8 before conversion to text. Files come from `ACTION_OPEN_DOCUMENT` with `CATEGORY_OPENABLE`, `content://` only, read once on cancellable IO with a cap+1 read and no persisted permission. Read failures are surfaced to the user. No unsolicited `VIEW`, `SEND`, or external pairing-URI intent is accepted.
10. **Adversarial tests** cover the limits above, DNS and redirect attacks, token handling across background and recreation, and accessibility disclosure.
