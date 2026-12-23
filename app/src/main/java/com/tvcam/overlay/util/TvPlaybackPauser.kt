package com.tvcam.overlay.util

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent

/**
 * 自动暂停电视机当前正在播放的视频/媒体 App。
 * - 使用纯暂停键 KEYCODE_MEDIA_PAUSE（非 PLAY_PAUSE 切换键），保证若电视已经处于暂停态绝不会误触发重新播放。
 * - 辅以短暂 AUDIOFOCUS_GAIN（仅在电视正在播放时），兼容只响应音频焦点丢失而不响应媒体键的电视 App。
 */
object TvPlaybackPauser {

    data class PauseResult(
        val attempted: Boolean,
        val reason: String
    )

    fun pauseIfPlaying(context: Context, selfAudioActive: Boolean): PauseResult {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return PauseResult(false, "无法获取系统音频服务")

        // 当本 App 自己没在播音频且系统无活跃媒体音频时，说明电视大概率已经暂停，跳过即可
        if (!selfAudioActive && !am.isMusicActive) {
            return PauseResult(false, "电视当前未在播放，已跳过暂停")
        }

        // 1. 发送幂等纯暂停媒体键（不会把已暂停的播放器重新播起来）
        try {
            val now = SystemClock.uptimeMillis()
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
        } catch (_: Exception) {
        }

        // 2. 仅在本 App 未占用媒体音频且系统正在播放时，短暂申请一次 AudioFocus 促使监听音频焦点的视频 App 暂停
        if (!selfAudioActive && am.isMusicActive) {
            requestBriefAudioFocus(am)
        }

        return PauseResult(true, "已发送暂停电视播放指令")
    }

    @Suppress("DEPRECATION")
    private fun requestBriefAudioFocus(am: AudioManager) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build()
                    )
                    .setOnAudioFocusChangeListener { }
                    .build()
                am.requestAudioFocus(req)
                am.abandonAudioFocusRequest(req)
            } else {
                val listener = AudioManager.OnAudioFocusChangeListener { }
                am.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
                am.abandonAudioFocus(listener)
            }
        } catch (_: Exception) {
        }
    }
}
