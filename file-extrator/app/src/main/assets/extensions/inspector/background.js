"use strict";

const NATIVE_APP_ID = "keepalive_inspector";
const MAX_TRACKED_INFLIGHT = 500;
const inflightRequests = new Map();

function safeEmit(payload) {
  try {
    if (typeof browser !== "undefined" && browser.runtime && typeof browser.runtime.sendNativeMessage === "function") {
      browser.runtime.sendNativeMessage(NATIVE_APP_ID, payload).catch(() => {});
    }
  } catch (_) {
    // Native listener may be temporarily detached during startup
  }
}

function pruneInflightIfNeeded() {
  if (inflightRequests.size <= MAX_TRACKED_INFLIGHT) {
    return;
  }
  const oldestKey = inflightRequests.keys().next().value;
  if (oldestKey !== undefined) {
    inflightRequests.delete(oldestKey);
  }
}

function sanitizeHeaders(headers) {
  if (!Array.isArray(headers)) {
    return {};
  }
  const result = {};
  for (const h of headers) {
    if (!h || !h.name) continue;
    const lower = h.name.toLowerCase();
    // Never forward credentials, cookies, or authorization tokens
    if (lower === "authorization" || lower === "cookie" || lower === "set-cookie" || lower === "proxy-authorization") {
      result[h.name] = "[REDACTED]";
    } else {
      result[h.name] = typeof h.value === "string" ? h.value.slice(0, 256) : "";
    }
  }
  return result;
}

function extractDomainFromUrl(rawUrl) {
  try {
    const parsed = new URL(rawUrl);
    return parsed.hostname.toLowerCase();
  } catch (_) {
    return "";
  }
}

function detectGoogleOAuthEvent(rawUrl, initiatorUrl) {
  try {
    const parsed = new URL(rawUrl);
    const host = parsed.hostname.toLowerCase();
    if (host !== "accounts.google.com") {
      return null;
    }

    const path = parsed.pathname.toLowerCase();
    const isOAuthOrSignIn =
      path.includes("/o/oauth2") ||
      path.includes("/signin") ||
      path.includes("/v3/signin") ||
      path.includes("/gsi/") ||
      path.includes("/ServiceLogin".toLowerCase());

    if (!isOAuthOrSignIn) {
      return null;
    }

    const params = parsed.searchParams;
    const candidateTargetUrl =
      params.get("redirect_uri") ||
      params.get("continue") ||
      params.get("service_url") ||
      initiatorUrl ||
      "";

    let targetDomain = extractDomainFromUrl(candidateTargetUrl);
    if (!targetDomain || targetDomain === "accounts.google.com") {
      const originParam = params.get("origin") || params.get("hd") || "";
      targetDomain = originParam.includes("://") ? extractDomainFromUrl(originParam) : originParam.toLowerCase();
    }
    if (!targetDomain) {
      targetDomain = "accounts.google.com";
    }

    const accountLabel =
      params.get("login_hint") ||
      params.get("Email") ||
      params.get("authuser") ||
      "Google Account";

    return {
      eventType: "google_oauth",
      targetDomain: targetDomain,
      loginUrl: `${parsed.origin}${parsed.pathname}`,
      accountLabel: String(accountLabel).slice(0, 128),
      timestampMs: Date.now()
    };
  } catch (_) {
    return null;
  }
}

function handleBeforeRequest(details) {
  pruneInflightIfNeeded();
  const entry = {
    requestId: String(details.requestId || ""),
    url: String(details.url || ""),
    method: String(details.method || "GET"),
    resourceType: String(details.type || "other"),
    tabId: typeof details.tabId === "number" ? details.tabId : -1,
    startTimeMs: typeof details.timeStamp === "number" ? Math.round(details.timeStamp) : Date.now(),
    requestHeaders: {}
  };
  inflightRequests.set(entry.requestId, entry);

  const oauthEvent = detectGoogleOAuthEvent(entry.url, details.originUrl || details.documentUrl || "");
  if (oauthEvent) {
    safeEmit(oauthEvent);
  }
  return {};
}

function handleSendHeaders(details) {
  const reqId = String(details.requestId || "");
  const existing = inflightRequests.get(reqId);
  if (existing) {
    existing.requestHeaders = sanitizeHeaders(details.requestHeaders);
  }
}

function handleCompleted(details) {
  const reqId = String(details.requestId || "");
  const existing = inflightRequests.get(reqId);
  inflightRequests.delete(reqId);

  const endMs = typeof details.timeStamp === "number" ? Math.round(details.timeStamp) : Date.now();
  const startMs = existing ? existing.startTimeMs : endMs;
  const durationMs = Math.max(0, endMs - startMs);
  const responseHeaders = sanitizeHeaders(details.responseHeaders);

  let contentLength = 0;
  for (const key of Object.keys(responseHeaders)) {
    if (key.toLowerCase() === "content-length") {
      const parsedLen = parseInt(responseHeaders[key], 10);
      if (!Number.isNaN(parsedLen) && parsedLen >= 0) {
        contentLength = parsedLen;
      }
      break;
    }
  }

  safeEmit({
    eventType: "network_log",
    requestId: reqId,
    url: String(details.url || (existing ? existing.url : "")),
    method: String(details.method || (existing ? existing.method : "GET")),
    resourceType: String(details.type || (existing ? existing.resourceType : "other")),
    statusCode: typeof details.statusCode === "number" ? details.statusCode : 0,
    durationMs: durationMs,
    sizeBytes: contentLength,
    requestHeaders: existing ? existing.requestHeaders : {},
    responseHeaders: responseHeaders,
    error: "",
    timestampMs: endMs
  });
}

function handleErrorOccurred(details) {
  const reqId = String(details.requestId || "");
  const existing = inflightRequests.get(reqId);
  inflightRequests.delete(reqId);

  const endMs = typeof details.timeStamp === "number" ? Math.round(details.timeStamp) : Date.now();
  const startMs = existing ? existing.startTimeMs : endMs;
  const durationMs = Math.max(0, endMs - startMs);

  safeEmit({
    eventType: "network_log",
    requestId: reqId,
    url: String(details.url || (existing ? existing.url : "")),
    method: String(details.method || (existing ? existing.method : "GET")),
    resourceType: String(details.type || (existing ? existing.resourceType : "other")),
    statusCode: -1,
    durationMs: durationMs,
    sizeBytes: 0,
    requestHeaders: existing ? existing.requestHeaders : {},
    responseHeaders: {},
    error: String(details.error || "Network error"),
    timestampMs: endMs
  });
}

if (typeof browser !== "undefined" && browser.webRequest) {
  const filter = { urls: ["<all_urls>"] };
  browser.webRequest.onBeforeRequest.addListener(handleBeforeRequest, filter);
  browser.webRequest.onSendHeaders.addListener(handleSendHeaders, filter, ["requestHeaders"]);
  browser.webRequest.onCompleted.addListener(handleCompleted, filter, ["responseHeaders"]);
  browser.webRequest.onErrorOccurred.addListener(handleErrorOccurred, filter);
}

if (typeof module !== "undefined" && module.exports) {
  module.exports = {
    sanitizeHeaders,
    extractDomainFromUrl,
    detectGoogleOAuthEvent,
    handleBeforeRequest,
    handleSendHeaders,
    handleCompleted,
    handleErrorOccurred
  };
}
