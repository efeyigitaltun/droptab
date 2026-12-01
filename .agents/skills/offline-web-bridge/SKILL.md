---
name: offline-web-bridge
description: Enforces zero-CDN offline bundling, XSS-safe DOM rendering, HTTP-safe clipboard fallbacks, and resilient upload/download UX for the embedded PC browser web interface. Use when writing HTML, CSS, or JavaScript in assets/web/.
---

# Offline Embedded Web UI Rules

## 1. Zero External Dependencies
- The web interface is served from Android `assets/web/` over a local network without guaranteed internet access.
- NEVER include external CDNs, Google Fonts, remote icon packs, or external scripts/stylesheets. Use system font stacks and inline SVGs only.

## 2. XSS & Input Safety
- NEVER insert filenames, device names, or shared text snippets using `innerHTML` or `outerHTML`. Always use `textContent` or safe DOM node creation.
- Validate and display transfer error states clearly (disk full, connection lost, unauthorized, session expired) with explicit retry actions.

## 3. HTTP Clipboard Fallback ("Paste -> Send -> Copy")
- Do not assume automatic clipboard sync or `navigator.clipboard.writeText()` availability on plain `http://192.168.x.x` origins.
- On Copy button click:
  1. Attempt `navigator.clipboard.writeText(text)` if available.
  2. If unavailable or rejected, fall back to selecting text inside a visible or off-screen (NEVER `display: none`) `<textarea>` and invoking copy within the click handler.
  3. If copy still fails, keep the text selected and display a clear `Ctrl+C / ⌘C` hint.

## 4. Transfer & Connection UX
- Support drag-and-drop plus file picker selection, real-time byte progress, and per-transfer cancellation.
- Detect WebSocket closure immediately and surface a clear disconnected state rather than silently failing when the phone stops the server.
