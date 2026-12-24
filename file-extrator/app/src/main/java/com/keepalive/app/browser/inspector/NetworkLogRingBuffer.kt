package com.keepalive.app.browser.inspector

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class NetworkLogEntry(
    val requestId: String,
    val url: String,
    val method: String,
    val resourceType: String,
    val statusCode: Int,
    val durationMs: Long,
    val sizeBytes: Long,
    val requestHeaders: Map<String, String> = emptyMap(),
    val responseHeaders: Map<String, String> = emptyMap(),
    val error: String = "",
    val timestampMs: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject {
        return JSONObject().apply {
            put("requestId", requestId)
            put("url", url)
            put("method", method)
            put("resourceType", resourceType)
            put("statusCode", statusCode)
            put("durationMs", durationMs)
            put("sizeBytes", sizeBytes)
            put("error", error)
            put("timestampMs", timestampMs)
            put("requestHeaders", JSONObject(requestHeaders))
            put("responseHeaders", JSONObject(responseHeaders))
        }
    }

    companion object {
        fun fromJson(obj: JSONObject): NetworkLogEntry {
            return NetworkLogEntry(
                requestId = obj.optString("requestId", ""),
                url = obj.optString("url", ""),
                method = obj.optString("method", "GET"),
                resourceType = obj.optString("resourceType", "other"),
                statusCode = obj.optInt("statusCode", 0),
                durationMs = obj.optLong("durationMs", 0L),
                sizeBytes = obj.optLong("sizeBytes", 0L),
                requestHeaders = jsonObjectToMap(obj.optJSONObject("requestHeaders")),
                responseHeaders = jsonObjectToMap(obj.optJSONObject("responseHeaders")),
                error = obj.optString("error", ""),
                timestampMs = obj.optLong("timestampMs", System.currentTimeMillis())
            )
        }

        private fun jsonObjectToMap(obj: JSONObject?): Map<String, String> {
            if (obj == null) return emptyMap()
            val map = LinkedHashMap<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                map[key] = obj.optString(key, "")
            }
            return map
        }
    }
}

data class GoogleOAuthEvent(
    val targetDomain: String,
    val loginUrl: String,
    val accountLabel: String,
    val timestampMs: Long = System.currentTimeMillis()
)

class NetworkLogRingBuffer(val capacity: Int = DEFAULT_CAPACITY) {

    init {
        require(capacity > 0) { "Ring buffer capacity must be positive" }
    }

    private val lock = Any()
    private val deque = ArrayDeque<NetworkLogEntry>(capacity)
    private val _entries = MutableStateFlow<List<NetworkLogEntry>>(emptyList())
    val entries: StateFlow<List<NetworkLogEntry>> = _entries.asStateFlow()

    fun add(entry: NetworkLogEntry) {
        val snapshot: List<NetworkLogEntry>
        synchronized(lock) {
            if (deque.size >= capacity) {
                deque.removeFirst()
            }
            deque.addLast(entry)
            snapshot = deque.toList().asReversed()
        }
        _entries.value = snapshot
    }

    fun snapshot(): List<NetworkLogEntry> {
        synchronized(lock) {
            return deque.toList().asReversed()
        }
    }

    fun size(): Int {
        synchronized(lock) {
            return deque.size
        }
    }

    fun clear() {
        synchronized(lock) {
            deque.clear()
        }
        _entries.value = emptyList()
    }

    fun serializeRecent(limit: Int = 100): String {
        val list = snapshot().take(limit)
        val arr = JSONArray()
        for (entry in list) {
            arr.put(entry.toJson())
        }
        return arr.toString()
    }

    companion object {
        const val DEFAULT_CAPACITY = 250

        fun deserializeList(json: String): List<NetworkLogEntry> {
            if (json.isBlank()) return emptyList()
            return try {
                val arr = JSONArray(json)
                buildList(arr.length()) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        add(NetworkLogEntry.fromJson(obj))
                    }
                }
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
}
