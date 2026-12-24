package com.tvcam.overlay.motion

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Base64
import com.tvcam.overlay.model.AudioMonitorConfig
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 轻量级纯本地 RTSP 音频监测器：
 * 仅 SETUP RTSP 流中的 audio track（不拉取视频帧），原生解码 Opus / PCMA / PCMU / AAC 为 PCM，
 * 实时计算声音响度（0..100）并识别娃叫声与持续发声事件。
 */
class RtspAudioMonitor(
    private val configProvider: () -> AudioMonitorConfig,
    private val onSoundAlert: (level: Int) -> Unit,
    private val onSustainedSound: (level: Int, durationSec: Int) -> Unit
) {

    private val analyzer = AudioLevelAnalyzer()
    @Volatile
    private var running = false
    @Volatile
    private var currentUrl: String? = null
    @Volatile
    private var workerThread: Thread? = null
    @Volatile
    private var activeSocket: Socket? = null

    @Volatile
    var currentLevel: Int = 0
        private set

    @Volatile
    var statusText: String = "未开启"
        private set

    fun start(rtspUrl: String) {
        if (running && currentUrl == rtspUrl) return
        stop()
        currentUrl = rtspUrl
        running = true
        analyzer.reset()
        statusText = "正在连接音频流..."

        val t = Thread { runLoop(rtspUrl) }
        t.name = "rtsp-audio-monitor"
        t.isDaemon = true
        workerThread = t
        t.start()
    }

    fun stop() {
        running = false
        currentUrl = null
        currentLevel = 0
        statusText = "未开启"
        try {
            activeSocket?.close()
        } catch (_: Exception) {
        }
        activeSocket = null
        workerThread?.interrupt()
        workerThread = null
        analyzer.reset()
    }

    fun isRunning(): Boolean = running

    private fun runLoop(rtspUrl: String) {
        while (running) {
            try {
                streamAudioOnce(rtspUrl)
            } catch (e: Exception) {
                if (!running) break
                statusText = "音频重连中: ${e.message ?: "连接断开"}"
                currentLevel = 0
                analyzer.reset()
                try {
                    Thread.sleep(3500)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private data class AudioTrackInfo(
        val controlUrl: String,
        val payloadType: Int,
        val codec: String, // OPUS, PCMA, PCMU, AAC
        val sampleRate: Int,
        val channels: Int,
        val aacConfigHex: String?
    )

    private fun streamAudioOnce(rtspUrl: String) {
        val uri = URI.create(rtspUrl)
        val host = uri.host ?: throw IllegalArgumentException("无效 RTSP 主机")
        val port = if (uri.port > 0) uri.port else 554
        val authHeader = uri.userInfo?.takeIf { it.isNotBlank() }?.let { info ->
            "Basic " + Base64.encodeToString(info.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        }
        val cleanUrl = buildCleanRtspUrl(uri, port)

        val socket = Socket()
        activeSocket = socket
        var codec: MediaCodec? = null
        try {
            socket.connect(InetSocketAddress(host, port), 5000)
            socket.soTimeout = 10000
            val input = BufferedInputStream(socket.getInputStream(), 32 * 1024)
            val output = socket.getOutputStream()

            var cseq = 1
            val describeResp = sendRtspRequest(
                input, output, "DESCRIBE", cleanUrl, cseq++,
                mapOf("Accept" to "application/sdp"), authHeader
            )
            if (describeResp.statusCode != 200) {
                throw IllegalStateException("DESCRIBE HTTP ${describeResp.statusCode}")
            }
            val track = parseAudioTrackFromSdp(describeResp.body, cleanUrl)
                ?: throw IllegalStateException("该摄像头流未包含可识别的音轨")

            val setupResp = sendRtspRequest(
                input, output, "SETUP", track.controlUrl, cseq++,
                mapOf("Transport" to "RTP/AVP/TCP;unicast;interleaved=0-1"), authHeader
            )
            if (setupResp.statusCode != 200) {
                throw IllegalStateException("SETUP 失败 (${setupResp.statusCode})")
            }
            val sessionId = setupResp.headers["session"]?.substringBefore(';')?.trim()

            val playHeaders = mutableMapOf("Range" to "npt=0.000-")
            if (!sessionId.isNullOrEmpty()) playHeaders["Session"] = sessionId
            val playResp = sendRtspRequest(input, output, "PLAY", cleanUrl, cseq++, playHeaders, authHeader)
            if (playResp.statusCode != 200) {
                throw IllegalStateException("PLAY 失败 (${playResp.statusCode})")
            }

            codec = createMediaCodecIfNeeded(track)
            statusText = "监测中 (${track.codec} ${track.sampleRate / 1000}kHz)"

            val pcmWindow = ByteArrayOutputStream(8192)
            var lastEmitMs = System.currentTimeMillis()
            var lastKeepAliveMs = lastEmitMs
            val bufferInfo = MediaCodec.BufferInfo()
            var ptsUs = 0L

            while (running) {
                val now = System.currentTimeMillis()
                if (now - lastKeepAliveMs >= 25_000L && !sessionId.isNullOrEmpty()) {
                    lastKeepAliveMs = now
                    writeKeepAliveOptions(output, cleanUrl, cseq++, sessionId, authHeader)
                }

                val b = input.read()
                if (b < 0) break
                if (b == '$'.code) {
                    val channel = input.read()
                    val lenHi = input.read()
                    val lenLo = input.read()
                    if (channel < 0 || lenHi < 0 || lenLo < 0) break
                    val frameLen = (lenHi shl 8) or lenLo
                    val frame = readExact(input, frameLen) ?: break
                    if (channel != 0) continue

                    val payloadOffset = rtpPayloadOffset(frame) ?: continue
                    val payloadLen = frame.size - payloadOffset
                    if (payloadLen <= 0) continue

                    val pcmChunk = when (track.codec) {
                        "PCMA" -> AudioLevelAnalyzer.decodePcmaToPcm16Le(frame, payloadOffset, payloadLen)
                        "PCMU" -> AudioLevelAnalyzer.decodePcmuToPcm16Le(frame, payloadOffset, payloadLen)
                        "OPUS" -> decodeWithMediaCodec(codec, frame, payloadOffset, payloadLen, ptsUs, bufferInfo).also {
                            ptsUs += 20_000L
                        }
                        "AAC" -> {
                            val aacOffset = stripAacAuHeader(frame, payloadOffset, payloadLen)
                            val aacLen = frame.size - aacOffset
                            if (aacLen > 0) {
                                decodeWithMediaCodec(codec, frame, aacOffset, aacLen, ptsUs, bufferInfo).also {
                                    ptsUs += 21_333L
                                }
                            } else {
                                ByteArray(0)
                            }
                        }
                        else -> ByteArray(0)
                    }

                    if (pcmChunk.isNotEmpty()) {
                        pcmWindow.write(pcmChunk)
                    }

                    val ts = System.currentTimeMillis()
                    if (ts - lastEmitMs >= 200L && pcmWindow.size() >= 320) {
                        val pcmBytes = pcmWindow.toByteArray()
                        pcmWindow.reset()
                        lastEmitMs = ts

                        val level = AudioLevelAnalyzer.pcm16LeToLevel(pcmBytes)
                        currentLevel = level
                        val cfg = configProvider()
                        val decision = analyzer.feedLevel(level, cfg, ts)
                        if (decision.sustainedTriggered) {
                            onSustainedSound(level, (decision.activeDurationMs / 1000L).toInt().coerceAtLeast(cfg.sustainedSec))
                        } else if (decision.soundDetected) {
                            onSoundAlert(level)
                        }
                    }
                } else if (b == 'R'.code) {
                    skipRtspResponseLineAndHeaders(input)
                }
            }
        } finally {
            try {
                codec?.stop()
                codec?.release()
            } catch (_: Exception) {
            }
            try {
                socket.close()
            } catch (_: Exception) {
            }
            if (activeSocket === socket) activeSocket = null
        }
    }

    private fun createMediaCodecIfNeeded(track: AudioTrackInfo): MediaCodec? {
        return when (track.codec) {
            "OPUS" -> {
                val format = MediaFormat.createAudioFormat("audio/opus", 48000, track.channels)
                format.setByteBuffer("csd-0", ByteBuffer.wrap(buildOpusHead(track.channels, 48000)))
                val csd1 = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(0L)
                csd1.flip()
                format.setByteBuffer("csd-1", csd1)
                val csd2 = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(80_000_000L)
                csd2.flip()
                format.setByteBuffer("csd-2", csd2)
                MediaCodec.createDecoderByType("audio/opus").apply {
                    configure(format, null, null, 0)
                    start()
                }
            }

            "AAC" -> {
                val format = MediaFormat.createAudioFormat("audio/mp4a-latm", track.sampleRate, track.channels)
                val cfgBytes = hexToBytes(track.aacConfigHex) ?: byteArrayOf(0x12, 0x10)
                format.setByteBuffer("csd-0", ByteBuffer.wrap(cfgBytes))
                MediaCodec.createDecoderByType("audio/mp4a-latm").apply {
                    configure(format, null, null, 0)
                    start()
                }
            }

            else -> null
        }
    }

    private fun decodeWithMediaCodec(
        codec: MediaCodec?,
        packet: ByteArray,
        offset: Int,
        length: Int,
        ptsUs: Long,
        info: MediaCodec.BufferInfo
    ): ByteArray {
        if (codec == null) return ByteArray(0)
        val inIdx = codec.dequeueInputBuffer(5000)
        if (inIdx >= 0) {
            val inBuf = codec.getInputBuffer(inIdx)
            if (inBuf != null) {
                inBuf.clear()
                inBuf.put(packet, offset, length)
                codec.queueInputBuffer(inIdx, 0, length, ptsUs, 0)
            }
        }
        val outStream = ByteArrayOutputStream()
        var outIdx = codec.dequeueOutputBuffer(info, 2000)
        while (outIdx >= 0) {
            val outBuf = codec.getOutputBuffer(outIdx)
            if (outBuf != null && info.size > 0) {
                outBuf.position(info.offset)
                outBuf.limit(info.offset + info.size)
                val chunk = ByteArray(info.size)
                outBuf.get(chunk)
                outStream.write(chunk)
            }
            codec.releaseOutputBuffer(outIdx, false)
            outIdx = codec.dequeueOutputBuffer(info, 0)
        }
        return outStream.toByteArray()
    }

    private fun buildOpusHead(channels: Int, sampleRate: Int): ByteArray {
        val buf = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("OpusHead".toByteArray(Charsets.US_ASCII))
        buf.put(1.toByte())
        buf.put(channels.coerceIn(1, 2).toByte())
        buf.putShort(0)
        buf.putInt(sampleRate)
        buf.putShort(0)
        buf.put(0.toByte())
        return buf.array()
    }

    private fun stripAacAuHeader(frame: ByteArray, offset: Int, length: Int): Int {
        if (length <= 4) return offset
        val auHeadersLengthBits = ((frame[offset].toInt() and 0xFF) shl 8) or (frame[offset + 1].toInt() and 0xFF)
        val auHeadersBytes = (auHeadersLengthBits + 7) / 8
        val candidate = offset + 2 + auHeadersBytes
        return if (candidate < offset + length) candidate else offset
    }

    private fun rtpPayloadOffset(packet: ByteArray): Int? {
        if (packet.size < 12) return null
        val b0 = packet[0].toInt() and 0xFF
        val csrcCount = b0 and 0x0F
        val hasExt = (b0 and 0x10) != 0
        var off = 12 + csrcCount * 4
        if (hasExt) {
            if (packet.size < off + 4) return null
            val extWords = ((packet[off + 2].toInt() and 0xFF) shl 8) or (packet[off + 3].toInt() and 0xFF)
            off += 4 + extWords * 4
        }
        return if (off < packet.size) off else null
    }

    private fun parseAudioTrackFromSdp(sdp: String, baseUrl: String): AudioTrackInfo? {
        val lines = sdp.lines().map { it.trim() }
        var inAudio = false
        var payloadType = -1
        var control: String? = null
        var codec: String? = null
        var sampleRate = 48000
        var channels = 1
        var aacConfigHex: String? = null

        for (line in lines) {
            if (line.startsWith("m=")) {
                if (inAudio && codec != null) break
                inAudio = line.startsWith("m=audio ")
                if (inAudio) {
                    val parts = line.split(' ')
                    payloadType = parts.getOrNull(3)?.toIntOrNull() ?: -1
                    if (payloadType == 8) {
                        codec = "PCMA"; sampleRate = 8000; channels = 1
                    } else if (payloadType == 0) {
                        codec = "PCMU"; sampleRate = 8000; channels = 1
                    }
                }
                continue
            }
            if (!inAudio) continue
            if (line.startsWith("a=control:")) {
                control = line.removePrefix("a=control:").trim()
            } else if (line.startsWith("a=rtpmap:")) {
                val content = line.removePrefix("a=rtpmap:").trim()
                val sp = content.indexOf(' ')
                if (sp > 0) {
                    val pt = content.substring(0, sp).toIntOrNull()
                    if (payloadType < 0 || pt == payloadType) {
                        val enc = content.substring(sp + 1).split('/')
                        val name = enc.getOrNull(0)?.uppercase().orEmpty()
                        sampleRate = enc.getOrNull(1)?.toIntOrNull() ?: sampleRate
                        channels = enc.getOrNull(2)?.toIntOrNull() ?: if (name == "OPUS") 2 else 1
                        codec = when {
                            name.contains("OPUS") -> "OPUS"
                            name == "PCMA" -> "PCMA"
                            name == "PCMU" -> "PCMU"
                            name.contains("MPEG4-GENERIC") || name.contains("MP4A") -> "AAC"
                            else -> codec
                        }
                    }
                }
            } else if (line.startsWith("a=fmtp:")) {
                val cfgMatch = Regex("config=([0-9a-fA-F]+)", RegexOption.IGNORE_CASE).find(line)
                if (cfgMatch != null) {
                    aacConfigHex = cfgMatch.groupValues[1]
                }
            }
        }

        val resolvedCodec = codec ?: return null
        val ctrl = control ?: return null
        val resolvedCtrl = when {
            ctrl.startsWith("rtsp://", ignoreCase = true) -> ctrl
            ctrl == "*" -> baseUrl
            ctrl.startsWith("/") -> {
                val u = URI.create(baseUrl)
                val p = if (u.port > 0) ":${u.port}" else ""
                "rtsp://${u.host}$p$ctrl"
            }
            else -> baseUrl.trimEnd('/') + "/" + ctrl
        }
        return AudioTrackInfo(resolvedCtrl, payloadType, resolvedCodec, sampleRate, channels, aacConfigHex)
    }

    private data class RtspResp(val statusCode: Int, val headers: Map<String, String>, val body: String)

    private fun sendRtspRequest(
        input: BufferedInputStream,
        output: OutputStream,
        method: String,
        url: String,
        cseq: Int,
        extraHeaders: Map<String, String>,
        authHeader: String?
    ): RtspResp {
        val sb = StringBuilder()
        sb.append("$method $url RTSP/1.0\r\n")
        sb.append("CSeq: $cseq\r\n")
        sb.append("User-Agent: TVCamOverlay/1.0\r\n")
        if (authHeader != null) sb.append("Authorization: $authHeader\r\n")
        extraHeaders.forEach { (k, v) -> sb.append("$k: $v\r\n") }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.US_ASCII))
        output.flush()

        val statusLine = readLineAscii(input) ?: throw IllegalStateException("RTSP 响应为空")
        val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readLineAscii(input) ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
        }
        val contentLen = headers["content-length"]?.toIntOrNull() ?: 0
        val body = if (contentLen > 0) {
            val bytes = readExact(input, contentLen) ?: ByteArray(0)
            String(bytes, Charsets.UTF_8)
        } else {
            ""
        }
        return RtspResp(code, headers, body)
    }

    private fun writeKeepAliveOptions(
        output: OutputStream,
        url: String,
        cseq: Int,
        sessionId: String,
        authHeader: String?
    ) {
        val sb = StringBuilder()
        sb.append("OPTIONS $url RTSP/1.0\r\n")
        sb.append("CSeq: $cseq\r\n")
        sb.append("Session: $sessionId\r\n")
        if (authHeader != null) sb.append("Authorization: $authHeader\r\n")
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    private fun skipRtspResponseLineAndHeaders(input: BufferedInputStream) {
        while (true) {
            val line = readLineAscii(input) ?: break
            if (line.isEmpty()) break
        }
    }

    private fun readLineAscii(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream(128)
        while (true) {
            val c = input.read()
            if (c < 0) return if (out.size() == 0) null else out.toString("US-ASCII")
            if (c == '\n'.code) break
            if (c != '\r'.code) out.write(c)
        }
        return out.toString("US-ASCII")
    }

    private fun readExact(input: BufferedInputStream, len: Int): ByteArray? {
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(buf, off, len - off)
            if (n <= 0) return null
            off += n
        }
        return buf
    }

    private fun buildCleanRtspUrl(uri: URI, port: Int): String {
        val path = uri.rawPath?.ifEmpty { "/" } ?: "/"
        val query = uri.rawQuery?.let { "?$it" } ?: ""
        return "rtsp://${uri.host}:$port$path$query"
    }

    private fun hexToBytes(hex: String?): ByteArray? {
        if (hex.isNullOrBlank() || hex.length % 2 != 0) return null
        return try {
            ByteArray(hex.length / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        } catch (_: Exception) {
            null
        }
    }
}
