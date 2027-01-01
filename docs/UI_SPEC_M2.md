# Milestone 2 UI/UX Specification — Modular OLED-First Ambient UI (`Reboot Assistant`)

> **Status:** Implementation-Ready Specification (Milestone 2 — `:feature:ambient-ui` + `:app` host integration)  
> **Target Stack:** Classic Android Views + Hardware `Canvas` on Platform `Activity` (`minSdk 29`, `compileSdk 37` — zero Jetpack Compose, WebView, or Flutter runtime)  
> **Core Contracts:** `ai.openbot.satellite.core.contracts` (`AmbientWidgetKind`, `WidgetSlotConfig`, `AmbientWidgetController`, `AssistantSessionState`, `DisplayPanelType`, `PerformanceTier`, `VisualTuningConfig`)  
> **Safety Invariants:** `idleFrameRateHz == 0` event-driven idle rendering, OLED burn-in mitigation, `PowerManager` thermal tier step-down compatibility, and Milestone 1 5-tap top-left admin escape hatch preservation.

---

## 1. Design Direction & Experience Principles

Reboot Assistant turns a repurposed plugged-in Android phone into a dedicated **landscape tabletop/desk home-assistant hub**. The interface balances across-room legibility (`1–2 m`), tactile spatial motion when touched or woken, and strict `0 Hz` low-luminance OLED discipline at rest:

1. **Spatial Floating Carousel (Modernized Horizontal Deck):**  
   Widgets live as elevated floating cards gliding horizontally across deep space—inspired by the tactile spatial focus and horizontal card flow of classic console blade/carousel interfaces, reimagined with **razor-sharp contemporary dark-glass precision** (zero retro neon greens, zero glossy plastic bevels, zero 2000s skeuomorphism).
2. **Rich OLED Contrast Without Empty Void:**  
   The outer canvas is true pixels-off `#000000` so camera punch-holes, notches, and screen bezels disappear completely. Floating cards sit on subtle dark-obsidian elevated surfaces (`#0A0D12`–`#121722`) framed by `1 dp` directional specular hairlines and restrained curated accent light—feeling alive and dimensional without grey washout or high Average Picture Level (APL).
3. **Zero-Hz Rest, Fluid Wake:**  
   At rest (`IDLE` / `OFFLINE_DEGRADED`), no animation loop runs (`0 fps`). Every redraw is triggered by a discrete event (minute tick, widget feed update, burn-in drift step, or touch). When touched or voice-activated, `Choreographer`-paced animations engage smoothly at the active tier budget (`15` / `30` / `60 fps`) and detach completely the instant the settle transition finishes.

---

## 2. Landscape Layout Anatomy, Proportions & `DisplayCutout` Safe Zones

### 2.1 Orientation & Viewport Targets
- **Manifest / Activity Orientation:** Lock `MainActivity` to `android:screenOrientation="sensorLandscape"` so the hub operates exclusively in landscape while allowing 180° flip to accommodate charging cables exiting from either side of a desk stand.
- **Target Viewport Matrix:**

| Device Class | Typical Resolution | Aspect Ratio | Logical Viewport (`dp`) | Layout Behavior |
|---|---|---|---|---|
| **Modern Tall OLED** *(Primary)* | `2400 × 1080` | `20:9` | `~873 × 393 dp` – `914 × 411 dp` | Centered hero card + generous left/right peeking neighbor cards (`~22%` peek each side). |
| **Mid-Gen Wide OLED** | `2160 × 1080` – `2280 × 1080` | `18:9` – `19:9` | `~720 × 360 dp` – `800 × 380 dp` | Centered hero card + clear left/right neighbor peek (`~15%` each side). |
| **Classic 16:9 OLED / Emulator** | `1920 × 1080` / `1280 × 720` | `16:9` | `640 × 360 dp` | Card height clamps dynamically to `64%` of viewport height; neighbor cards still peek cleanly past safe margins. |

### 2.2 `DisplayCutout` & Edge-to-Edge Safe Margins
- **Window Configuration:** Keep `Color.BLACK` (`#000000`) full-bleed edge-to-edge (`LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS` on API 30+, `LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES` on API 29) with immersive sticky hidden system bars.
- **Safe Inset Formula (with Burn-In Drift Reserve):**  
  Reserve `maxDriftPx = 8 dp` (covering `TIER_2_HIGH_CRAFT` `8 px` Lissajous amplitude + macro quadrant bias) inside cutout margins so shifted elements never collide with a punch-hole camera or curved OLED corner:
  - `safeLeft   = max(20dp, cutout.safeInsetLeft + 12dp) + driftReservePx`
  - `safeRight  = max(20dp, cutout.safeInsetRight + 12dp) + driftReservePx`
  - `safeTop    = max(12dp, cutout.safeInsetTop + 6dp) + driftReservePx`
  - `safeBottom = max(12dp, cutout.safeInsetBottom + 6dp) + driftReservePx`
- **Full-Bleed Carousel Clipping Rule:**  
  Apply `safeLeft` / `safeRight` to the **Top Status Rail**, **Bottom Pagination/Horizon Stage**, and **card snap-center calculations**, NOT as a hard clipping rectangle on the carousel `ViewGroup` (`clipToPadding = false`). Neighboring cards glide smoothly all the way to the physical left/right screen edges before fading into `#000000`, avoiding an abrupt vertical cutoff line next to the camera cutout.

### 2.3 Three-Band Vertical Spatial Anatomy

