(() => {
  const nativeApp = "browser";
  let lastReport = "";
  let reportTimer = null;
  let requestPort = null;
  let authCheckAt = 0;
  let authCheckUrl = "";
  let authCheckResult = null;
  let authCheckPromise = null;

  function send(port, message) {
    if (!port) return false;
    try {
      port.postMessage(message);
      return true;
    } catch (error) {
      return false;
    }
  }

  function visibleText() {
    return (document.body?.innerText || "").slice(0, 20000);
  }

  function googleEmail() {
    const selected = document.querySelector(
      '[aria-current="true"][data-identifier], [data-email], [data-identifier][aria-selected="true"]'
    );
    const selectedEmail = selected?.getAttribute("data-identifier") ||
      selected?.getAttribute("data-email");
    if (selectedEmail && selectedEmail.includes("@")) return selectedEmail;
    const emailMatch = visibleText().match(/[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}/i);
    return emailMatch ? emailMatch[0] : null;
  }

  function isClaudeLoginPage() {
    return /^\/(login|log-in|sign-in|signup|register)(\/|$)/i.test(location.pathname);
  }

  function claudeSignedIn() {
    if (location.hostname !== "claude.ai" && !location.hostname.endsWith(".claude.ai")) return false;
    if (isClaudeLoginPage()) return false;
    if (document.querySelector('input[type="password"], form[action*="login"]')) return false;
    return Boolean(document.querySelector(
      '[data-testid*="user-menu"], [data-testid*="conversation"], [data-testid*="chat-input"], textarea, [contenteditable="true"]'
    ));
  }

  async function verifyClaudeLogin() {
    const now = Date.now();
    if (authCheckUrl !== location.href) {
      authCheckUrl = location.href;
      authCheckAt = 0;
    }
    if (authCheckPromise) return authCheckPromise;
    if (authCheckAt && now - authCheckAt < 15000) return authCheckResult;
    authCheckAt = now;
    authCheckPromise = (async () => {
      try {
        const response = await fetch(new URL("/api/organizations", location.origin), {
          credentials: "include",
          cache: "no-store",
          headers: { "Accept": "application/json" }
        });
        if (response.status === 401) return false;
        if (!response.ok) return null;
        const finalUrl = new URL(response.url);
        if (/^\/(login|log-in|sign-in)(\/|$)/i.test(finalUrl.pathname)) return false;
        const organizations = await response.json();
        return Array.isArray(organizations) ? true : null;
      } catch (error) {
        return null;
      }
    })();
    try {
      authCheckResult = await authCheckPromise;
      return authCheckResult;
    } finally {
      authCheckAt = Date.now();
      authCheckPromise = null;
    }
  }

  function ensureRequestPort() {
    if (requestPort) return requestPort;
    try {
      requestPort = browser.runtime.connectNative(nativeApp);
      requestPort.onMessage.addListener((message) => {
        if (message?.type !== "request") return;
        runClaudeRequest(message, requestPort);
      });
      requestPort.onDisconnect.addListener(() => { requestPort = null; });
      send(requestPort, { type: "ready", signedIn: claudeSignedIn(), url: location.href });
    } catch (error) {
      requestPort = null;
    }
    return requestPort;
  }

  async function runClaudeRequest(message, port) {
    const id = String(message.id || "");
    if (!id || !/^\/api\//.test(message.path || "")) {
      send(port, { type: "response-error", id, message: "Invalid Claude API path" });
      return;
    }
    try {
      const method = String(message.method || "GET").toUpperCase();
      if (!["GET", "POST", "DELETE"].includes(method)) throw new Error("Unsupported request method");
      const response = await fetch(new URL(message.path, location.origin).toString(), {
        method,
        credentials: "include",
        cache: "no-store",
        headers: { "Accept": "application/json, text/event-stream", "Content-Type": "application/json" },
        body: message.body == null ? undefined : JSON.stringify(message.body)
      });
      const retryAfter = response.headers.get("retry-after");
      const retryAfterMs = retryAfter && Number(retryAfter) > 0 ? Number(retryAfter) * 1000 : 0;
      send(port, { type: "response-start", id, status: response.status, retryAfterMs });
      if (!response.body) {
        const text = await response.text();
        if (text) send(port, { type: "response-chunk", id, data: text });
      } else {
        const reader = response.body.getReader();
        const decoder = new TextDecoder();
        while (true) {
          const { value, done } = await reader.read();
          if (done) break;
          const data = decoder.decode(value, { stream: true });
          if (data) send(port, { type: "response-chunk", id, data });
        }
        const tail = decoder.decode();
        if (tail) send(port, { type: "response-chunk", id, data: tail });
      }
      send(port, { type: "response-done", id });
    } catch (error) {
      send(port, { type: "response-error", id, message: String(error?.message || error) });
    }
  }

  async function report() {
    const host = location.hostname.toLowerCase();
    const isGoogle = host === "accounts.google.com";
    const isClaude = host === "claude.ai" || host.endsWith(".claude.ai");
    if (!isGoogle && !isClaude) return;

    let signedIn = false;
    let loginVerified = false;
    if (isClaude) {
      const authState = await verifyClaudeLogin();
      loginVerified = authState !== null;
      signedIn = loginVerified ? authState : claudeSignedIn();
      const port = ensureRequestPort();
      if (port) send(port, { type: "ready", signedIn, loginVerified, url: location.href });
      // An unverified "not signed in" usually means the page is still loading.
      // Keep the saved state instead of clearing a working login.
      if (!loginVerified && !signedIn) return;
    }
    const email = isGoogle ? googleEmail() : null;
    if (isGoogle && !email) return;
    const reportData = {
      type: "identity",
      host,
      email,
      claudeLoggedIn: signedIn,
      loginVerified,
      url: location.href,
      title: document.title
    };
    // Only report when the meaningful state changes; page titles and URLs
    // change constantly and would otherwise spam the app.
    const reportKey = [host, email || "", signedIn ? "in" : "out", loginVerified ? "verified" : "unknown"].join("|");
    if (reportKey === lastReport) return;
    lastReport = reportKey;
    browser.runtime.sendNativeMessage(nativeApp, reportData).catch(() => {});
  }

  function scheduleReport() {
    if (reportTimer) clearTimeout(reportTimer);
    reportTimer = setTimeout(() => { report(); }, 1200);
  }

  const observer = new MutationObserver(scheduleReport);
  observer.observe(document.documentElement, { subtree: true, childList: true });
  window.addEventListener("pageshow", scheduleReport, true);
  window.addEventListener("popstate", scheduleReport, true);
  // Re-check the session when the page becomes visible again, so a stale
  // saved state cannot outlive an actual sign-in or sign-out.
  document.addEventListener("visibilitychange", () => {
    if (document.hidden) return;
    authCheckAt = 0;
    scheduleReport();
  });
  scheduleReport();
})();
