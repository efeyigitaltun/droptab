---
name: droptab-ui-design
description: Enforces a cohesive, high-clarity utility design system across both the Android Jetpack Compose (Material 3) app and the embedded PC web interface for DropTab. Use when designing or building Android UI screens or assets/web/ layouts.
---

# DropTab UI & Utility Design System

## 1. Visual Direction & Aesthetic
- Design as a fast, trustworthy **precision utility tool** (clean, calm, utilitarian)—never a bloated dashboard or generic AI gradient landing page.
- Avoid decorative clutter, heavy drop shadows, neon glows, or generic purple gradients. Rely on crisp 1dp/1px borders, subtle surface elevation shifts, and generous spacing.
- **Themes:** Both Light and Dark modes are first-class and free. Follow system theme by default with high contrast (WCAG AA minimum).
- **Color Palette (Shared across Android & Web):**
  - Neutral surfaces: Slate/Zinc scale (clean off-white in light mode, deep charcoal—not pure `#000000`—in dark mode).
  - Single primary accent: Crisp Cobalt Blue or Teal for primary actions (Start Server, Send, Approve).
  - Semantic states: Emerald (Connected / Completed), Amber (Waiting for approval / HTTP local-network notice), Red (Error / Disconnect / Stop / Cancel).
- **Typography:**
  - Use platform system sans-serif fonts (Roboto on Android, system-ui stack on Web; zero external fonts).
  - Always render **IP addresses, ports, 6-digit PINs, byte counts, and transfer speeds** in `monospace` with tabular numerals (`font-variant-numeric: tabular-nums`) so numbers never jitter during live transfers.

## 2. Android Jetpack Compose Rules (Material 3)
- **Single-screen control center:** Prioritize a 3-tap flow (Start -> Pair/Approve -> Transfer). Avoid deep navigation trees or unnecessary bottom tabs in v1.0.
- **Primary Connection Card:**
  - Large, clear Start/Stop toggle button with unmistakable running state.
  - When running: display local URL (`http://ip:port`), scannable QR code on a pure white quiet-zone container (even in dark mode so scanners read it reliably), and the 6-digit PIN grouped as `123 456` in large monospace.
  - Include a subtle, honest local-network badge ("Trusted local Wi-Fi only · HTTP")—never claim end-to-end encryption.
- **Pairing Approval Dialog:** Modal confirmation showing the requesting browser/device label and prominent **Approve** / **Reject** buttons.
- **Active Session & Transfer List:** Show connected device chip with one-tap **Disconnect**, selected files to share (Photo Picker / SAF), live progress bars with exact `Long` byte formatting (`1.42 GB / 2.60 GB`), and per-item Cancel/Retry buttons.
- **Error & Help UX:** Non-cryptic banners for Disk Full, Connection Lost, and Permission Denied, plus a visible "Can't connect?" help trigger (explaining public Wi-Fi AP Isolation).
- Enforce minimum `48.dp` touch targets, `WindowInsets` edge-to-edge padding, and responsive scrolling for small screens.

## 3. Embedded PC Web UI Rules (`assets/web/`)
- Mirror the Android app's exact color tokens, border radius, and typography hierarchy so phone and browser feel like one product.
- **3-State Flow:**
  1. Centered, clean 6-digit PIN entry card with auto-focus and Enter-to-submit.
  2. Calm "Waiting for approval on your phone..." state with cancel option.
  3. Main workspace: 2-column layout on desktop (Left: Drag-and-drop upload zone + live transfer queue; Right: Phone's shared files + "Paste -> Send -> Copy" text bridge), stacking cleanly on narrow viewports.
- **Micro-interactions:** Clear drag-over highlight state on the dropzone, instant visual feedback on Copy (or clear `Ctrl+C / ⌘C` hint if HTTP clipboard fallback requires manual copy), and an unmistakable full-banner disconnected state when the phone stops the server.
- Use inline SVGs only; zero external CDNs or assets.