```
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ [5-Tap Escape 120×120dp]                                                                 │
│  ● Orbit • "Okay Nabu"            [Offline/Alert Pill]        [◈ Simulate]  [⚙ Customize]│ ← Band 1: Top Ambient Rail (36 dp)
│                                                                                          │
│  ┌──────────────┐        ╔══════════════════════════════════════╗        ┌──────────────┐│
│  │              │        ║  WEDNESDAY, DEC 30            ALARM  ║        │  WEATHER     ││
│  │  DEVICE      │        ║                                      ║        │              ││
│  │  HEALTH      │        ║         15:31                        ║        │    22°       ││ ← Band 2: Spatial Floating
│  │  AC • 80%    │        ║                                      ║        │  Partly      ││   Carousel Stage
│  │  31.2°C      │        ║  Next: Team Sync in 29m              ║        │  Cloudy      ││   (64%–70% viewport H,
│  └──────────────┘        ╚══════════════════════════════════════╝        └──────────────┘│    228–264 dp cards)
│   scale 0.88, α 0.62            Focused Hero (scale 1.00, α 1.00)         scale 0.88     │
│                                    ─── subtle accent aura ───                            │
│                                                                                          │
│                                      •  ━━━  •  •  •                                     │ ← Band 3: Deck Pagination &
└──────────────────────────────────────────────────────────────────────────────────────────┘   Active Horizon Stage (36 dp)
```

| Band | Height / Placement | Contents & Purpose |
|---|---|---|
| **Band 1 — Top Ambient Rail** | `36 dp` below `safeTop` | Left: subtle status dot (`6 dp`) + active wake phrase hint (`"Okay Nabu"` or `"Hey Jarvis"`) + mute/offline pill when applicable. Right: low-luminance `[◈ Simulate]` pill (M2 demo toggle) and `[⚙]` Customize Sheet button (`48 × 36 dp` min touch targets). |
| **Band 2 — Spatial Floating Carousel** | `flex` center (`cardHeight = clamp(0.65 * viewportH, 216dp, 268dp)`) | Horizontally scrollable floating widget cards centered vertically. Focused card sits at `translationY = 0 dp`; off-center cards settle `+8 dp` lower at `0.88×` scale. |
| **Band 3 — Pagination & Active Stage** | `34 dp` above `safeBottom` (expands to `148 dp` overlay when active) | Idle: constant-width deck indicator (`OrbitPaginationIndicatorView`) with tier-scaled scroll motion (`Minimal Snap` on Tier 0, elastic `Liquid Worm` on Tier 1, glowing `Plasma Flare` with specular core shift, magnetic dot wave, wake droplets, and `220 ms` snap-arrival ring flare on Tier 2; tap/scrub to navigate; strict `0 Hz` cutoff at rest). Active: elevates into the audio-reactive **Orbit Horizon** overlay. |
| **Overlay Z-Top — M1 Safety Hotspot** | `120 × 120 dp`, `Gravity.TOP \| Gravity.START` | Transparent `AdminEscapeHatch` hotspot preserved at root `FrameLayout` top Z-order (`5 taps within 2.5 s` → PIN prompt / Admin Controls). |

### 2.4 Milestone 1 Onboarding Integration in Landscape
When M1 prerequisites are incomplete (`!hasRecordAudioPermission || !isKioskArmed || isMaintenancePaused`), do **not** fall back to a tall portrait stack of buttons that overflows a `360 dp` landscape screen. Instead, prepend a temporary **`SETUP_READINESS` leading card** at index `0` of the carousel containing compact horizontal action pills (`Grant Mic`, `Set Home Role`, `Arm 24/7 Kiosk`, `Battery Guide`, `Admin`). Once armed with mic permission granted, this card automatically hides, leaving the clean ambient deck.

---

## 3. Color Tokens, Surface Hierarchy, Hairline/Glow Recipe & Typography

### 3.1 Color & Surface Tokens

| Token | Hex / Value | Role & OLED Discipline |
|---|---|---|
| `canvas.trueBlack` | `#000000` | Outer window, root background, and inter-card void (`100%` OLED subpixels off). |
| `canvas.lcdFloor` | `#05070C` | Root background when `DisplayPanelType.LCD` is selected (paired with `lcdIdleBacklightFloor`). |
| `surface.card.unfocused` | `#0A0D13` (`92%` alpha) | Resting off-center carousel cards (deep obsidian, ~4% luminance). |
| `surface.card.focusedTop` | `#121722` | Top stop of vertical linear gradient on the centered hero card. |
| `surface.card.focusedBottom` | `#0B0E15` | Bottom stop of vertical linear gradient on the centered hero card. |
| `surface.chip` | `#171E2C` | Inner metric pills, interactive secondary buttons, and timer chips. |
| `surface.drawer` | `#0D121B` (`96%` alpha) | Slide-over Customization Sheet surface. |
| `scrim.modal` | `#AD000000` | Backdrop dim behind Active Assistant Stage (`68%` black) or Customization Sheet. |
| `border.hairline.focusedTop` | `#3DFFFFFF` + `25%` accent | Top-edge `1 dp` specular catch on the focused card. |
| `border.hairline.focusedBase` | `#14FFFFFF` | Bottom/side stop of focused card `1 dp` border gradient. |
| `border.hairline.unfocused` | `#14FFFFFF` | Crisp `1 px` solid outline on unfocused cards so card edges never vanish into `#000000`. |
| `text.heroIdle` | `#E6EDF3` | Desaturated cool white for idle hero numerals/titles (avoids harsh `#FFFFFF` OLED wear). |
| `text.activePeak` | `#F8FAFC` | Crisp peak white reserved exclusively for active voice transcripts and responses. |
| `text.primary` | `#D5DFEC` | Card primary copy, temperatures, agenda titles. |
| `text.secondary` | `#8B95A5` | Subtitles, units, secondary telemetry, unfocused card text. |
| `text.muted` | `#5E6878` | Eyebrow labels, timestamps, idle status rail hints. |

### 3.2 Curated Accent Presets & Semantic Status Colors
Users can select one of five modern low-glare accent themes (persisted in preferences; strictly avoiding retro console neon lime):

