package com.tvcam.overlay.data

import com.tvcam.overlay.model.CameraItem
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder

object Go2RtcClient {

    private const val CONNECT_TIMEOUT_MS = 4000
    private const val READ_TIMEOUT_MS = 5000

    fun normalizeBaseUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return "http://127.0.0.1:1984"
        return if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "http://$trimmed"
        }
    }

    fun buildRtspUrl(baseUrl: String, streamName: String, rtspPort: Int = 8554): String {
        val normalized = normalizeBaseUrl(baseUrl)
        val uri = URI.create(normalized)
        val host = uri.host ?: "127.0.0.1"
        val encodedStream = URLEncoder.encode(streamName, "UTF-8").replace("+", "%20")
        return "rtsp://$host:$rtspPort/$encodedStream"
    }

    fun parseStreamsJson(jsonText: String, baseUrl: String, rtspPort: Int = 8554): List<CameraItem> {
        val root = JSONObject(jsonText)
        val names = mutableListOf<String>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val key = keys.next().trim()
            if (key.isNotEmpty()) {
                names.add(key)
            }
        }
        names.sort()
        return names.map { name ->
            CameraItem(
                id = "go2rtc:$name",
                name = name,
                rtspUrl = buildRtspUrl(baseUrl, name, rtspPort),
                sourceType = "go2rtc"
            )
        }
    }

    fun fetchStreams(baseUrl: String, rtspPort: Int = 8554): Result<List<CameraItem>> {
        return runCatching {
            val normalized = normalizeBaseUrl(baseUrl)
            val body = httpRequest("GET", "$normalized/api/streams")
            parseStreamsJson(body, normalized, rtspPort)
        }
    }

    fun checkHealth(baseUrl: String): Boolean {
        return runCatching {
            val normalized = normalizeBaseUrl(baseUrl)
            httpRequest("GET", "$normalized/api")
            true
        }.getOrDefault(false)
    }

    fun putStream(baseUrl: String, name: String, src: String): Result<Unit> {
        return runCatching {
            val normalized = normalizeBaseUrl(baseUrl)
            val encName = URLEncoder.encode(name.trim(), "UTF-8")
            val encSrc = URLEncoder.encode(src.trim(), "UTF-8")
            httpRequest("PUT", "$normalized/api/streams?name=$encName&src=$encSrc")
            Unit
        }
    }

    fun deleteStream(baseUrl: String, name: String): Result<Unit> {
        return runCatching {
            val normalized = normalizeBaseUrl(baseUrl)
            val encName = URLEncoder.encode(name.trim(), "UTF-8")
            httpRequest("DELETE", "$normalized/api/streams?src=$encName")
            Unit
        }
    }

    private fun httpRequest(method: String, urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = if (stream != null) {
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            } else {
                ""
            }
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code: $text")
            }
            return text
        } finally {
            conn.disconnect()
        }
    }
}
