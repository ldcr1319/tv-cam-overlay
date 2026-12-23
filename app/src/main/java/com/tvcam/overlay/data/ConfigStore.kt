package com.tvcam.overlay.data

import android.content.Context
import com.tvcam.overlay.model.AppConfig
import org.json.JSONObject

class ConfigStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    @Volatile
    private var cached: AppConfig = loadInternal()

    fun get(): AppConfig = cached

    fun update(transform: (AppConfig) -> AppConfig): AppConfig {
        synchronized(lock) {
            val updated = transform(cached)
            cached = updated
            prefs.edit().putString(KEY_CONFIG, updated.toJson().toString()).apply()
            return updated
        }
    }

    private fun loadInternal(): AppConfig {
        val raw = prefs.getString(KEY_CONFIG, null) ?: return AppConfig()
        return try {
            AppConfig.fromJson(JSONObject(raw))
        } catch (_: Exception) {
            AppConfig()
        }
    }

    companion object {
        private const val PREFS_NAME = "tv_cam_overlay_prefs"
        private const val KEY_CONFIG = "app_config_json"
    }
}