| Preset ID | Display Name | Primary Accent (`accent.primary`) | Core Glow (`accent.glow`) | Subtle Tint (`accent.surfaceTint`, `12%` alpha) |
|---|---|---|---|---|
| `orbit_cyan` *(Default)* | **Orbit Cyan** | `#38BDF8` | `#0EA5E9` | `#1F38BDF8` |
| `ultraviolet_iris` | **Ultraviolet Iris** | `#818CF8` | `#6366F1` | `#1F818CF8` |
| `emerald_pulse` | **Emerald Pulse** | `#34D399` | `#10B981` | `#1F34D399` |
| `amber_horizon` | **Amber Horizon** *(Night-friendly)* | `#F59E0B` | `#D97706` | `#1FF59E0B` |
| `coral_signal` | **Coral Signal** | `#FB7185` | `#F43F5E` | `#1FFB7185` |

**Semantic State Overrides:**
- `state.listening`: Active preset `accent.primary` (default `#38BDF8`)
- `state.thinking`: `#A78BFA` (violet harmonic pulse)
- `state.speaking` / `state.announcing`: `#34D399` (calm emerald voice envelope)
- `state.warning` (`BATTERY_TEMP_WARN_40C`, `THERMAL_THROTTLE_ACTIVE`, `OFFLINE_DEGRADED`): `#FBBF24`
- `state.critical` (`AC_POWER_LOST`, `BATTERY_TEMP_CRITICAL_45C`, Mic Muted, Turn Error): `#F87171`

### 3.3 Card Geometry, Hairline & Glow Recipe (Classic `Canvas` Implementation)
- **Corner Radius:** `24 dp` outer cards; `12 dp` inner metric chips; `999 dp` capsule pills.
- **Zero-Compose Custom `Drawable` / `Canvas` Recipe (`OrbitCardDrawable`):**
  1. **Surface Fill:** Draw `RoundRect(radius = 24dp)` using cached vertical `LinearGradient(focusedTop, focusedBottom)` when focused (`focusFraction > 0.5f`), blending toward solid `surface.card.unfocused` as `focusFraction -> 0f`.
  2. **Top Specular Bar (All Tiers — Zero Blur Cost):** On the focused card, draw a centered `1.5 dp` horizontal specular highlight segment across the top border (`width = 42%` of card width, horizontal `LinearGradient` `transparent -> accent.primary (65% alpha) -> transparent`). This gives crisp modern lighting even on `TIER_0` and `TIER_1` where blur shaders are disabled.
  3. **Directional Hairline Stroke:** `1 dp` (`max(1f, density * 0.85f)` px) `Paint.Style.STROKE` with diagonal `LinearGradient` from top-left (`border.hairline.focusedTop`) to bottom-right (`border.hairline.focusedBase`).
  4. **Tier-2 Ambient Under-Glow (`VisualTuningConfig.enableGlowAndParticles == true` only):** Draw a soft `RadialGradient` oval (`width = 75%` cardW, `height = 28 dp`, `accent.glow` at `14%` peak alpha -> `#00000000`) centered directly beneath the focused card's bottom edge (enhanced with `RenderEffect.createBlurEffect` on API 31+ if hardware-accelerated, or pure precomputed `RadialGradient` shader on API 29–30 with zero extra offscreen passes). On `TIER_0` and `TIER_1`, skip step 4 completely.

### 3.4 Typography Scale (`1–2 m` Viewing Distance)
All numeric displays **must** set `paint.fontFeatureSettings = "tnum"` (tabular numerals) so minute ticks, countdown timers, and temperatures never shift horizontal glyph width.

| Style Role | Size (`sp`) | Line Height | Typeface / Weight | Tracking | Color Token | Usage |
|---|---:|---:|---|---|---|
| `display.clockHero` | `82 sp` (`72 sp` on `360 dp` H) | `86 sp` | `sans-serif-light` (`300`) | `-0.02 em` | `text.heroIdle` | Primary `HH:mm` clock digits (static colon at rest). |
| `display.metric` | `50 sp` | `54 sp` | `sans-serif-light` (`300`) | `-0.01 em` | `text.heroIdle` | Current temperature (`22°`), active timer countdown (`04:15`). |
| `title.card` | `20 sp` | `26 sp` | `sans-serif-medium` (`500`) | `0.00 em` | `text.primary` | Assistant response text, primary agenda event title, active transcript. |
| `body.secondary` | `15 sp` | `20 sp` | `sans-serif` (`400`) | `+0.01 em` | `text.secondary` | User prompt quote, secondary forecast row, telemetry rows. |
| `label.eyebrow` | `11.5 sp` | `14 sp` | `sans-serif-medium` (`600`, ALL CAPS) | `+0.10 em` | `text.muted` | Card header label (`WEATHER`, `LAST ANSWER`, `SYSTEM HEALTH`). |
| `label.pill` | `12.5 sp` | `16 sp` | `sans-serif-medium` (`500`) | `+0.02 em` | `text.primary` | Status chips, demo triggers, quick-control buttons. |

---

## 4. Horizontal Floating-Card Carousel & Per-Widget Layouts

### 4.1 Spatial Carousel Physics & Focus Transforms (`OrbitCarouselView`)
Implement in `:feature:ambient-ui` using a lean custom `ViewGroup` backed by `OverScroller` + `VelocityTracker` (zero external RecyclerView/ViewPager2 dependency required):

- **Card Width Mapping from `WidgetSlotConfig.columnSpan` (`1..4`):**
  - `columnSpan = 1` (Compact Utility): `cardWidth = clamp(0.27 * viewportW, 200dp, 240dp)`
  - `columnSpan = 2` (Standard Module): `cardWidth = clamp(0.38 * viewportW, 276dp, 340dp)`
  - `columnSpan = 3` (Wide Hero Module): `cardWidth = clamp(0.48 * viewportW, 332dp, 420dp)`
  - `columnSpan = 4` (Panoramic Module): `cardWidth = clamp(0.60 * viewportW, 400dp, 520dp)`
  - Inter-card spacing: `cardGap = 20 dp`.
