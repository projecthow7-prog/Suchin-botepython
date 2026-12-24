package com.keepalive.app.browser.inspector

import org.json.JSONObject
import java.net.URI

sealed class InspectorEvent {
    data class Network(val entry: NetworkLogEntry) : InspectorEvent()
    data class GoogleOAuth(val event: GoogleOAuthEvent) : InspectorEvent()
    data object Ignored : InspectorEvent()
}

object InspectorMessageBridge {

    private val REDACTED_HEADERS = setOf(
        "authorization",
        "cookie",
        "set-cookie",
        "proxy-authorization"
    )

    fun parseMessage(rawMessage: Any?): InspectorEvent {
        val json = when (rawMessage) {
            is JSONObject -> rawMessage
            is String -> runCatching { JSONObject(rawMessage) }.getOrNull()
            else -> null
        } ?: return InspectorEvent.Ignored

        return when (json.optString("eventType", "")) {
            "network_log" -> {
                val rawEntry = NetworkLogEntry.fromJson(json)
                val sanitizedEntry = rawEntry.copy(
                    requestHeaders = redactHeaders(rawEntry.requestHeaders),
                    responseHeaders = redactHeaders(rawEntry.responseHeaders)
                )
                InspectorEvent.Network(sanitizedEntry)
            }
            "google_oauth" -> {
                val targetDomain = json.optString("targetDomain", "").trim().lowercase()
                if (targetDomain.isBlank()) {
                    InspectorEvent.Ignored
                } else {
                    InspectorEvent.GoogleOAuth(
                        GoogleOAuthEvent(
                            targetDomain = targetDomain,
                            loginUrl = stripSensitiveQueryParams(json.optString("loginUrl", "")),
                            accountLabel = json.optString("accountLabel", "Google Account")
                                .trim()
                                .ifBlank { "Google Account" }
                                .take(128),
                            timestampMs = json.optLong("timestampMs", System.currentTimeMillis())
                        )
                    )
                }
            }
            else -> InspectorEvent.Ignored
        }
    }

    fun detectGoogleOAuthFromNavigation(url: String, referrerUrl: String? = null): GoogleOAuthEvent? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val host = uri.host?.lowercase() ?: return null
        if (host != "accounts.google.com") return null

        val path = uri.path?.lowercase() ?: ""
        val isAuthPath = path.contains("/o/oauth2") ||
            path.contains("/signin") ||
            path.contains("/v3/signin") ||
            path.contains("/gsi/") ||
            path.contains("/servicelogin")
        if (!isAuthPath) return null

        val params = parseQueryParams(uri.rawQuery)
        val candidateTarget = params["redirect_uri"]
            ?: params["continue"]
            ?: params["service_url"]
            ?: referrerUrl
            ?: ""

        var targetDomain = extractHost(candidateTarget)
        if (targetDomain.isBlank() || targetDomain == "accounts.google.com") {
            val origin = params["origin"] ?: params["hd"] ?: ""
            targetDomain = if (origin.contains("://")) extractHost(origin) else origin.lowercase()
        }
        if (targetDomain.isBlank()) {
            targetDomain = "accounts.google.com"
        }

        val accountLabel = (params["login_hint"] ?: params["Email"] ?: params["authuser"] ?: "Google Account")
            .trim()
            .ifBlank { "Google Account" }
            .take(128)

        return GoogleOAuthEvent(
            targetDomain = targetDomain,
            loginUrl = "${uri.scheme ?: "https"}://$host${uri.path.orEmpty()}",
            accountLabel = accountLabel,
            timestampMs = System.currentTimeMillis()
        )
    }

    fun redactHeaders(headers: Map<String, String>): Map<String, String> {
        if (headers.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>(headers.size)
        for ((k, v) in headers) {
            if (k.lowercase() in REDACTED_HEADERS) {
                out[k] = "[REDACTED]"
            } else {
                out[k] = v.take(256)
            }
        }
        return out
    }

    private fun stripSensitiveQueryParams(url: String): String {
        val uri = runCatching { URI(url) }.getOrNull() ?: return url.take(256)
        val scheme = uri.scheme ?: "https"
        val host = uri.host ?: return url.take(256)
        return "$scheme://$host${uri.path.orEmpty()}"
    }

    private fun extractHost(rawUrl: String): String {
        if (rawUrl.isBlank()) return ""
        return runCatching { URI(rawUrl).host?.lowercase().orEmpty() }.getOrDefault("")
    }

    private fun parseQueryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val key = java.net.URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val value = java.net.URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                map[key] = value
            }
        }
        return map
    }
}
