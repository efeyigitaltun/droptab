---
name: ktor-transfer-security
description: Enforces streaming file transfer, SHA-256 integrity, 64-bit counters, PIN pairing, and HTTP/WebSocket local network security for the Ktor CIO embedded server. Use when writing or reviewing server, session, auth, or transfer code.
---

# Ktor Transfer & Security Rules

## 1. Streaming & Memory Safety
- NEVER buffer whole files or request bodies into RAM (`ByteArray`, `readBytes()`, etc.).
- Stream uploads via `ByteReadChannel` directly to `OutputStream` and downloads via `InputStream` directly to `respondOutputStream` using fixed-size chunks (e.g., 64 KB).
- Use `Long` for all file sizes, transferred byte counts, offsets, and progress calculations to support files larger than 2 GiB without 32-bit overflow.

## 2. Data Integrity
- Compute `MessageDigest.getInstance("SHA-256")` incrementally during the transfer stream.
- Never treat stream EOF alone as a successful transfer. Verify that transferred bytes match the expected `Content-Length` and that the request completed without cancellation or I/O errors.
- Sanitize all incoming filenames strictly: strip path separators, reject `..` traversal, control characters, and reserved names. Never overwrite existing files silently; generate a unique suffix.

## 3. Pairing, Sessions & Isolation
- Pairing is mandatory in the free tier: generate a short-lived 6-digit PIN, enforce failed-attempt rate limiting/lockout, and require explicit approval on the phone before activating a session.
- Issue a high-entropy random session token after approval. All file and text endpoints must return `401 Unauthorized` before approval or with missing/expired tokens.
- Bind shared file entries to their session ID. Reject cross-session download attempts with `403 Forbidden`.
- Invalidate active sessions immediately when the server stops or after idle timeout.

## 4. Browser & Local Network Defense
- Validate both `Host` and `Origin` headers on HTTP requests and WebSocket upgrades against the active local IP and port to prevent DNS rebinding and cross-site requests.
- Prefer `Authorization: Bearer <token>`. If cookies are used, enforce `HttpOnly; SameSite=Strict` plus an explicit CSRF token.
- Never claim "end-to-end encrypted" or "fully secure" in code, docs, or UI when running over plain HTTP; explicitly frame usage as trusted local networks.
