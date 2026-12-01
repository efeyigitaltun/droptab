(() => {
  "use strict";

  const qrPairToken = new URLSearchParams(window.location.hash.slice(1)).get("pair");
  if (window.location.hash) {
    window.history.replaceState(null, "", `${window.location.pathname}${window.location.search}`);
  }

  const byId = (id) => document.getElementById(id);
  const state = {
    token: null,
    sessionLabel: "",
    pairRequestId: null,
    cancelPairing: false,
    socket: null,
    intentionalSocketClose: false,
    connected: false,
    isPro: null,
    transfers: new Set(),
    lastSentPin: "",
    pairRequestInFlight: false,
  };

  const pairingScreen = byId("pairing-screen");
  const waitingScreen = byId("waiting-screen");
  const workspace = byId("workspace");
  const connectionBanner = byId("connection-banner");
  const pairError = byId("pair-error");
  const waitingError = byId("waiting-error");
  const pinInput = byId("pin-input");
  const clientLabelInput = byId("client-label");
  const filePicker = byId("file-picker");
  const folderPicker = byId("folder-picker");
  const folderPickerButton = byId("folder-picker-button");
  const dropZone = byId("drop-zone");
  const STORED_SESSION_KEY = "droptab-session-token";

  function showScreen(screen) {
    pairingScreen.hidden = screen !== "pairing";
    waitingScreen.hidden = screen !== "waiting";
    workspace.hidden = screen !== "workspace";
  }

  function readJson(response) {
    return response.json().catch(() => ({}));
  }

  function readStoredSessionToken() {
    try {
      return window.localStorage.getItem(STORED_SESSION_KEY);
    } catch (_) {
      return null;
    }
  }

  function storeSessionToken(token) {
    try {
      window.localStorage.setItem(STORED_SESSION_KEY, token);
    } catch (_) {
      // Keep the in-memory session usable when browser storage is unavailable.
    }
  }

  function clearStoredSessionToken() {
    try {
      window.localStorage.removeItem(STORED_SESSION_KEY);
    } catch (_) {
      // Storage may be disabled by browser policy.
    }
  }

  function formatBytes(value) {
    let bytes;
    try {
      bytes = typeof value === "bigint" ? value : BigInt(Math.max(0, Math.trunc(Number(value) || 0)));
    } catch (_) {
      bytes = 0n;
    }
    if (bytes < 1024n) return `${bytes} B`;
    const units = ["B", "KiB", "MiB", "GiB", "TiB", "PiB", "EiB"];
    let divisor = 1n;
    let index = 0;
    while (index < units.length - 1 && bytes >= divisor * 1024n) {
      divisor *= 1024n;
      index += 1;
    }
    const hundredths = (bytes * 100n + divisor / 2n) / divisor;
    const whole = hundredths / 100n;
    const fraction = String(hundredths % 100n).padStart(2, "0");
    return `${whole}.${fraction} ${units[index]}`;
  }

  function browserLabel() {
    const platform = navigator.userAgentData && navigator.userAgentData.platform
      ? navigator.userAgentData.platform
      : navigator.platform;
    const name = platform || "Browser";
    return `${name} browser`.slice(0, 80);
  }

  function setPairError(message) {
    pairError.textContent = message || "";
  }

  function updateFeatureControls() {
    folderPickerButton.disabled = !state.connected;
    byId("zip-download").disabled = !state.connected;
    if (state.connected) dropZone.removeAttribute("aria-disabled");
    else dropZone.setAttribute("aria-disabled", "true");
  }

  function setDisconnected(title, detail) {
    state.connected = false;
    state.token = null;
    state.isPro = null;
    connectionBanner.hidden = false;
    byId("connection-title").textContent = title || "Bağlantı kesildi · Connection lost";
    byId("connection-detail").textContent = detail || "Telefon sunucusu durdu veya ağ bağlantısı kesildi. / The phone server stopped or the network disconnected.";
    byId("send-text").disabled = true;
    dropZone.setAttribute("aria-disabled", "true");
    byId("pro-status").textContent = "Pro durumu bağlantı olmadan kontrol edilemiyor. / Pro status is unavailable while disconnected.";
    byId("entitlement-retry").hidden = true;
    updateFeatureControls();
  }

  function returnToPairing() {
    clearStoredSessionToken();
    state.lastSentPin = "";
    state.intentionalSocketClose = true;
    if (state.socket) state.socket.close();
    state.socket = null;
    state.connected = false;
    state.token = null;
    state.isPro = null;
    state.pairRequestId = null;
    state.cancelPairing = true;
    connectionBanner.hidden = true;
    byId("send-text").disabled = false;
    dropZone.removeAttribute("aria-disabled");
    byId("pro-status").textContent = "Pro özellik durumu kontrol ediliyor / Checking Pro access…";
    byId("entitlement-retry").hidden = true;
    updateFeatureControls();
    waitingError.textContent = "";
    setPairError("");
    showScreen("pairing");
    pinInput.focus();
  }

  function handleSessionInvalid(status, message, expectedToken = state.token) {
    if (status !== 401 && status !== 403) return false;
    if (expectedToken !== state.token) return true;
    returnToPairing();
    setPairError(message || "Oturum sona erdi; yeniden eşleş. / Session expired; pair again.");
    return true;
  }

  function pairingFailureMessage(status, isQrPairing = false) {
    if (status === 429) return "Çok fazla deneme yapıldı. Telefonda yeni PIN oluşturup tekrar dene. / Too many attempts. Generate a new PIN on your phone.";
    if (status === 401 && isQrPairing) return "QR eşleştirme bağlantısı kullanılmış veya süresi dolmuş. PIN’i elle girip tekrar dene. / This QR pairing link was used or expired. Enter the PIN manually and retry.";
    if (status === 401) return "PIN hatalı. Kontrol edip yeniden dene. / The PIN is incorrect. Check it and try again.";
    if (status === 410) return "PIN'in süresi doldu. Telefonda yeni PIN oluştur. / The PIN expired. Generate a new one on your phone.";
    return "Eşleşme isteği başarısız oldu. / Pairing request failed.";
  }

  async function requestPairing(pin, label, qrToken = null) {
    const body = { clientLabel: label };
    if (qrToken) body.qrPairToken = qrToken;
    else body.pin = pin;
    const response = await fetch("/api/pair/request", {
      method: "POST",
      cache: "no-store",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body),
    });
    const responseBody = await readJson(response);
    if (response.status !== 202) {
      throw new Error(pairingFailureMessage(response.status, Boolean(qrToken)));
    }
    if (typeof responseBody.requestId !== "string" || !responseBody.requestId) {
      throw new Error("Eşleşme isteği kimliği alınamadı. / Pairing request ID unavailable.");
    }
    return responseBody.requestId;
  }

  async function beginPairing(label, { pin = null, qrPairToken: qrToken = null } = {}) {
    state.cancelPairing = false;
    const requestId = await requestPairing(pin, label, qrToken);
    state.pairRequestId = requestId;
    byId("waiting-device").textContent = label;
    waitingError.textContent = "";
    showScreen("waiting");
    await pollPairing(requestId);
  }

  function sleep(milliseconds) {
    return new Promise((resolve) => window.setTimeout(resolve, milliseconds));
  }

  async function pollPairing(requestId) {
    while (!state.cancelPairing && state.pairRequestId === requestId) {
      await sleep(850);
      if (state.cancelPairing || state.pairRequestId !== requestId) return;
      let response;
      try {
        response = await fetch(`/api/pair/status/${encodeURIComponent(requestId)}`, { cache: "no-store" });
      } catch (_) {
        waitingError.textContent = "Sunucuya ulaşılamıyor. Bağlantını kontrol et. / Server unavailable. Check your connection.";
        continue;
      }
      const body = await readJson(response);
      if (response.status === 404) {
        waitingError.textContent = "İstek artık bulunamıyor. Yeniden eşleş. / Request expired. Pair again.";
        return;
      }
      if (!response.ok) continue;
      if (body.state === "APPROVED") {
        if (!body.token) {
          waitingError.textContent = "Oturum anahtarı alınamadı. Lütfen yeniden eşleş. / Session token unavailable. Please pair again.";
          return;
        }
        state.token = body.token;
        storeSessionToken(body.token);
        state.sessionLabel = clientLabelInput.value.trim() || "Browser";
        state.pairRequestId = null;
        await enterWorkspace();
        return;
      }
      if (body.state === "REJECTED") {
        waitingError.textContent = "İstek telefonda reddedildi. / The request was rejected on the phone.";
        return;
      }
      if (body.state === "EXPIRED") {
        waitingError.textContent = "Onay isteğinin süresi doldu. Yeniden eşleş. / Approval request expired. Pair again.";
        return;
      }
    }
  }

  async function submitPin() {
    const pin = pinInput.value.trim();
    const label = clientLabelInput.value.trim();
    if (!/^\d{6}$/.test(pin)) {
      setPairError("PIN tam 6 rakam olmalı. / Enter exactly 6 digits.");
      pinInput.focus();
      return;
    }
    if (!label) {
      setPairError("Tarayıcı için bir ad gir. / Enter a name for this browser.");
      clientLabelInput.focus();
      return;
    }
    if (state.pairRequestInFlight || state.lastSentPin === pin) return;

    state.lastSentPin = pin;
    state.pairRequestInFlight = true;
    const submit = byId("pair-submit");
    submit.disabled = true;
    setPairError("");
    try {
      await beginPairing(label, { pin });
    } catch (error) {
      setPairError(error instanceof Error ? error.message : "Ağ hatası. / Network error.");
    } finally {
      state.pairRequestInFlight = false;
      submit.disabled = false;
    }
  }

  pinInput.addEventListener("input", () => {
    const digits = pinInput.value.replace(/\D/g, "").slice(0, 6);
    if (pinInput.value !== digits) pinInput.value = digits;
    if (digits.length === 6 && digits !== state.lastSentPin && !state.pairRequestInFlight) {
      void submitPin();
    }
  });

  byId("pair-form").addEventListener("submit", (event) => {
    event.preventDefault();
    void submitPin();
  });

  byId("cancel-pairing").addEventListener("click", async () => {
    const requestId = state.pairRequestId;
    state.cancelPairing = true;
    state.pairRequestId = null;
    if (requestId) {
      fetch(`/api/pair/cancel/${encodeURIComponent(requestId)}`, { method: "POST", cache: "no-store" }).catch(() => {});
    }
    showScreen("pairing");
    pinInput.focus();
  });

  async function refreshEntitlement() {
    if (!state.token) return;
    const token = state.token;
    state.isPro = null;
    byId("pro-status").textContent = "Pro özellik durumu kontrol ediliyor / Checking Pro access…";
    byId("entitlement-retry").hidden = true;
    try {
      const response = await fetch("/api/entitlement", {
        cache: "no-store",
        headers: { Authorization: `Bearer ${token}` },
      });
      if (state.token !== token) return;
      if (handleSessionInvalid(response.status, "Oturum sona erdi; yeniden eşleş. / Session expired; pair again.", token)) return;
      if (!response.ok) throw new Error(`HTTP ${response.status}`);
      const body = await readJson(response);
      if (typeof body.isPro !== "boolean") throw new Error("Invalid entitlement response");
      state.isPro = body.isPro;
      if (state.isPro) {
        byId("pro-status").textContent = "DropTab Pro etkin · Klasör aktarımı ve ZIP indirme kullanılabilir. / DropTab Pro active · Folder uploads and ZIP downloads are available.";
      } else {
        byId("pro-status").textContent = "Ücretsiz plan · Pro için telefonundaki DropTab uygulamasından yükselt. Tarayıcıda satın alma yapılamaz. / Free plan · Upgrade to Pro in the DropTab phone app. Purchases are not available in this browser.";
      }
    } catch (_) {
      if (state.token !== token) return;
      state.isPro = null;
      byId("pro-status").textContent = "Pro durumu doğrulanamadı; klasör aktarımı ve ZIP kullanılamıyor. Bağlantıyı denetleyip yeniden dene. / Could not verify Pro access; folder uploads and ZIP are unavailable. Check the connection and retry.";
      byId("entitlement-retry").hidden = false;
    }
  }

  async function enterWorkspace() {
    showScreen("workspace");
    connectionBanner.hidden = true;
    byId("session-label").textContent = state.sessionLabel;
    byId("send-text").disabled = false;
    dropZone.removeAttribute("aria-disabled");
    updateFeatureControls();
    await Promise.all([refreshEntitlement(), connectWebSocket()]);
    if (state.connected) await refreshFiles();
  }

  async function connectWebSocket() {
    const token = state.token;
    if (!token) return;
    let ticketResponse;
    try {
      ticketResponse = await fetch("/api/ws-ticket", {
        method: "POST",
        cache: "no-store",
        headers: { Authorization: `Bearer ${token}` },
      });
    } catch (_) {
      if (state.token !== token) return;
      setDisconnected("Bağlantı kurulamadı · Could not connect", "Telefona ulaşılamıyor. Sunucunun açık olduğundan emin ol ve yeniden eşleş. / Phone unavailable. Check that the server is running and pair again.");
      return;
    }
    if (state.token !== token) return;
    if (!ticketResponse.ok) {
      if (!handleSessionInvalid(ticketResponse.status, undefined, token)) {
        setDisconnected("Bağlantı kurulamadı · Could not connect", "WebSocket bileti alınamadı (HTTP " + ticketResponse.status + "). / Could not get a WebSocket ticket.");
      }
      return;
    }
    const ticketBody = await readJson(ticketResponse);
    const socketUrl = new URL("/ws", window.location.href);
    socketUrl.protocol = window.location.protocol === "https:" ? "wss:" : "ws:";
    socketUrl.searchParams.set("ticket", ticketBody.ticket);
    state.intentionalSocketClose = false;

    try {
      const socket = new WebSocket(socketUrl);
      state.socket = socket;
      socket.addEventListener("open", () => {
        if (state.socket !== socket) return;
        state.connected = true;
        connectionBanner.hidden = true;
        updateFeatureControls();
        refreshFiles();
      });
      socket.addEventListener("message", (event) => {
        let message;
        try {
          message = JSON.parse(event.data);
        } catch (_) {
          return;
        }
        if (!message || typeof message.type !== "string") return;
        if (message.type === "text" && typeof message.text === "string") {
          appendMessage("Telefon / Phone", message.text);
        } else if (message.type === "files_updated") {
          refreshFiles();
        } else if (message.type === "session_revoked") {
          setDisconnected("Oturum kapatıldı · Session revoked", "Telefon bağlantıyı sonlandırdı. Yeniden eşleşebilirsin. / The phone ended the session. You can pair again.");
        }
      });
      socket.addEventListener("close", () => {
        if (state.socket !== socket || state.intentionalSocketClose) return;
        setDisconnected("Bağlantı kesildi · Connection lost", "Telefon sunucusu durdu veya yerel ağ bağlantısı kesildi. Yeniden eşleşmeyi dene. / The phone server stopped or the local network disconnected. Pair again to reconnect.");
      });
      socket.addEventListener("error", () => {
        if (state.socket === socket) {
          setDisconnected("Bağlantı hatası · Connection error", "WebSocket bağlantısı kurulamadı. / Could not establish the WebSocket connection.");
        }
      });
    } catch (_) {
      setDisconnected("Bağlantı kurulamadı · Could not connect", "Bu tarayıcı WebSocket bağlantısını başlatamadı. / This browser could not start a WebSocket connection.");
    }
  }

  byId("reconnect-button").addEventListener("click", returnToPairing);

  function createElement(tag, className, text) {
    const element = document.createElement(tag);
    if (className) element.className = className;
    if (text !== undefined) element.textContent = text;
    return element;
  }

  function appendMessage(sender, text) {
    const card = createElement("article", "message-card");
    const meta = createElement("div", "message-meta");
    const senderLabel = createElement("span", "", sender);
    const copyButton = createElement("button", "text-button", "Kopyala / Copy");
    copyButton.type = "button";
    const content = createElement("pre", "message-content", text);
    copyButton.addEventListener("click", () => copyText(text));
    meta.append(senderLabel, copyButton);
    card.append(meta, content);
    byId("message-list").append(card);
    card.scrollIntoView({ block: "nearest" });
  }

  async function copyText(text) {
    const hint = byId("copy-hint");
    const fallback = byId("clipboard-fallback");
    fallback.value = text;
    fallback.classList.remove("manual-copy");
    hint.textContent = "";

    if (navigator.clipboard && typeof navigator.clipboard.writeText === "function") {
      try {
        await navigator.clipboard.writeText(text);
        hint.textContent = "Kopyalandı / Copied";
        return;
      } catch (_) {
        // Plain HTTP origins commonly reject the asynchronous Clipboard API.
      }
    }

    let copied = false;
    try {
      fallback.focus({ preventScroll: true });
      fallback.select();
      copied = document.execCommand("copy");
      if (!copied) {
        fallback.classList.add("manual-copy");
        fallback.focus({ preventScroll: true });
        fallback.select();
        copied = document.execCommand("copy");
      }
    } catch (_) {
      copied = false;
    }
    if (copied) {
      hint.textContent = "Kopyalandı / Copied";
    } else {
      fallback.classList.add("manual-copy");
      fallback.focus({ preventScroll: true });
      fallback.select();
      hint.textContent = "Metin seçili: Ctrl+C / ⌘C ile kopyala. / Text selected: press Ctrl+C / ⌘C to copy.";
    }
  }

  byId("text-form").addEventListener("submit", (event) => {
    event.preventDefault();
    const text = byId("text-input").value;
    const error = byId("text-error");
    error.textContent = "";
    if (!text) {
      error.textContent = "Gönderilecek metin boş. / Enter text to send.";
      return;
    }
    if (new TextEncoder().encode(text).length > 65536) {
      error.textContent = "Metin 64 KiB sınırını aşıyor. / Text exceeds the 64 KiB limit.";
      return;
    }
    if (!state.socket || state.socket.readyState !== WebSocket.OPEN || !state.connected) {
      error.textContent = "Bağlantı yok. Yeniden eşleş. / Not connected. Pair again.";
      return;
    }
    try {
      state.socket.send(JSON.stringify({ type: "text", text }));
      appendMessage("Bu tarayıcı / This browser", text);
      byId("text-input").value = "";
    } catch (_) {
      error.textContent = "Mesaj gönderilemedi. / Could not send the message.";
    }
  });

  function showFilesEmpty(isEmpty) {
    byId("files-empty").hidden = !isEmpty;
  }

  async function refreshFiles() {
    if (!state.token) return;
    const token = state.token;
    byId("files-error").textContent = "";
    let response;
    try {
      response = await fetch("/api/files", {
        cache: "no-store",
        headers: { Authorization: `Bearer ${token}` },
      });
    } catch (_) {
      if (state.token === token) byId("files-error").textContent = "Paylaşılan dosyalar alınamadı. Telefon bağlantısını kontrol edip yeniden dene. / Could not load shared files. Check the phone connection and retry.";
      return;
    }
    if (state.token !== token) return;
    if (handleSessionInvalid(response.status, "Dosyaları görmek için yeniden eşleş. / Pair again to view shared files.", token)) return;
    if (!response.ok) {
      byId("files-error").textContent = `Paylaşılan dosyalar alınamadı (HTTP ${response.status}). / Could not load shared files (HTTP ${response.status}).`;
      return;
    }
    const body = await readJson(response);
    const files = Array.isArray(body.files) ? body.files : [];
    const list = byId("shared-file-list");
    list.replaceChildren();
    byId("zip-feedback").textContent = "";
    for (const file of files) {
      if (!file || typeof file.fileId !== "string") continue;
      const item = createElement("li", "shared-file-item");
      const topline = createElement("div", "file-topline");
      const name = createElement("span", "file-name", typeof file.fileName === "string" ? file.fileName : "Unnamed file");
      const size = createElement("span", "file-size", formatBytes(file.bytes));
      const actions = createElement("div", "item-actions");
      const download = createElement("button", "file-download", "İndir / Download");
      download.type = "button";
      download.addEventListener("click", () => downloadFile(file, download));
      topline.append(name, size);
      actions.append(download);
      item.append(topline, actions);
      list.append(item);
    }
    byId("zip-download").hidden = list.childElementCount < 2;
    byId("zip-download").disabled = !state.connected;
    showFilesEmpty(list.childElementCount === 0);
  }

  async function downloadZip() {
    const button = byId("zip-download");
    const feedback = byId("zip-feedback");
    if (!state.token || !state.connected) {
      feedback.textContent = "Telefon bağlantısı yok. Yeniden eşleşip tekrar dene. / Not connected to the phone. Pair again and retry.";
      return;
    }
    if (state.isPro !== true) {
      feedback.textContent = state.isPro === false
        ? "ZIP indirme Pro gerektirir. DropTab telefon uygulamasından yükselt; tarayıcıda satın alma yapılamaz. / ZIP downloads require Pro. Upgrade in the DropTab phone app; browser purchases are unavailable."
        : "Pro durumu doğrulanamadı. Yeniden dene; yükseltme telefonundaki DropTab uygulamasından yapılır. / Pro access could not be verified. Retry; upgrades are made in the DropTab phone app.";
      return;
    }
    const token = state.token;
    button.disabled = true;
    feedback.textContent = "ZIP bileti alınıyor… / Preparing ZIP download…";
    try {
      const response = await fetch("/api/files/zip-ticket", {
        method: "POST",
        cache: "no-store",
        headers: { Authorization: `Bearer ${token}` },
      });
      const body = await readJson(response);
      if (state.token !== token) return;
      if (handleSessionInvalid(response.status, "ZIP indirmek için yeniden eşleş. / Pair again to download the ZIP.", token)) return;
      if (response.status === 402) {
        state.isPro = false;
        byId("pro-status").textContent = "ZIP indirme Pro gerektirir. DropTab telefon uygulamasından yükselt; tarayıcıda satın alma yapılamaz. / ZIP downloads require Pro. Upgrade in the DropTab phone app; browser purchases are unavailable.";
        feedback.textContent = byId("pro-status").textContent;
        return;
      }
      if (!response.ok || typeof body.ticket !== "string" || !body.ticket) {
        feedback.textContent = `ZIP indirilemedi (HTTP ${response.status}). Lütfen tekrar dene. / Could not prepare ZIP download (HTTP ${response.status}). Please retry.`;
        return;
      }
      const url = new URL("/api/files/zip", window.location.origin);
      url.searchParams.set("ticket", body.ticket);
      const anchor = document.createElement("a");
      anchor.href = url.pathname + url.search;
      anchor.rel = "noreferrer";
      document.body.append(anchor);
      anchor.click();
      anchor.remove();
      feedback.textContent = "ZIP indirmesi başlatıldı / ZIP download started";
    } catch (_) {
      feedback.textContent = "ZIP indirilemedi; telefon bağlantısını kontrol edip tekrar dene. / ZIP download failed. Check the phone connection and retry.";
    } finally {
      if (button.isConnected) button.disabled = !state.connected;
    }
  }

  byId("zip-download").addEventListener("click", downloadZip);

  async function downloadFile(file, button) {
    const token = state.token;
    if (!token) return;
    button.disabled = true;
    const lockStartedAt = performance.now();
    const originalText = button.textContent;
    button.textContent = "Bilet alınıyor… / Preparing…";
    try {
      const response = await fetch(`/api/files/${encodeURIComponent(file.fileId)}/download-ticket`, {
        method: "POST",
        cache: "no-store",
        headers: { Authorization: `Bearer ${token}` },
      });
      const body = await readJson(response);
      if (state.token !== token) return;
      if (handleSessionInvalid(response.status, "Yeniden eşleşmen gerekiyor. / Please pair again.", token)) return;
      if (!response.ok || typeof body.ticket !== "string") {
        button.textContent = "İndirme başlatılamadı / Download failed";
        return;
      }
      const url = new URL(`/api/files/${encodeURIComponent(file.fileId)}`, window.location.origin);
      url.searchParams.set("ticket", body.ticket);
      const anchor = document.createElement("a");
      anchor.href = url.pathname + url.search;
      anchor.rel = "noreferrer";
      document.body.append(anchor);
      anchor.click();
      anchor.remove();
      button.textContent = "İndirme başladı / Download started";
      window.setTimeout(() => {
        if (button.isConnected) button.textContent = originalText;
      }, 2500);
    } catch (_) {
      button.textContent = "Ağ hatası / Network error";
    } finally {
      const remainingLockMs = Math.max(0, 1500 - (performance.now() - lockStartedAt));
      if (remainingLockMs > 0) {
        await new Promise((resolve) => window.setTimeout(resolve, remainingLockMs));
      }
      button.disabled = false;
      if (button.textContent === "Bilet alınıyor… / Preparing…") button.textContent = originalText;
    }
  }

  byId("refresh-files").addEventListener("click", refreshFiles);

  function normalizeRelativePath(path) {
    if (typeof path !== "string" || !path) return "";
    return path.replace(/\\/g, "/").split("/").filter((part) => part && part !== "." && part !== "..").join("/");
  }

  function addTransfer(file, relativePath = "") {
    if (!file || !state.token || !state.connected) return;
    const safePath = normalizeRelativePath(relativePath);
    const displayName = safePath || file.name || "unnamed_file";
    const item = createElement("li", "transfer-item");
    const topline = createElement("div", "transfer-topline");
    const name = createElement("span", "transfer-name", displayName);
    const size = createElement("span", "transfer-number", formatBytes(file.size));
    const track = createElement("div", "progress-track");
    const progress = createElement("div", "progress-value");
    const details = createElement("div", "transfer-details");
    const progressLabel = createElement("span", "mono", `0 B / ${formatBytes(file.size)}`);
    const speedLabel = createElement("span", "mono", "0 B/s · 0%");
    const status = createElement("p", "transfer-status", "Kuyrukta / Queued");
    const actions = createElement("div", "item-actions");
    track.append(progress);
    details.append(progressLabel, speedLabel);
    topline.append(name, size);
    item.append(topline, track, details, status, actions);
    byId("transfer-list").prepend(item);
    byId("transfer-empty").hidden = true;
    updateTransferCount();

    const transfer = { file, relativePath: safePath, item, progress, progressLabel, speedLabel, status, actions, xhr: null, startedAt: 0 };
    state.transfers.add(transfer);
    startUpload(transfer);
  }

  function updateTransferCount() {
    byId("transfer-count").textContent = String(byId("transfer-list").childElementCount);
    byId("transfer-empty").hidden = byId("transfer-list").childElementCount > 0;
  }

  function setTransferAction(transfer, label, action, danger) {
    transfer.actions.replaceChildren();
    if (!label) return;
    const button = createElement("button", `text-button${danger ? " danger-text" : ""}`, label);
    button.type = "button";
    button.addEventListener("click", action);
    transfer.actions.append(button);
  }

  function transferError(statusCode, networkError) {
    if (statusCode === 507) return "Telefonda yeterli alan yok. / Not enough space on the phone.";
    if (statusCode === 422) return "Aktarım bozuldu veya yarım kaldı. Yeniden dene. / Transfer was incomplete or corrupted. Retry.";
    if (statusCode === 401) return "Oturum kapandı. Yeniden eşleş. / Session closed. Pair again.";
    if (statusCode === 403) return "Klasör aktarımı Pro gerektirir. DropTab telefon uygulamasından yükselt. / Folder uploads require Pro. Upgrade in the DropTab phone app.";
    if (networkError) return "Ağ bağlantısı kesildi. Bağlantını kontrol edip yeniden dene. / Network lost. Check the connection and retry.";
    return `Aktarım başarısız (HTTP ${statusCode}). Yeniden dene. / Transfer failed (HTTP ${statusCode}). Retry.`;
  }

  function startUpload(transfer) {
    const token = state.token;
    if (!token || !state.connected) {
      transfer.status.className = "transfer-status error";
      transfer.status.textContent = "Bağlantı yok. Yeniden eşleş. / Not connected. Pair again.";
      setTransferAction(transfer, "Yeniden dene / Retry", () => startUpload(transfer), false);
      return;
    }
    if (transfer.relativePath && state.isPro !== true) {
      transfer.status.className = "transfer-status error";
      transfer.status.textContent = "Klasör aktarımı için Pro gerekir; yükseltme telefon uygulamasından yapılır. / Folder uploads require Pro; upgrade in the phone app.";
      setTransferAction(transfer, "Yeniden dene / Retry", () => startUpload(transfer), false);
      return;
    }
    transfer.status.className = "transfer-status";
    transfer.status.textContent = "Gönderiliyor / Uploading";
    transfer.startedAt = performance.now();
    const xhr = new XMLHttpRequest();
    transfer.xhr = xhr;
    try {
      xhr.open("POST", "/api/files/upload", true);
      xhr.setRequestHeader("Authorization", `Bearer ${token}`);
      xhr.setRequestHeader("X-File-Name", encodeURIComponent(transfer.file.name || "unnamed_file"));
      if (transfer.relativePath) xhr.setRequestHeader("X-File-Path", encodeURIComponent(transfer.relativePath));
      xhr.setRequestHeader("Content-Type", "application/octet-stream");
    } catch (_) {
      transfer.xhr = null;
      transfer.status.className = "transfer-status error";
      transfer.status.textContent = "Dosya adı veya göreli yol gönderilemedi. / Could not prepare the file name or relative path.";
      setTransferAction(transfer, "Yeniden dene / Retry", () => startUpload(transfer), false);
      return;
    }
    setTransferAction(transfer, "İptal / Cancel", () => xhr.abort(), true);

    xhr.upload.addEventListener("progress", (event) => {
      const total = event.lengthComputable ? event.total : transfer.file.size;
      const loaded = event.loaded;
      const percent = total > 0 ? Math.min(100, Math.floor((loaded / total) * 100)) : 0;
      const elapsedSeconds = Math.max(0.001, (performance.now() - transfer.startedAt) / 1000);
      const speed = Math.max(0, Math.floor(loaded / elapsedSeconds));
      transfer.progress.style.width = `${percent}%`;
      transfer.progressLabel.textContent = `${formatBytes(loaded)} / ${formatBytes(total)}`;
      transfer.speedLabel.textContent = `${formatBytes(speed)}/s · ${percent}%`;
    });

    xhr.addEventListener("load", () => {
      transfer.xhr = null;
      if (xhr.status >= 200 && xhr.status < 300) {
        transfer.progress.style.width = "100%";
        transfer.progressLabel.textContent = `${formatBytes(transfer.file.size)} / ${formatBytes(transfer.file.size)}`;
        transfer.speedLabel.textContent = "100%";
        transfer.status.className = "transfer-status success";
        transfer.status.textContent = "Aktarım tamamlandı / Transfer complete";
        setTransferAction(transfer, "Kuyruktan kaldır / Remove", () => removeTransfer(transfer), false);
        return;
      }
      const message = transferError(xhr.status, false);
      transfer.status.className = "transfer-status error";
      transfer.status.textContent = message;
      handleSessionInvalid(xhr.status, "Oturum kapandı; yeniden eşleşmen gerekiyor. / Session ended; pair again.", token);
      setTransferAction(transfer, "Yeniden dene / Retry", () => startUpload(transfer), false);
    });

    xhr.addEventListener("error", () => {
      transfer.xhr = null;
      transfer.status.className = "transfer-status error";
      transfer.status.textContent = transferError(0, true);
      setTransferAction(transfer, "Yeniden dene / Retry", () => startUpload(transfer), false);
    });

    xhr.addEventListener("abort", () => {
      transfer.xhr = null;
      transfer.status.className = "transfer-status";
      transfer.status.textContent = "İptal edildi / Cancelled";
      setTransferAction(transfer, "Yeniden dene / Retry", () => startUpload(transfer), false);
    });

    try {
      xhr.send(transfer.file);
    } catch (_) {
      transfer.xhr = null;
      transfer.status.className = "transfer-status error";
      transfer.status.textContent = transferError(0, true);
      setTransferAction(transfer, "Yeniden dene / Retry", () => startUpload(transfer), false);
    }
  }

  function removeTransfer(transfer) {
    if (transfer.xhr) transfer.xhr.abort();
    transfer.item.remove();
    state.transfers.delete(transfer);
    updateTransferCount();
  }

  function setUploadFeedback(message) {
    byId("upload-feedback").textContent = message || "";
  }

  function folderUpgradeMessage() {
    return "Klasör aktarımı DropTab Pro gerektirir. Yükseltmeyi telefonundaki DropTab uygulamasından yap; tarayıcıda satın alma yapılamaz. / Folder uploads require DropTab Pro. Upgrade in the DropTab phone app; purchases are not available in this browser.";
  }

  function folderUnavailableMessage() {
    return "Pro durumu doğrulanamıyor; klasör aktarımı kapalı. Pro durumunu yeniden dene. / Pro access could not be verified; folder uploads are disabled. Retry the Pro check.";
  }

  function acceptFiles(files) {
    if (!state.connected || !state.token) {
      setUploadFeedback("Telefon bağlantısı yok. Yeniden eşleşip tekrar dene. / Not connected to the phone. Pair again and retry.");
      filePicker.value = "";
      return;
    }
    for (const file of files) addTransfer(file);
    filePicker.value = "";
    setUploadFeedback("");
  }

  function clipboardTimestamp(date) {
    const pad = (value) => String(value).padStart(2, "0");
    return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}-${pad(date.getHours())}${pad(date.getMinutes())}`;
  }

  function clipboardFileName(file, timestamp, index, total) {
    const mimeType = (file.type || "").toLowerCase().split(";")[0];
    const mimeExtensions = {
      "image/jpeg": "jpg",
      "image/svg+xml": "svg",
      "image/tiff": "tif",
    };
    const mimeSubtype = mimeType.split("/")[1] || "";
    const originalExtension = (file.name || "").split(".").pop();
    const extension = mimeExtensions[mimeType] ||
      (/^[a-z0-9]+$/.test(mimeSubtype) ? mimeSubtype : "") ||
      (/^[a-z0-9]{1,10}$/i.test(originalExtension) && originalExtension !== file.name ? originalExtension.toLowerCase() : "bin");
    const suffix = total > 1 ? `-${index + 1}` : "";
    return `clipboard-${timestamp}${suffix}.${extension}`;
  }

  document.addEventListener("paste", (event) => {
    if (workspace.hidden) return;
    const activeElement = document.activeElement;
    if (activeElement && (
      activeElement.isContentEditable ||
      activeElement.tagName === "INPUT" ||
      activeElement.tagName === "TEXTAREA"
    )) return;

    const items = Array.from(event.clipboardData?.items || []);
    const files = items
      .filter((item) => item.kind === "file" || item.type.toLowerCase().startsWith("image/"))
      .map((item) => item.getAsFile())
      .filter(Boolean);
    if (!files.length) return;

    event.preventDefault();
    const timestamp = clipboardTimestamp(new Date());
    const namedFiles = files.map((file, index) => new File(
      [file],
      clipboardFileName(file, timestamp, index, files.length),
      { type: file.type, lastModified: Date.now() },
    ));
    acceptFiles(namedFiles);
  });

  function acceptFolderFiles(files) {
    if (!state.connected || !state.token) {
      setUploadFeedback("Telefon bağlantısı yok. Yeniden eşleşip tekrar dene. / Not connected to the phone. Pair again and retry.");
      folderPicker.value = "";
      return;
    }
    if (state.isPro !== true) {
      setUploadFeedback(state.isPro === false ? folderUpgradeMessage() : folderUnavailableMessage());
      folderPicker.value = "";
      return;
    }
    for (const file of files) {
      const relativePath = normalizeRelativePath(file.webkitRelativePath || "") || normalizeRelativePath(file.name);
      addTransfer(file, relativePath);
    }
    folderPicker.value = "";
    setUploadFeedback("");
  }

  function droppedFilesFromList(files) {
    return Array.from(files || []).map((file) => {
      const relativePath = normalizeRelativePath(file.webkitRelativePath || "");
      return { file, relativePath, isFolder: Boolean(relativePath) };
    });
  }

  function readEntryFile(entry) {
    return new Promise((resolve, reject) => {
      try {
        entry.file(resolve, reject);
      } catch (error) {
        reject(error);
      }
    });
  }

  function readDirectoryEntries(reader) {
    return new Promise((resolve, reject) => {
      const entries = [];
      const readBatch = () => {
        try {
          reader.readEntries((batch) => {
            if (!batch.length) {
              resolve(entries);
              return;
            }
            entries.push(...batch);
            readBatch();
          }, reject);
        } catch (error) {
          reject(error);
        }
      };
      readBatch();
    });
  }

  async function readEntryFiles(entry, parentPath = "") {
    if (entry.isFile) {
      const file = await readEntryFile(entry);
      const relativePath = normalizeRelativePath(parentPath ? `${parentPath}/${file.name}` : (file.webkitRelativePath || ""));
      return [{ file, relativePath, isFolder: Boolean(parentPath || relativePath) }];
    }
    if (!entry.isDirectory) return [];
    const directoryPath = normalizeRelativePath(parentPath ? `${parentPath}/${entry.name}` : entry.name);
    const children = await readDirectoryEntries(entry.createReader());
    const files = [];
    for (const child of children) files.push(...await readEntryFiles(child, directoryPath));
    return files;
  }

  function queueDroppedFiles(files, foldersBlocked, readFailed) {
    if (!state.connected || !state.token) {
      setUploadFeedback("Telefon bağlantısı kesildi; dosyalar kuyruğa alınmadı. Yeniden eşleşip tekrar dene. / Connection lost; files were not queued. Pair again and retry.");
      return;
    }
    let queued = 0;
    for (const item of files) {
      if (item.isFolder && state.isPro !== true) {
        foldersBlocked = true;
        continue;
      }
      addTransfer(item.file, item.isFolder ? item.relativePath || item.file.name : "");
      queued += 1;
    }
    if (foldersBlocked) {
      setUploadFeedback(state.isPro === false ? folderUpgradeMessage() : folderUnavailableMessage());
    } else if (readFailed) {
      setUploadFeedback("Bazı klasör dosyaları okunamadı; yeniden bırakmayı dene. / Some folder files could not be read. Try dropping the folder again.");
    } else if (queued > 0) {
      setUploadFeedback("");
    }
  }

  async function handleDrop(dataTransfer) {
    const entries = [];
    for (const item of Array.from(dataTransfer.items || [])) {
      if (item.kind !== "file" || typeof item.webkitGetAsEntry !== "function") continue;
      try {
        const entry = item.webkitGetAsEntry();
        if (entry) entries.push(entry);
      } catch (_) {
        // Fall back to the browser's FileList below.
      }
    }
    if (!entries.length) {
      queueDroppedFiles(droppedFilesFromList(dataTransfer.files), false, false);
      return;
    }

    const hasFolders = entries.some((entry) => entry.isDirectory);
    const files = [];
    let foldersBlocked = false;
    let readFailed = false;
    for (const entry of entries) {
      if (entry.isDirectory && state.isPro !== true) {
        foldersBlocked = true;
        continue;
      }
      try {
        files.push(...await readEntryFiles(entry));
      } catch (_) {
        readFailed = true;
      }
    }

    if (hasFolders && state.isPro === true && readFailed) {
      const fallbackFolderFiles = droppedFilesFromList(dataTransfer.files).filter((item) => item.isFolder);
      const knownPaths = new Set(files.map((item) => item.relativePath));
      for (const item of fallbackFolderFiles) {
        if (!knownPaths.has(item.relativePath)) files.push(item);
      }
    }
    queueDroppedFiles(files, foldersBlocked, readFailed);
  }

  dropZone.addEventListener("click", (event) => {
    if (event.target !== filePicker && state.connected) filePicker.click();
  });
  dropZone.addEventListener("keydown", (event) => {
    if ((event.key === "Enter" || event.key === " ") && state.connected) {
      event.preventDefault();
      filePicker.click();
    }
  });
  filePicker.addEventListener("change", () => acceptFiles(Array.from(filePicker.files || [])));
  folderPicker.addEventListener("change", () => acceptFolderFiles(Array.from(folderPicker.files || [])));
  folderPickerButton.addEventListener("click", () => {
    if (!state.connected) {
      setUploadFeedback("Telefon bağlantısı yok. Yeniden eşleşip tekrar dene. / Not connected to the phone. Pair again and retry.");
      return;
    }
    if (state.isPro !== true) {
      setUploadFeedback(state.isPro === false ? folderUpgradeMessage() : folderUnavailableMessage());
      return;
    }
    setUploadFeedback("");
    folderPicker.click();
  });
  byId("entitlement-retry").addEventListener("click", refreshEntitlement);
  ["dragenter", "dragover"].forEach((type) => dropZone.addEventListener(type, (event) => {
    event.preventDefault();
    if (state.connected) dropZone.classList.add("drag-over");
  }));
  ["dragleave", "drop"].forEach((type) => dropZone.addEventListener(type, (event) => {
    event.preventDefault();
    dropZone.classList.remove("drag-over");
  }));
  dropZone.addEventListener("drop", (event) => {
    if (state.connected && event.dataTransfer) void handleDrop(event.dataTransfer);
  });

  const themeToggle = byId("theme-toggle");
  const storedTheme = window.localStorage.getItem("droptab-theme");
  if (storedTheme === "light" || storedTheme === "dark") document.documentElement.dataset.theme = storedTheme;
  themeToggle.addEventListener("click", () => {
    const current = document.documentElement.dataset.theme || (window.matchMedia("(prefers-color-scheme: dark)").matches ? "dark" : "light");
    const next = current === "dark" ? "light" : "dark";
    document.documentElement.dataset.theme = next;
    window.localStorage.setItem("droptab-theme", next);
  });

  async function initializeSession() {
    clientLabelInput.value = browserLabel();
    byId("send-text").disabled = true;
    updateFeatureControls();
    showScreen("pairing");

    if (!qrPairToken) {
      const storedToken = readStoredSessionToken();
      if (storedToken) {
        state.token = storedToken;
        try {
          const response = await fetch("/api/session/me", {
            cache: "no-store",
            headers: { Authorization: `Bearer ${storedToken}` },
          });
          if (handleSessionInvalid(response.status, "Kaydedilmiş oturum sona erdi; yeniden eşleş. / Saved session expired; pair again.")) return;
          if (!response.ok) throw new Error(`HTTP ${response.status}`);
          const body = await readJson(response);
          state.sessionLabel = typeof body.clientLabel === "string" && body.clientLabel
            ? body.clientLabel
            : browserLabel();
          await enterWorkspace();
          return;
        } catch (_) {
          if (state.token === storedToken) state.token = null;
          setPairError("Kaydedilmiş oturum doğrulanamadı. Telefon sunucusunu kontrol et veya PIN ile eşleş. / Could not verify the saved session. Check the phone server or pair with a PIN.");
          pinInput.focus();
          return;
        }
      }
    }

    if (qrPairToken) {
      void beginPairing(clientLabelInput.value, { qrPairToken }).catch((error) => {
        setPairError(error instanceof Error ? error.message : "Ağ hatası. / Network error.");
        pinInput.focus();
      });
    } else {
      window.setTimeout(() => pinInput.focus(), 0);
    }
  }

  void initializeSession();
})();