- **Continuous Normalized Focus Transform:**  
  For each visible card `i`, compute normalized distance from viewport center `d = (cardCenterX - viewportCenterX) / snapPitch`, and `t = min(1f, abs(d))`:
  - **Focus Scale:** `scaleX = scaleY = lerp(1.00f, 0.88f, t)` (cards beyond `abs(d) > 1` clamp smoothly toward `0.84f`).
  - **Spatial Vertical Settle:** `translationY = lerp(0f, 8dp, t)` (the centered hero card floats slightly higher; flanking cards settle `8 dp` lower).
  - **Luminance / Alpha Falloff:** `alpha = lerp(1.00f, 0.60f, t)` (`0.38f` in Night Dim mode).
  - **Tier-2 Subtle Perspective (`TIER_2_HIGH_CRAFT` only):** `rotationY = clamp(-d * 4.5f, -6f, 6f)` with `cameraDistance = 14f * width * resources.displayMetrics.density`. Keep `rotationY = 0f` on `TIER_0` and `TIER_1` to avoid 3D layer rasterization overhead.
- **Snap, Tap & Idle Discipline:**
  - Touch release computes target card index from fling velocity (`|vX| > 650 dp/s` advances `±1..2` cards; otherwise snaps to nearest card center) using `OverScroller` / cubic-out settle (`240 ms`).
  - Tapping an unfocused peeking card smoothly scrolls that card into the center hero focus instead of firing accidental inner buttons; inner buttons activate only when a card is already focused (`abs(d) < 0.15f`).
  - **Touch Coexistence with M1 Escape Hatch:** Do not intercept `ACTION_DOWN` inside `(x < 120dp && y < 120dp)` unless horizontal movement exceeds `touchSlop`, guaranteeing 5-tap admin access always works on the first try.
  - **0 Hz Settle Cutoff:** Drive scroll interpolation only while `isDragging || !scroller.isFinished`. Once `scroller.computeScrollOffset()` returns `false`, perform one final snapped layout pass and stop requesting animation frames (`0 Hz`).

### 4.2 Modular Widget Card Specifications
All cards share a consistent internal padding (`20 dp` horizontal, `18 dp` vertical) and a `16 dp` top header row (`[Eyebrow Label]` left, `[Status/Meta Badge]` right).

#### 1. Clock & Date (`AmbientWidgetKind.CLOCK` — Default `columnSpan = 3`, Default Index `0`)
- **Header:** `ORBIT` (or configured room name from `configJson.roomLabel`, e.g., `DESK HUB`) on left; `WED • DEC 30` pill on right.
- **Center Hero:** Large tabular `15:31` (`82 sp`, `text.heroIdle`; optional `12h` `3:31` + muted `18 sp` `PM` suffix via `configJson.use24Hour`). Colon `:` is **static** at rest (never blinks at 1 Hz).
- **Footer Strip:** Next upcoming reminder/timer summary (`"◷ No active timers"` or `"◷ Timer • 04:12 remaining"` in `accent.primary`) + active wake-word status indicator.
- **Style Variants (`configJson.clockStyle`):** `"typographic"` (default large digits), `"split_minimal"` (giant hours in `text.heroIdle`, minutes in `accent.primary`), `"precision_arc"` (subtle `2 dp` 24-hour progress arc behind digits, updated once per minute).

#### 2. Weather & Forecast (`AmbientWidgetKind.WEATHER` — Default `columnSpan = 2`)
- **Header:** `WEATHER` left; freshness/location pill (`"Bogotá"` or `"Cached • 18m"` in `state.warning` when `OFFLINE_DEGRADED`) right.
- **Primary Row:** `50 sp` current temperature (`22°`) left + `1.75 dp` stroked geometric vector weather glyph & condition label (`"Partly Cloudy"`, `"H: 24°  L: 13°"`) right.
- **Bottom Mini-Strip:** 3 equal columns separated by `#12FFFFFF` hairlines showing upcoming intervals (`18:00 • 19°`, `21:00 • 16°`, `00:00 • 14°`).
- **M2 Standalone Fallback:** Before M4 Gateway `widget.push` connects, displays clean `"Awaiting Gateway Feed"` state—or realistic preview data when Demo Mode is active.

#### 3. Last Assistant Answer / Transcript (`AmbientWidgetKind.LAST_ANSWER` — Default `columnSpan = 3`)
- **Header:** `LAST ANSWER` left; routing badge + relative age (`"Gateway • 2m ago"` or `"Local"` in `surface.chip`) right.
- **Prompt Context:** Single-line quoted user utterance in `14 sp` `text.secondary` (`“What’s on my afternoon schedule?”`), ellipsized cleanly.
- **Answer Body:** High-contrast `20 sp` `text.primary` up to 4 lines (`maxLines = 4`, `ellipsize = END`) for comfortable `1.5–2 m` reading.
- **Auto-Focus & TTL Rule:** Automatically scrolls to center focus when a turn completes; after `configJson.ttlSec` (default `90 s`), dims back to standard idle luminance and optionally glides back to `CLOCK` (`configJson.autoReturnToClock = true`, single `280 ms` transition, then `0 Hz`). Empty state: `"Say “Okay Nabu” or tap Simulate to test a turn."`

#### 4. Timers & Agenda (`AmbientWidgetKind.CALENDAR` — Default `columnSpan = 2`)
- **Header:** `TIMERS & AGENDA` left; active count badge right.
- **Top Zone (Local Timer):**
  - When a local timer is running: `36 sp` tabular countdown + `3 dp` horizontal progress track + compact `[+1m]` `[Pause/Cancel]` pills. *(Refresh policy: updates `1 Hz` via `Handler.postDelayed(1000)` **only** while an active countdown is visible; reverts immediately to `0 Hz` when paused/expired).*
  - When no timer is running: quick-start 1-tap preset chips (`[5m]`, `[10m]`, `[25m Focus]`).
- **Bottom Zone (Upcoming Agenda):** Up to 2 compact event rows (`[Accent 2dp vertical bar]  16:00  Architecture Review  (in 29m)`).

