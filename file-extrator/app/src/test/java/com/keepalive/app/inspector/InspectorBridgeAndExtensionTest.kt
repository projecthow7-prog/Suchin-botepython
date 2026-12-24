package com.keepalive.app.inspector

import android.app.Application
import com.keepalive.app.browser.inspector.InspectorEvent
import com.keepalive.app.browser.inspector.InspectorMessageBridge
import com.keepalive.app.browser.inspector.NetworkLogEntry
import com.keepalive.app.browser.inspector.NetworkLogRingBuffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class InspectorBridgeAndExtensionTest {

    @Test
    fun testRingBufferRespectsCapacityCapAndRoundTrip() {
        val buffer = NetworkLogRingBuffer(capacity = 5)
        for (i in 1..12) {
            buffer.add(
                NetworkLogEntry(
                    requestId = "req-$i",
                    url = "https://api.example.com/v1/item/$i",
                    method = "GET",
                    resourceType = "xmlhttprequest",
                    statusCode = 200,
                    durationMs = i * 10L,
                    sizeBytes = i * 100L,
                    timestampMs = 1000L + i
                )
            )
        }

        assertEquals(5, buffer.size())
        val snap = buffer.snapshot()
        assertEquals("req-12", snap.first().requestId)
        assertEquals("req-8", snap.last().requestId)

        val serialized = buffer.serializeRecent(10)
        val deserialized = NetworkLogRingBuffer.deserializeList(serialized)
        assertEquals(5, deserialized.size)
        assertEquals("req-12", deserialized.first().requestId)
    }

    @Test
    fun testInspectorBridgeRedactsSecretsAndParsesOAuth() {
        val netPayload = JSONObject().apply {
            put("eventType", "network_log")
            put("requestId", "r-42")
            put("url", "https://colab.research.google.com/tun/m/ping")
            put("method", "POST")
            put("resourceType", "fetch")
            put("statusCode", 200)
            put("durationMs", 35)
            put("sizeBytes", 512)
            put("requestHeaders", JSONObject().apply {
                put("Authorization", "Bearer super-secret-token")
                put("Cookie", "SID=secret_cookie")
                put("Accept", "application/json")
            })
            put("responseHeaders", JSONObject().apply {
                put("Set-Cookie", "HSID=another_secret")
                put("Content-Type", "application/json")
            })
        }

        val parsedNet = InspectorMessageBridge.parseMessage(netPayload)
        assertTrue(parsedNet is InspectorEvent.Network)
        val entry = (parsedNet as InspectorEvent.Network).entry
        assertEquals("[REDACTED]", entry.requestHeaders["Authorization"])
        assertEquals("[REDACTED]", entry.requestHeaders["Cookie"])
        assertEquals("application/json", entry.requestHeaders["Accept"])
        assertEquals("[REDACTED]", entry.responseHeaders["Set-Cookie"])

        val oauthPayload = JSONObject().apply {
            put("eventType", "google_oauth")
            put("targetDomain", "Kaggle.com")
            put("loginUrl", "https://accounts.google.com/o/oauth2/v2/auth?client_id=123&password=never")
            put("accountLabel", "researcher@example.com")
            put("timestampMs", 9999L)
        }
        val parsedOAuth = InspectorMessageBridge.parseMessage(oauthPayload)
        assertTrue(parsedOAuth is InspectorEvent.GoogleOAuth)
        val ev = (parsedOAuth as InspectorEvent.GoogleOAuth).event
        assertEquals("kaggle.com", ev.targetDomain)
        assertEquals("https://accounts.google.com/o/oauth2/v2/auth", ev.loginUrl)
        assertEquals("researcher@example.com", ev.accountLabel)

        val navDetected = InspectorMessageBridge.detectGoogleOAuthFromNavigation(
            url = "https://accounts.google.com/o/oauth2/auth?redirect_uri=https%3A%2F%2Fcolab.research.google.com%2Fcallback&login_hint=user%40gmail.com"
        )
        assertNotNull(navDetected)
        assertEquals("colab.research.google.com", navDetected?.targetDomain)
        assertEquals("user@gmail.com", navDetected?.accountLabel)

        assertNull(InspectorMessageBridge.detectGoogleOAuthFromNavigation("https://example.com/login"))
    }
}
