package com.tvcam.overlay.motion

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer

/**
 * 独立纯音频 LibVLC 兜底播放器（--no-video）：
 * 仅当需要出声但系统 MediaCodec 未能解出 PCM 时自动启用，
 * 利用 LibVLC 内置 libopus/ffmpeg 音频解码器确保 100% 出声，且绝不重建/干扰主视频悬浮窗。
 */
class AudioFallbackPlayer(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var libVlc: LibVLC? = null
    private var mediaPlayer: MediaPlayer? = null
    @Volatile
    private var activeUrl: String? = null
    @Volatile
    private var targetVolume: Int = 0

    fun isPlaying(): Boolean = activeUrl != null

    fun playOrUpdate(rtspUrl: String, volumePercent: Int) {
        val vol = volumePercent.coerceIn(0, 150)
        if (vol <= 0) {
            stop()
            return
        }
        targetVolume = vol
        mainHandler.post {
            if (activeUrl == rtspUrl && mediaPlayer != null) {
                try {
                    mediaPlayer?.setVolume(vol)
                } catch (_: Exception) {
                }
                return@post
            }
            stopInternal()
            activeUrl = rtspUrl
            try {
                val options = ArrayList<String>().apply {
                    add("--rtsp-tcp")
                    add("--no-video")
                    add("--network-caching=300")
                    add("--live-caching=300")
                    add("--no-stats")
                }
                val vlc = LibVLC(context.applicationContext, options)
                val player = MediaPlayer(vlc)
                libVlc = vlc
                mediaPlayer = player

                player.setEventListener { event ->
                    if (event.type == MediaPlayer.Event.Playing) {
                        mainHandler.post {
                            try {
                                player.setVolume(targetVolume)
                            } catch (_: Exception) {
                            }
                        }
                    }
                }

                val media = Media(vlc, Uri.parse(rtspUrl)).apply {
                    addOption(":rtsp-tcp")
                    addOption(":no-video")
                    addOption(":network-caching=300")
                    addOption(":live-caching=300")
                }
                player.setMedia(media)
                media.release()
                player.setVolume(vol)
                player.play()
            } catch (_: Exception) {
                stopInternal()
            }
        }
    }

    fun stop() {
        targetVolume = 0
        mainHandler.post { stopInternal() }
    }

    private fun stopInternal() {
        activeUrl = null
        val p = mediaPlayer
        mediaPlayer = null
        val v = libVlc
        libVlc = null
        try {
            p?.setEventListener(null)
            p?.stop()
            p?.release()
        } catch (_: Exception) {
        }
        try {
            v?.release()
        } catch (_: Exception) {
        }
    }
}