#### 5. Device Health, Power & Thermal (`AmbientWidgetKind.DEVICE_HEALTH` — Default `columnSpan = 2`)
- **Header:** `APPLIANCE HEALTH` left; live thermal badge (`NOMINAL` `#34D399` / `MODERATE` `#FBBF24` / `CRITICAL` `#F87171`) right.
- **2×2 Telemetry Grid (fed directly by M1 `ThermalMitigationDecision`):**
  1. **Power:** `AC Plugged` (or coral `UNPLUGGED !` alert) + Battery `%` (`80%`).
  2. **Battery Temp:** Tabular `31.4°C` (warns amber `≥ 40.0°C`, coral `≥ 45.0°C`).
  3. **Visual Tier:** `Tier 1 (30 fps)` (shows `Tier 2 → Tier 1` step-down indicator when thermally capped).
  4. **Link & Voice:** `FGS Active • Standalone` (updates to `Gateway Connected` in M4).
- **Alert Banner:** When `activeAlerts` is non-empty (e.g., `AC_POWER_LOST`), highlights the card top hairline in `state.critical` `#F87171` and renders a 1-line actionable warning banner at card bottom.

#### 6. Quick Controls, Demo & Tier (`DEVICE_HEALTH` companion or `configJson` `"variant":"quick_controls"` — `columnSpan = 2`)
To stay 100% compatible with the committed `AmbientWidgetKind` enum without breaking `:core:contracts`, `WidgetSlotConfig(slotId = "quick-controls", kind = AmbientWidgetKind.DEVICE_HEALTH, columnSpan = 2, refreshIntervalSec = 0, configJson = """{"variant":"quick_controls"}""")` renders the **Quick Controls** card at the tail of the default deck:
- **2×2 Tactile Control Grid (`minHeight 56 dp` per tile):**
  1. **Mic Mute Toggle:** `Mic Live` (`surface.chip`) ↔ `Mic Muted` (high-visibility coral border + persistent top-rail mute badge).
  2. **Night Dim Toggle:** `Auto / Normal` ↔ `Night Dim` (immediately lowers luminance).
  3. **Visual Tier Cycle:** Cycles `Tier 0 (15fps)` → `Tier 1 (30fps)` → `Tier 2 (60fps)`.
  4. **Simulate Wake (M2 Demo):** Launches the Active Assistant Demo walkthrough / state picker.
- **Footer Button:** Full-width `[⚙ Customize Widgets & Theme]` pill opening the Customization Drawer.

#### 7. Smart Home Tiles (`AmbientWidgetKind.HA_ENTITY_TILES` — `columnSpan = 2`, Hidden Until M5)
- Shipped **disabled/hidden by default** in M2 (`enabled = false` in default deck preset) until Home Assistant is paired in M5. When enabled in preview/M5, renders a `2 × 2` grid of stroked entity toggle chips (`48 dp+` touch targets, `1 dp` accent border when `ON`, `#14FFFFFF` when `OFF`).

---

## 5. Active Assistant State Machine, Choreography & M2 Demo Trigger

### 5.1 State Choreography ("The Orbit Horizon")
When `AmbientWidgetController.updateSessionState(state, displayText)` transitions away from `IDLE` / `OFFLINE_DEGRADED`, the floating carousel yields focus to the **Orbit Horizon Overlay** (`OrbitAssistantOverlayView`):

```mermaid
stateDiagram-v2
    [*] --> IDLE: Boot / 0 Hz Rest
    IDLE --> WAKE_DETECTED: Wake Word / "Simulate" Tap
    WAKE_DETECTED --> LISTENING: 180ms Horizon Sweep
    LISTENING --> THINKING: VAD End-of-Speech
    LISTENING --> IDLE: Cancel Tap / Silence Timeout
    THINKING --> SPEAKING: Response Ready
    THINKING --> ERROR_TRANSIENT: Timeout / Unreachable
    IDLE --> ANNOUNCING: Inbound Push Announce
    SPEAKING --> IDLE: Playback Complete / Barge-In Tap (220ms settle -> 0 Hz)
    ANNOUNCING --> IDLE: Announce Complete / Dismiss Tap
    ERROR_TRANSIENT --> IDLE: 2.5s Hold -> 220ms Fade -> 0 Hz
    IDLE --> OFFLINE_DEGRADED: Link Lost (0 Hz Top-Rail Badge)
    OFFLINE_DEGRADED --> IDLE: Link Restored
```

> **Contract Note on Error Display:** `AssistantSessionState` defines `IDLE`, `WAKE_DETECTED`, `LISTENING`, `THINKING`, `SPEAKING`, `ANNOUNCING`, and `OFFLINE_DEGRADED`. Transient turn errors (e.g., empty speech or backend timeout) are surfaced via a non-breaking helper on `:feature:ambient-ui` (or `displayText` prefix/event `notifyTurnError(message)`) that plays the `2.5 s` coral `ERROR_TRANSIENT` feedback before returning `AssistantSessionState` cleanly to `IDLE` (`0 Hz`) or `OFFLINE_DEGRADED`.

### 5.2 Visual Behavior Per State

