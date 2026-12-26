package com.tvcam.overlay.motion

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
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
 * 轻量级纯本地 RTSP 音频管线：
 * 1. 仅 SETUP RTSP 流中的接收方向 audio track（跳过 a=recvonly 对讲回传轨），动态读取 interleaved 通道号；
 * 2. 原生解码 Opus / PCMA / PCMU / AAC 为 16-bit PCM；
 * 3. 开启声音监控时计算实时响度（0..100）并识别娃叫声与持续发声；
 * 4. 当 playbackVolumePercent > 0 时直接通过 AudioTrack 流式出声（不中断视频画面，不抢占电视音频焦点）。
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
    private var generation = 0L
    @Volatile
    private var currentUrl: String? = null
    @Volatile
    private var workerThread: Thread? = null
    @Volatile
    private var activeSocket: Socket? = null

    @Volatile
    var playbackVolumePercent: Int = 0

    @Volatile
    var currentLevel: Int = 0
        private set

    @Volatile
    var statusText: String = "未开启"
        private set

    @Volatile
    var decodedPcmChunks: Long = 0L
        private set

    @Volatile
    var receivedRtpPackets: Long = 0L
        private set

    @Synchronized
    fun start(rtspUrl: String) {
        if (running && currentUrl == rtspUrl) return
        stop()
        currentUrl = rtspUrl
        running = true
        val myGen = ++generation
        decodedPcmChunks = 0L
        receivedRtpPackets = 0L
        analyzer.reset()
        statusText = "正在连接音频流..."

        val t = Thread { runLoop(rtspUrl, myGen) }
        t.name = "rtsp-audio-monitor"
        t.isDaemon = true
        workerThread = t
        t.start()
    }

    @Synchronized
    fun stop() {
        running = false
        generation++
        currentUrl = null
        currentLevel = 0
        decodedPcmChunks = 0L
        receivedRtpPackets = 0L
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

    fun hasHealthyPcmOutput(): Boolean = running && decodedPcmChunks > 0L

    private fun runLoop(rtspUrl: String, myGen: Long) {
        while (running && generation == myGen) {
            try {
                streamAudioOnce(rtspUrl, myGen)
            } catch (e: Exception) {
                if (!running || generation != myGen) break
                statusText = "音频重连中: ${e.message ?: "连接断开"}"
                currentLevel = 0
                decodedPcmChunks = 0L
                analyzer.reset()
                try {
                    Thread.sleep(3000)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    internal data class AudioTrackInfo(
        val controlUrl: String,
        val payloadType: Int,
        val codec: String, // OPUS, PCMA, PCMU, AAC
        val sampleRate: Int,
        val channels: Int,
        val aacConfigHex: String?,
        val isBackchannel: Boolean = false
    )

    private class PcmOutputMeta(var sampleRate: Int, var channels: Int)

    private fun streamAudioOnce(rtspUrl: String, myGen: Long) {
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
        var audioTrack: AudioTrack? = null
        var trackSampleRate = 0
        var trackChannels = 0

        fun releaseAudioTrack() {
            val t = audioTrack ?: return
            audioTrack = null
            trackSampleRate = 0
            trackChannels = 0
            try {
                t.pause()
                t.flush()
                t.stop()
                t.release()
            } catch (_: Exception) {
            }
        }

        fun writeToAudioTrack(pcm: ByteArray, sampleRate: Int, channels: Int, volumePercent: Int) {
            if (volumePercent <= 0) {
                releaseAudioTrack()
                return
            }
            val safeRate = sampleRate.coerceIn(8000, 48000)
            val safeCh = if (channels >= 2) 2 else 1
            if (audioTrack == null || trackSampleRate != safeRate || trackChannels != safeCh) {
                releaseAudioTrack()
                val chMask = if (safeCh == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
                val minBuf = AudioTrack.getMinBufferSize(safeRate, chMask, AudioFormat.ENCODING_PCM_16BIT)
                    .coerceAtLeast(4096)
                audioTrack = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(safeRate)
                            .setChannelMask(chMask)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build().apply {
                        play()
                    }
                trackSampleRate = safeRate
                trackChannels = safeCh
            }
            val scaled = AudioLevelAnalyzer.applyVolumePcm16Le(pcm, volumePercent)
            try {
                audioTrack?.write(scaled, 0, scaled.size)
            } catch (_: Exception) {
                releaseAudioTrack()
            }
        }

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
            val baseForControl = describeResp.headers["content-base"]?.trim()?.ifEmpty { null } ?: cleanUrl
            val track = parseAudioTrackFromSdp(describeResp.body, baseForControl)
                ?: throw IllegalStateException("未找到可识别的接收音轨")

            val setupResp = sendRtspRequest(
                input, output, "SETUP", track.controlUrl, cseq++,
                mapOf("Transport" to "RTP/AVP/TCP;unicast;interleaved=0-1"), authHeader
            )
            if (setupResp.statusCode != 200) {
                throw IllegalStateException("SETUP 失败 (${setupResp.statusCode})")
            }
            val sessionId = setupResp.headers["session"]?.substringBefore(';')?.trim()
            val rtpChannel = parseInterleavedRtpChannel(setupResp.headers["transport"])

            val playHeaders = mutableMapOf("Range" to "npt=0.000-")
            if (!sessionId.isNullOrEmpty()) playHeaders["Session"] = sessionId
            val playResp = sendRtspRequest(input, output, "PLAY", baseForControl, cseq++, playHeaders, authHeader)
            if (playResp.statusCode != 200) {
                throw IllegalStateException("PLAY 失败 (${playResp.statusCode})")
            }

            codec = createMediaCodecIfNeeded(track)
            val outMeta = PcmOutputMeta(
                sampleRate = if (track.codec == "OPUS") 48000 else track.sampleRate,
                channels = track.channels
            )
            receivedRtpPackets = 0L
            decodedPcmChunks = 0L
            var lastDecodeErr: String? = null
            statusText = "运行中 (${track.codec} ${outMeta.sampleRate / 1000}kHz ch=$rtpChannel 等待音频包)"

            val pcmWindow = ByteArrayOutputStream(8192)
            var lastEmitMs = System.currentTimeMillis()
            var lastKeepAliveMs = lastEmitMs
            var lastStatusUpdateMs = lastEmitMs
            val bufferInfo = MediaCodec.BufferInfo()
            var ptsUs = 0L

            while (running && generation == myGen) {
                val now = System.currentTimeMillis()
                if (now - lastKeepAliveMs >= 25_000L && !sessionId.isNullOrEmpty()) {
                    lastKeepAliveMs = now
                    writeKeepAliveOptions(output, baseForControl, cseq++, sessionId, authHeader)
                }

                val vol = playbackVolumePercent
                if (vol <= 0 && audioTrack != null) {
                    releaseAudioTrack()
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
                    // 跳过 RTCP（通常为 rtpChannel + 1）；匹配协商出的真实 rtpChannel
                    if (channel != rtpChannel) continue

                    val payloadOffset = rtpPayloadOffset(frame) ?: continue
                    val payloadLen = frame.size - payloadOffset
                    if (payloadLen <= 0) continue

                    receivedRtpPackets++

                    val pcmChunk = try {
                        when (track.codec) {
                            "PCMA" -> AudioLevelAnalyzer.decodePcmaToPcm16Le(frame, payloadOffset, payloadLen)
                            "PCMU" -> AudioLevelAnalyzer.decodePcmuToPcm16Le(frame, payloadOffset, payloadLen)
                            "OPUS" -> decodeWithMediaCodec(codec, frame, payloadOffset, payloadLen, ptsUs, bufferInfo, outMeta).also {
                                ptsUs += 20_000L
                            }
                            "AAC" -> {
                                val aacOffset = stripAacAuHeader(frame, payloadOffset, payloadLen)
                                val aacLen = frame.size - aacOffset
                                if (aacLen > 0) {
                                    decodeWithMediaCodec(codec, frame, aacOffset, aacLen, ptsUs, bufferInfo, outMeta).also {
                                        ptsUs += 21_333L
                                    }
                                } else {
                                    ByteArray(0)
                                }
                            }
                            else -> ByteArray(0)
                        }
                    } catch (e: Exception) {
                        lastDecodeErr = e.javaClass.simpleName + ":" + (e.message ?: "")
                        ByteArray(0)
                    }

                    if (pcmChunk.isNotEmpty()) {
                        decodedPcmChunks++
                        val playVol = playbackVolumePercent
                        if (playVol > 0) {
                            writeToAudioTrack(pcmChunk, outMeta.sampleRate, outMeta.channels, playVol)
                        } else if (audioTrack != null) {
                            releaseAudioTrack()
                        }

                        val cfg = configProvider()
                        if (cfg.enabled && running && generation == myGen) {
                            pcmWindow.write(pcmChunk)
                            val ts = System.currentTimeMillis()
                            if (ts - lastEmitMs >= 200L && pcmWindow.size() >= 320) {
                                val pcmBytes = pcmWindow.toByteArray()
                                pcmWindow.reset()
                                lastEmitMs = ts

                                val level = AudioLevelAnalyzer.pcm16LeToLevel(pcmBytes)
                                currentLevel = level
                                val decision = analyzer.feedLevel(level, cfg, ts)
                                if (configProvider().enabled && running && generation == myGen) {
                                    if (decision.sustainedTriggered) {
                                        onSustainedSound(
                                            level,
                                            (decision.activeDurationMs / 1000L).toInt().coerceAtLeast(cfg.sustainedSec)
                                        )
                                    } else if (decision.soundDetected) {
                                        onSoundAlert(level)
                                    }
                                }
                            }
                        } else {
                            currentLevel = 0
                            pcmWindow.reset()
                        }
                    }

                    val stNow = System.currentTimeMillis()
                    if (stNow - lastStatusUpdateMs >= 1500L) {
                        lastStatusUpdateMs = stNow
                        val errPart = if (lastDecodeErr != null) " err=$lastDecodeErr" else ""
                        statusText = "运行中 (${track.codec} ${outMeta.sampleRate / 1000}kHz rtp=$receivedRtpPackets pcm=$decodedPcmChunks$errPart)"
                    }
                } else if (b == 'R'.code) {
                    skipRtspResponseLineAndHeaders(input)
                }
            }
        } finally {
            releaseAudioTrack()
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
                val ch = track.channels.coerceIn(1, 2)
                try {
                    configureOpusDecoder(ch, includeSkipRoll = true)
                } catch (_: Exception) {
                    configureOpusDecoder(ch, includeSkipRoll = false)
                }
            }

            "AAC" -> {
                val format = MediaFormat.createAudioFormat("audio/mp4a-latm", track.sampleRate, track.channels)
                format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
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

    private fun configureOpusDecoder(channels: Int, includeSkipRoll: Boolean): MediaCodec {
        val format = MediaFormat.createAudioFormat("audio/opus", 48000, channels)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        format.setByteBuffer("csd-0", ByteBuffer.wrap(buildOpusHead(channels, 48000)))
        if (includeSkipRoll) {
            val csd1 = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(0L)
            csd1.flip()
            format.setByteBuffer("csd-1", csd1)
            val csd2 = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(80_000_000L)
            csd2.flip()
            format.setByteBuffer("csd-2", csd2)
        }
        return MediaCodec.createDecoderByType("audio/opus").apply {
            configure(format, null, null, 0)
            start()
        }
    }

    private fun decodeWithMediaCodec(
        codec: MediaCodec?,
        packet: ByteArray,
        offset: Int,
        length: Int,
        ptsUs: Long,
        info: MediaCodec.BufferInfo,
        outMeta: PcmOutputMeta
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
        var outIdx = codec.dequeueOutputBuffer(info, 5000)
        while (outIdx >= 0 || outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val fmt = codec.outputFormat
                if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    outMeta.sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                }
                if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                    outMeta.channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                }
            } else {
                val outBuf = codec.getOutputBuffer(outIdx)
                if (outBuf != null && info.size > 0) {
                    outBuf.position(info.offset)
                    outBuf.limit(info.offset + info.size)
                    val chunk = ByteArray(info.size)
                    outBuf.get(chunk)
                    outStream.write(chunk)
                }
                codec.releaseOutputBuffer(outIdx, false)
            }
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

    companion object {
        internal fun parseInterleavedRtpChannel(transportHeader: String?): Int {
            if (transportHeader.isNullOrBlank()) return 0
            val m = Regex("interleaved=(\\d+)", RegexOption.IGNORE_CASE).find(transportHeader)
            return m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        }

        internal fun parseAudioTrackFromSdp(sdp: String, baseUrl: String): AudioTrackInfo? {
            val lines = sdp.lines().map { it.trim() }
            val candidates = mutableListOf<AudioTrackInfo>()

            var inAudio = false
            var payloadType = -1
            var control: String? = null
            var codec: String? = null
            var sampleRate = 48000
            var channels = 1
            var aacConfigHex: String? = null
            var isBackchannel = false

            fun flushCurrent() {
                if (!inAudio) return
                val resolvedCodec = codec ?: return
                val ctrl = control ?: return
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
                candidates.add(
                    AudioTrackInfo(
                        controlUrl = resolvedCtrl,
                        payloadType = payloadType,
                        codec = resolvedCodec,
                        sampleRate = sampleRate,
                        channels = channels,
                        aacConfigHex = aacConfigHex,
                        isBackchannel = isBackchannel
                    )
                )
            }

            for (line in lines) {
                if (line.startsWith("m=")) {
                    flushCurrent()
                    inAudio = line.startsWith("m=audio ")
                    payloadType = -1
                    control = null
                    codec = null
                    sampleRate = 48000
                    channels = 1
                    aacConfigHex = null
                    isBackchannel = false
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
                when {
                    line.equals("a=recvonly", ignoreCase = true) -> {
                        // 在 DESCRIBE 的 SDP 中，a=recvonly 表示服务端接收（双向对讲喇叭回传轨），不是麦克风输出轨
                        isBackchannel = true
                    }
                    line.startsWith("a=control:", ignoreCase = true) -> {
                        control = line.substringAfter(':').trim()
                    }
                    line.startsWith("a=rtpmap:", ignoreCase = true) -> {
                        val content = line.substringAfter(':').trim()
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
                    }
                    line.startsWith("a=fmtp:", ignoreCase = true) -> {
                        val cfgMatch = Regex("config=([0-9a-fA-F]+)", RegexOption.IGNORE_CASE).find(line)
                        if (cfgMatch != null) {
                            aacConfigHex = cfgMatch.groupValues[1]
                        }
                    }
                }
            }
            flushCurrent()

            // 优先选非回传轨（摄像头麦克风），都没有才兜底
            return candidates.firstOrNull { !it.isBackchannel } ?: candidates.firstOrNull()
        }
    }
}
