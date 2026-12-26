package com.tvcam.overlay.data

import com.tvcam.overlay.model.CameraItem
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder

object Go2RtcClient {

    private const val CONNECT_TIMEOUT_MS = 4000
    private const val READ_TIMEOUT_MS = 5000
    private const val BASE64_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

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

    fun fetchStreams(
        baseUrl: String,
        rtspPort: Int = 8554,
        username: String = "",
        password: String = ""
    ): Result<List<CameraItem>> {
        return runCatching {
            val normalized = normalizeBaseUrl(baseUrl)
            val body = httpRequest("GET", "$normalized/api/streams", username, password)
            parseStreamsJson(body, normalized, rtspPort)
        }
    }

    fun checkHealth(
        baseUrl: String,
        username: String = "",
        password: String = ""
    ): Boolean {
        return runCatching {
            val normalized = normalizeBaseUrl(baseUrl)
            httpRequest("GET", "$normalized/api", username, password)
            true
        }.getOrDefault(false)
    }

    fun putStream(
        baseUrl: String,
        name: String,
        src: String,
        username: String = "",
        password: String = ""
    ): Result<Unit> {
        return runCatching {
            val normalized = normalizeBaseUrl(baseUrl)
            val encName = URLEncoder.encode(name.trim(), "UTF-8")
            val encSrc = URLEncoder.encode(src.trim(), "UTF-8")
            httpRequest("PUT", "$normalized/api/streams?name=$encName&src=$encSrc", username, password)
            Unit
        }
    }

    fun deleteStream(
        baseUrl: String,
        name: String,
        username: String = "",
        password: String = ""
    ): Result<Unit> {
        return runCatching {
            val normalized = normalizeBaseUrl(baseUrl)
            val encName = URLEncoder.encode(name.trim(), "UTF-8")
            httpRequest("DELETE", "$normalized/api/streams?src=$encName", username, password)
            Unit
        }
    }

    internal fun resolveRequestUrlAndAuth(
        urlStr: String,
        username: String = "",
        password: String = ""
    ): Pair<String, String?> {
        val uri = try {
            URI.create(urlStr)
        } catch (_: Exception) {
            return urlStr to buildBasicAuthHeader(username, password)
        }

        val rawUserInfo = uri.rawUserInfo
        val cleanUrl = if (!rawUserInfo.isNullOrEmpty() && !uri.host.isNullOrEmpty()) {
            val scheme = uri.scheme ?: "http"
            val hostPart = if (uri.host.contains(':') && !uri.host.startsWith("[")) {
                "[${uri.host}]"
            } else {
                uri.host
            }
            val portPart = if (uri.port > 0) ":${uri.port}" else ""
            val pathPart = uri.rawPath.orEmpty()
            val queryPart = uri.rawQuery?.let { "?$it" }.orEmpty()
            "$scheme://$hostPart$portPart$pathPart$queryPart"
        } else {
            urlStr
        }

        val explicitAuth = buildBasicAuthHeader(username, password)
        if (explicitAuth != null) {
            return cleanUrl to explicitAuth
        }

        val urlAuth = rawUserInfo?.takeIf { it.isNotEmpty() }?.let { raw ->
            val colonIdx = raw.indexOf(':')
            val u = if (colonIdx >= 0) decodeUrlPart(raw.substring(0, colonIdx)) else decodeUrlPart(raw)
            val p = if (colonIdx >= 0) decodeUrlPart(raw.substring(colonIdx + 1)) else ""
            buildBasicAuthHeader(u, p)
        }
        return cleanUrl to urlAuth
    }

    private fun buildBasicAuthHeader(username: String, password: String): String? {
        if (username.isEmpty() && password.isEmpty()) return null
        val token = encodeBase64("$username:$password".toByteArray(Charsets.UTF_8))
        return "Basic $token"
    }

    private fun decodeUrlPart(raw: String): String {
        return try {
            URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")
        } catch (_: Exception) {
            raw
        }
    }

    internal fun encodeBase64(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val sb = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val hasB1 = i + 1 < bytes.size
            val hasB2 = i + 2 < bytes.size
            val b1 = if (hasB1) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) bytes[i + 2].toInt() and 0xFF else 0

            sb.append(BASE64_CHARS[b0 ushr 2])
            sb.append(BASE64_CHARS[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            sb.append(if (hasB1) BASE64_CHARS[((b1 and 0x0F) shl 2) or (b2 ushr 6)] else '=')
            sb.append(if (hasB2) BASE64_CHARS[b2 and 0x3F] else '=')
            i += 3
        }
        return sb.toString()
    }

    private fun httpRequest(
        method: String,
        urlStr: String,
        username: String = "",
        password: String = ""
    ): String {
        val (cleanUrl, authHeader) = resolveRequestUrlAndAuth(urlStr, username, password)
        val conn = (URL(cleanUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Accept", "application/json")
            if (authHeader != null) {
                setRequestProperty("Authorization", authHeader)
            }
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = if (stream != null) {
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            } else {
                ""
            }
            if (code == HttpURLConnection.HTTP_UNAUTHORIZED) {
                throw IllegalStateException("HTTP 401（go2rtc 接口需要认证，请在手机「设置→数据源」填写账号密码；仅用自定义 RTSP 可留空 NAS 地址）")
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