| State | Carousel Backdrop | Orbit Horizon Overlay (Bottom-Center Stage) | Floating Transcript / Response Pill | Touch Interaction |
|---|---|---|---|---|
| `IDLE` | Full focus (`1.0×` center, `0.88×` neighbors), **`0 Hz`** | `View.GONE` (`0` draw cost) | Hidden | Swipe carousel; tap Customize / Simulate; 5-tap top-left Admin. |
| `WAKE_DETECTED` (`180 ms`) | Begins `180 ms` scale-back (`0.94×`) + `#AD000000` scrim fade-in | Crisp `2 dp` luminous horizontal line shoots outward from center (`0 → 380 dp`) in `accent.primary` | Appears with subtle `"Listening…"` hint | Tap stage to cancel immediately. |
| `LISTENING` | Receded (`0.94×`, dimmed behind scrim; frozen static layer) | Symmetrical audio-reactive horizon waveform driven by real-time mic RMS (or M2 synthetic speech envelope) | Live `22 sp` `#F8FAFC` interim transcript (`max 2 lines`) | Tap `[✕ Cancel]` pill or backdrop to abort to `IDLE`. |
| `THINKING` | Receded & frozen | Waveform condenses into a sleek `260 dp` track with an orbiting violet (`#A78BFA`) specular comet pulse | Keeps user transcript in `15 sp` `#8B95A5`; shows `"Working on it…"` after `1.5 s` | Tap to cancel pending turn. |
| `SPEAKING` / `ANNOUNCING` | Receded & frozen | Smooth emerald/accent (`#34D399`) harmonic speech envelope pulsing with TTS output level | Displays `20–22 sp` `#F8FAFC` response card (`ANNOUNCEMENT` eyebrow when `ANNOUNCING`) | **Tap anywhere = immediate Barge-In / Stop TTS** → settles to `IDLE` (and commits reply to `LAST_ANSWER` card). |
| `ERROR_TRANSIENT` (`2.5 s`) | Receded & frozen | Coral `#F87171` damped horizontal pulse (`±6 dp` decay over `240 ms`), then static `2 dp` coral bar | `18 sp` concise diagnostic (`"Gateway offline — local commands ready"`) | Tap to dismiss immediately; auto-returns to `0 Hz IDLE` after `2.5 s`. |
| `OFFLINE_DEGRADED` | Normal carousel focus, **`0 Hz`** | `View.GONE` (`0` draw cost) | Hidden; amber-slate `[Offline • Local Mode]` badge in Top Status Rail | Full carousel & Tier-0 offline controls remain live. |

### 5.3 Tier-Adapted Animation Fidelity (`15` / `30` / `60 fps`)
Animation pacing **must** throttle execution inside a single `Choreographer.FrameCallback` using `frameIntervalNs = 1_000_000_000L / visualTuningConfig.activeAnimationFps`, with **zero object allocations inside `onDraw()`**:

| `PerformanceTier` | Active Budget | Carousel Backdrop Transition | Horizon Canvas Complexity | GPU / Shader Policy |
|---|---:|---|---|---|
| `TIER_0_ULTRA_LIGHT` | **15 fps** (`66.7 ms`) | Scrim alpha step only (no per-frame child scale re-layout; backdrop frozen) | **7-segment geometric vector equalizer / single stroked polyline** (`2 dp` stroke, solid `accent.primary`) | Zero blurs, zero particles, zero dynamic shader allocations (`< 0.8 ms/frame` CPU). |
| `TIER_1_BALANCED` *(Default)* | **30 fps** (`33.3 ms`) | Smooth `180 ms` hardware-layer scale (`0.94×`) + scrim alpha fade | **Dual-harmonic cubic Bezier ribbon** (`accent.primary` + `50%` alpha secondary phase wave) | Pre-cached `LinearGradient` stroke/fill only; zero `RenderEffect` blur, zero particles (`< 1.5 ms/frame`). |
| `TIER_2_HIGH_CRAFT` | **60 fps** (`16.7 ms`) | Smooth `200 ms` scale (`0.94×`) + subtle depth blur (`RenderEffect` on API 31+ once on static snapshot, else scrim) | **3-layer harmonic plasma ribbon + central reactive core orb + `16` pre-allocated pooled micro-particles** drifting upward on speech peaks | Precomputed radial bloom (`RenderEffect` on API 31+ or cached `RadialGradient` bitmap on API 29–30). |

### 5.4 Milestone 2 On-Screen "Simulate Wake / Demo States" Trigger
Because `:feature:voice-local` (`microWakeWord` v2) wires up in Milestone 3, Milestone 2 includes a clean, self-contained **Demo & Diagnostics Bar** for validating every visual state and frame-rate budget directly on physical phones:
- **Entry Points:** Top-right `[◈ Simulate]` pill in the Top Ambient Rail (toggleable in Customize Sheet; ON by default in M2) and the `Simulate Wake` tile inside the `Quick Controls` card.
- **Interaction:**
  - **1-Tap Auto-Walkthrough (Default):** Runs a realistic `8.0 s` end-to-end scripted turn (`WAKE_DETECTED 0.2s` → `LISTENING 2.6s` with word-by-word sample transcript & synthetic speech envelope → `THINKING 1.5s` → `SPEAKING 3.2s` with answer card & `LAST_ANSWER` slot update → `220 ms` exit settle back to `0 Hz IDLE`).
  - **Expandable State Stepper Strip:** Tapping `[▾ States]` on the demo overlay reveals direct state chips (`Idle 0Hz` • `Listen` • `Think` • `Speak` • `Announce` • `Error` • `Offline`) plus a live read-only **Diagnostics Micro-HUD** (`State: IDLE • Draw: 0.0 fps • Tier: T1 (30fps) • Drift: (+3, -4) px`) so `0 Hz` idle quiescence and burn-in step shifts are observable on-device without ADB attached.

---

## 6. OLED Burn-In Mitigation & `0 Hz` Idle Rules

### 6.1 Strict `0 Hz` Idle Quiescence Contract
1. **Zero Continuous Loops at Rest:** When `state in {IDLE, OFFLINE_DEGRADED}`, carousel scroll is settled, Customization Drawer is closed, and no `< 60 min` active countdown timer is visible on screen, **zero** `Choreographer` callbacks, `ValueAnimator` loops, or sub-minute `postDelayed` runnables may remain scheduled.
2. **Event-Driven Invalidation Sources Only:**
   - System `Intent.ACTION_TIME_TICK` (fires on exact minute boundaries for `CLOCK` and relative `"2m ago"` labels) + `ACTION_TIME_CHANGED` / `ACTION_TIMEZONE_CHANGED`.
   - Scheduled discrete widget refresh ticks (`WidgetSlotConfig.refreshIntervalSec > 0`, coalesced onto minute ticks whenever `refreshIntervalSec >= 60`).
   - Discrete burn-in drift timer (`VisualTuningConfig.pixelShiftIntervalSec`: `60 s` on Tier 0/1, `45 s` on Tier 2).
   - Hardware broadcasts from M1 `AppliancePowerThermalMonitor` (`ACTION_BATTERY_CHANGED`, `OnThermalStatusChangedListener`) or inbound state changes.
   - Direct user touch interaction.
3. **API 30+ Refresh-Rate Hint:** When entering `0 Hz` idle on API 30+, call `window.decorView.rootSurfaceControl` / `Surface.setFrameRate(1f, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)` where a `Surface` handle is used, or clear high-frame-rate requests so LTPO/variable-refresh OLED panels drop to their hardware floor; restore `activeAnimationFps` during active touch or assistant sessions.

### 6.2 Discrete Lissajous Pixel Drift & Quadrant Shifts (`DisplayPanelType.OLED` Only)
When `panelType == DisplayPanelType.LCD`, force `dx = 0`, `dy = 0`, and `quadrantBias = CENTER` (`pixelShiftAmplitudePx == 0` per `VisualTuningConfig.forTier()`).

When `panelType == DisplayPanelType.OLED`:
1. **Bounded Lissajous Micro-Drift (Every `pixelShiftIntervalSec` — `60 s` Tier 0/1, `45 s` Tier 2):**
   - Advance integer counter `step += 1` and apply a single instant translation (`rootStage.translationX`, `rootStage.translationY` — **no tween frames**) using coprime periods `P_x = 13`, `P_y = 17` and amplitude `A = config.pixelShiftAmplitudePx` (`4 px`, `6 px`, or `8 px`):
     - `dx = round(A * sin(2.0 * PI * (step % 13) / 13.0)).toInt()`
     - `dy = round(A * cos(2.0 * PI * (step % 17) / 17.0)).toInt()`
   - Covers `221` unique `(dx, dy)` phase steps before repeating, distributing static hairline and glyph subpixel load evenly without visible swimming.
2. **Macro Quadrant Shift (Every `quadrantShiftIntervalMin` — `15 min` Tier 0/1, `12 min` Tier 2):**
   - Cycles through 4 macro biases (`Q0: (-6dp, -4dp)`, `Q1: (+6dp, -4dp)`, `Q2: (+6dp, +4dp)`, `Q3: (-6dp, +4dp)`) added to `(dx, dy)` on minute ticks, and alternates the Top Status Rail's horizontal internal alignment slightly (`0 dp` vs `+12 dp` inner inset) so persistent rail badges never occupy identical pixels across hours.
   - *Safety Exemption:* The `120 × 120 dp` top-left `AdminEscapeHatch` hotspot remains anchored to physical `(0, 0)` window coordinates and **never** shifts.

### 6.3 APL Budget, Ambient Light Auto-Dim & Night Schedule
- **APL Ceiling:** Idle layout must keep `< 8%` Average Picture Level (`< 3%` in Night Dim). Never render white/bright card fills, solid white icons, or full-bleed borders around the outer screen perimeter.
- **Ambient Light Sensor (`Sensor.TYPE_LIGHT`) & Night Mode:**
  - Optional Night Dim mode triggers either automatically via low ambient lux (`< 8 lux` sustained for `≥ 6 s` with hysteresis `> 18 lux` to exit, preventing shadow-flicker redraw loops) or via user-configured schedule (default `23:00–06:30`).
  - In Night Dim mode: focused card fill alpha drops by `45%`, unfocused flanking cards dim to `alpha = 0.28f`, hero text shifts from `#E6EDF3` to `#8E99A8` (or `#D97706` warm amber if `amber_horizon` night tint is enabled), and window brightness caps at `0.06f` (unless overridden lower by severe thermal throttling). Touching the screen or waking the assistant restores standard active legibility for the duration of the interaction, then settles back to Night Dim `0 Hz` after `15 s`.

---

## 7. Modular Widget Registry & Declarative Customization Drawer

### 7.1 Ergonomics & Extensible Schema Architecture
- **Form Factor:** Right-aligned slide-over sheet (`width = min(384dp, 0.48 * viewportW)`, full safe height, `#0D121B` surface with `1 dp` left hairline `#24FFFFFF` and `#80000000` dim on the left preview area). Keeping the left `~52%` of the landscape screen visible lets the user see accent color, visual tier, pagination motion, and widget layout updates live on the carousel!
- **Burn-In Auto-Close Guard:** Any `45 s` window without touch inside the drawer automatically closes it back to `0 Hz IDLE` so an unattended open settings drawer can never burn into an OLED panel.
- **Open Extension Architecture (`CustomizationContracts` + `AmbientWidgetRegistry`):**
  - `:core:contracts` defines `SettingControlDescriptor` (`ToggleControl`, `SingleSelectControl` with `CHIPS`/`CARDS`/`SWATCHES`, `MultiSelectControl`, `IntStepperControl`, `TextControl` with quick presets + custom input, `InfoBannerControl`, `ActionControl`), conditional `SettingVisibilityRule`, and `CustomizationSectionProvider`.
  - `:feature:ambient-ui` defines `AmbientWidgetRegistry` holding pluggable `AmbientWidgetBlueprint` entries (each specifying supported column spans `1c..4c`, multi-instance policy, default `configJson`, and declarative per-instance settings schema).
  - The drawer renders tabs inside a horizontally scrollable bar: **`Deck`** builder + sorted **`CustomizationSectionProvider`** tabs (`Appearance`, `Sound`, `Performance`, plus host-injected `Hub & Voice` and future M3/M4/M5 module tabs) without requiring edits to drawer UI code.

### 7.2 Built-In Tabs & Controls

1. **`Deck` (Widget Catalog & Per-Card Inspector)**
   - **`[+ Add Widget]` Catalog:** Adds single-instance cards or new instances of multi-instance blueprints (`Clock & Date`, `Weather`, `Status Pinboard`, `Smart Home Tiles [HA Required]`), or re-enables hidden slots.
   - **Per-Card Rows & Expandable `[Tune ▾]` Inspector:** Toggle `ON/OFF`, reorder `[↑]`/`[↓]`, inspect config summary subtitle, resize **Card Width (`1c..4c`)**, edit all blueprint-specific controls directly into `WidgetSlotConfig.configJson` (e.g., clock timezone/style/label, weather city/°C-°F/sample feed, timer presets, health tiles, quick-control tile selection, pinboard note text), plus `+ Duplicate`, `Reset`, and `Remove`.
   - `[Reset Default Deck]` button at bottom.

2. **`Appearance` (OLED Style & Motion)**
   - **Accent Color (`SWATCHES`):** 5 circular swatches (`Orbit Cyan`, `Ultraviolet Iris`, `Emerald Pulse`, `Amber Horizon`, `Coral Signal`).
   - **Carousel Dots Animation (`CHIPS`):** `Auto (By Tier)` (`Minimal Snap` / `Liquid Worm` / `Plasma Flare`), or explicit override.
   - **Panel Type (`DisplayPanelType`):** `OLED (#000000)` *(default)* vs `LCD Floor`.
   - **Night Dimming:** `Auto` | `Always Dim` | `Off`, plus conditional `Warm Amber Night Numerals` toggle.
   - **Top Rail Elements (`MultiSelect`):** Choose visible chrome (`Wake Phrase`, `Simulate Pill`, `Alerts`).

3. **`Sound` (Optional Synthesized Earcons)**
   - **Master Toggle (`soundEffectsEnabled`):** Optional procedural glass & harmonic earcons (`0 Hz` idle, zero binary assets, routed over `AudioAttributes.USAGE_ASSISTANT` + `ALLOW_CAPTURE_BY_NONE` so earcons work on `SILENT` ringer mode without stealing `AudioFocus`).
   - **Sound Profile (`CARDS`):** `Orbit Glass`, `Velvet Pulse`, and `Crystal Harmonic` (live preview on selection + `▶ Preview` action button).
   - **Effect Volume (`IntStepperControl`):** `10..100%` (`60%` default, perceptual curve).
   - **Active Sound Categories (`MultiSelect`):** `Voice & Wake`, `Carousel Motion`, `Tactile Controls`, and `Timer Chime` (silent during `LISTENING` interim speech updates).
   - **Night Dim Audio (`CHIPS`):** `Soften (35%)` *(default)*, `Mute UI` *(keeps timer chime audible)*, or `Full`.

4. **`Performance` (Tier & OLED Safety)**
   - **Visual Performance Tier (`CARDS`):** `TIER_0_ULTRA_LIGHT (15 fps • Minimal snap)`, `TIER_1_BALANCED (30 fps • Liquid worm)`, and `TIER_2_HIGH_CRAFT (60 fps • Plasma flare • Aura & particles)`.
   - **Conditional Thermal Override Banner:** Shown automatically when M1 `AppliancePowerThermalMonitor` throttles `effectiveTier < baseTier`.
   - **OLED Drift Controls:** Conditional `Lissajous OLED Pixel Drift` toggle, `Drift Amplitude Override` stepper (`0 = Auto, 2..12 px`), live telemetry banner, and `[Step Now]` button.

5. **`Hub & Voice` (Injected by `:app` via `CustomizationSectionProvider`)**
   - **Wake Phrase (`"Okay Nabu"` / `"Hey Jarvis"`),** **Default Hub Room Name (`TextControl`),** read-only **Extensible Module Slots** status banner (M3/M4/M5), **`Open Admin`** kiosk shortcut, and destructive **`Reset All Customizations`**.

---

## 8. Persistence, Module Boundaries & M2 Acceptance Checklist

### 8.1 Clean Module Architecture (`:feature:ambient-ui` ↔ `:core:contracts` ↔ `:app`)
- **Zero Inter-Feature Coupling:** `:feature:ambient-ui` depends **only** on `:core:contracts` (and standard Android SDK `android.view.*`, `android.graphics.*`, `android.content.SharedPreferences`). `:app` bridges M1 `ThermalMitigationDecision` and `AdminEscapeHatch` into `:feature:ambient-ui` via `AmbientWidgetController` and clean callback interfaces.
- **Local Persistence Schema:** Persist ordered `List<WidgetSlotConfig>`, selected `PerformanceTier`, `DisplayPanelType`, `accentPresetId`, `nightModePolicy`, and `showDemoTrigger` in device-protected / app `SharedPreferences` (JSON array via `org.json.JSONArray` / `JSONObject` — zero extra serialization library required in `:feature:ambient-ui`) so layout survives direct-boot and kiosk restarts.

### 8.2 Milestone 2 Verification Criteria
1. **Landscape & Cutout Integrity:** Launches in `sensorLandscape` on both `20:9` (`2400×1080` with punch-hole cutout) and `16:9` (`1920×1080`) viewports with `#000000` full-bleed background, zero clipped text/controls, and horizontal neighbor cards gliding cleanly past cutout boundaries.
2. **Verified `0 Hz` Idle:** With `IDLE` state settled (and Demo Diagnostics HUD or `adb shell dumpsys gfxinfo ai.openbot.satellite` inspected), **zero** frames are rendered between discrete `60 s` clock/drift ticks.
3. **Carousel & Customization:** Swiping horizontally scales the centered hero card (`1.00×`) against dimmed flanking cards (`0.88×`) and snaps cleanly; toggling/reordering cards, switching accent presets, and switching `TIER_0` / `TIER_1` / `TIER_2` in the Customization Drawer immediately update and persist across process restarts.
4. **Active Choreography & Tier Pacing:** Tapping `Simulate` demonstrates `WAKE_DETECTED` → `LISTENING` → `THINKING` → `SPEAKING` → `IDLE` (plus manual `Error` and `Offline` states) paced at `15` / `30` / `60 fps` per tier, updating the `LAST_ANSWER` card and returning strictly to `0 Hz` (`View.GONE` overlay) upon completion.
5. **M1 Safety Preserved:** 5 rapid taps in the top-left `120 × 120 dp` corner reliably open the M1 `AdminEscapeHatch` PIN/Admin dialog regardless of carousel scroll offset, and simulated/live thermal mitigation events immediately step down `effectiveTier` and cap screen brightness.
