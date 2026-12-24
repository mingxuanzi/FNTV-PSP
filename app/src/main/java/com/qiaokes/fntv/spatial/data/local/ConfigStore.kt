package com.qiaokes.fntv.spatial.data.local

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.qiaokes.fntv.spatial.domain.model.AccountConfig
import com.qiaokes.fntv.spatial.domain.model.LoginHistoryItem
import com.qiaokes.fntv.spatial.domain.model.SubtitleSettings
import com.qiaokes.fntv.spatial.domain.model.VrHudPosition
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persists the active account and login history.
 *
 * Credentials (token / access cookie / saved password) are stored through
 * EncryptedSharedPreferences backed by the Android Keystore. If the device
 * cannot provide a Keystore-backed master key we fall back to a private
 * preference file so the login flow is not permanently bricked, and record
 * that downgrade in the log.
 */
class ConfigStore private constructor(
    private val prefs: SharedPreferences,
    private val playbackPrefs: SharedPreferences,
    @Suppress("UNUSED_PARAMETER") marker: Unit,
) {
    constructor(context: Context) : this(
        prefs = createSecurePreferences(context.applicationContext),
        playbackPrefs = context.applicationContext.getSharedPreferences(PLAYBACK_PREFS, Context.MODE_PRIVATE),
        marker = Unit,
    )

    internal constructor(
        securePrefs: SharedPreferences,
        playbackPrefs: SharedPreferences,
    ) : this(
        prefs = securePrefs,
        playbackPrefs = playbackPrefs,
        marker = Unit,
    )

    fun loadAccount(): AccountConfig? {
        val raw = prefs.getString(KEY_ACCOUNT, null) ?: return null
        return runCatching {
            val json = JSONObject(raw)
            AccountConfig(
                account = json.optString("account"),
                domain = json.optString("domain"),
                token = json.optString("token"),
                accessCode = json.optString("accessCode"),
                accessCookie = json.optString("accessCookie"),
                useHttps = json.optBoolean("useHttps"),
                isFnConnect = json.optBoolean("isFnConnect"),
                displayName = json.optString("displayName"),
                serverName = json.optString("serverName"),
                isAdmin = json.optBoolean("isAdmin"),
            )
        }.getOrNull()?.takeIf { it.domain.isNotBlank() }
    }

    fun saveAccount(account: AccountConfig) {
        val json = JSONObject()
            .put("account", account.account)
            .put("domain", account.domain)
            .put("token", account.token)
            .put("accessCode", account.accessCode)
            .put("accessCookie", account.accessCookie)
            .put("useHttps", account.useHttps)
            .put("isFnConnect", account.isFnConnect)
            .put("displayName", account.displayName)
            .put("serverName", account.serverName)
            .put("isAdmin", account.isAdmin)
        prefs.edit().putString(KEY_ACCOUNT, json.toString()).apply()
    }

    fun clearAccount() {
        prefs.edit().remove(KEY_ACCOUNT).apply()
    }

    fun loadHistory(): List<LoginHistoryItem> {
        val raw = prefs.getString(KEY_HISTORY, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val json = array.optJSONObject(index) ?: continue
                    add(
                        LoginHistoryItem(
                            domain = json.optString("domain"),
                            account = json.optString("account"),
                            password = json.optString("password"),
                            accessCode = json.optString("accessCode"),
                            useHttps = json.optBoolean("useHttps"),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun addHistory(item: LoginHistoryItem) {
        val current = loadHistory().filterNot { it.domain == item.domain && it.account == item.account }
        val updated = (listOf(item) + current).take(HISTORY_LIMIT)
        val array = JSONArray()
        updated.forEach { entry ->
            array.put(
                JSONObject()
                    .put("domain", entry.domain)
                    .put("account", entry.account)
                    .put("password", entry.password)
                    .put("accessCode", entry.accessCode)
                    .put("useHttps", entry.useHttps),
            )
        }
        prefs.edit().putString(KEY_HISTORY, array.toString()).apply()
    }

    fun deleteHistory(domain: String, account: String) {
        val updated = loadHistory().filterNot { it.domain == domain && it.account == account }
        writeHistory(updated)
    }

    fun clearHistory() {
        writeHistory(emptyList())
    }

    fun updateHistoryPassword(accountName: String, newPassword: String) {
        val current = loadHistory()
        var changed = false
        val updated = current.map { item ->
            if (item.account == accountName) {
                changed = true
                item.copy(password = newPassword)
            } else {
                item
            }
        }
        if (changed) writeHistory(updated)
    }

    private fun writeHistory(items: List<LoginHistoryItem>) {
        val array = JSONArray()
        items.forEach { entry ->
            array.put(
                JSONObject()
                    .put("domain", entry.domain)
                    .put("account", entry.account)
                    .put("password", entry.password)
                    .put("accessCode", entry.accessCode)
                    .put("useHttps", entry.useHttps),
            )
        }
        prefs.edit().putString(KEY_HISTORY, array.toString()).apply()
    }

    // ---- Playback preferences (not credentials) --------------------------

    fun getPlayerVolume(): Float =
        prefs.getFloat(KEY_VOLUME, 0.7f).coerceIn(0f, 1f)

    fun setPlayerVolume(value: Float) {
        prefs.edit().putFloat(KEY_VOLUME, value.coerceIn(0f, 1f)).apply()
    }

    fun getPlayerBrightness(): Float =
        prefs.getFloat(KEY_BRIGHTNESS, 1.0f).coerceIn(0.25f, 1.60f)

    fun setPlayerBrightness(value: Float) {
        prefs.edit().putFloat(KEY_BRIGHTNESS, value.coerceIn(0.25f, 1.60f)).apply()
    }

    fun getCinemaMode(): Boolean = when {
        playbackPrefs.contains(KEY_CINEMA_ENABLED) -> playbackPrefs.getBoolean(KEY_CINEMA_ENABLED, true)
        prefs.contains(KEY_CINEMA_ENABLED) -> prefs.getBoolean(KEY_CINEMA_ENABLED, true)
        else -> true
    }

    fun setCinemaMode(enabled: Boolean) {
        playbackPrefs.edit().putBoolean(KEY_CINEMA_ENABLED, enabled).apply()
    }

    fun getImmersiveEnvironmentId(): String = when {
        playbackPrefs.contains(KEY_IMMERSIVE_ENVIRONMENT) ->
            playbackPrefs.getString(KEY_IMMERSIVE_ENVIRONMENT, "") ?: ""
        else -> prefs.getString(KEY_IMMERSIVE_ENVIRONMENT, "") ?: ""
    }

    fun setImmersiveEnvironmentId(value: String) {
        playbackPrefs.edit().putString(KEY_IMMERSIVE_ENVIRONMENT, value).apply()
    }

    fun getImmersiveSeatId(environmentId: String): String {
        val key = "${KEY_IMMERSIVE_SEAT_PREFIX}$environmentId"
        return when {
            playbackPrefs.contains(key) -> playbackPrefs.getString(key, "") ?: ""
            else -> prefs.getString(key, "") ?: ""
        }
    }

    fun setImmersiveSeatId(environmentId: String, seatId: String) {
        playbackPrefs.edit().putString("${KEY_IMMERSIVE_SEAT_PREFIX}$environmentId", seatId).apply()
    }

    fun getScreenLightIntensity(environmentId: String? = null): Float {
        val perEnvKey = environmentId?.takeIf { it.isNotBlank() }
            ?.let { "${KEY_SCREEN_LIGHT_INTENSITY_PREFIX}$it" }
        val raw = when {
            perEnvKey != null && playbackPrefs.contains(perEnvKey) ->
                playbackPrefs.getFloat(perEnvKey, 1.0f)
            playbackPrefs.contains(KEY_SCREEN_LIGHT_INTENSITY) ->
                playbackPrefs.getFloat(KEY_SCREEN_LIGHT_INTENSITY, 1.0f)
            perEnvKey != null && prefs.contains(perEnvKey) ->
                prefs.getFloat(perEnvKey, 1.0f)
            prefs.contains(KEY_SCREEN_LIGHT_INTENSITY) ->
                prefs.getFloat(KEY_SCREEN_LIGHT_INTENSITY, 1.0f)
            else -> 1.0f
        }
        return raw.coerceIn(0f, 1.5f)
    }

    fun setScreenLightIntensity(value: Float, environmentId: String? = null) {
        val clamped = value.coerceIn(0f, 1.5f)
        val editor = playbackPrefs.edit().putFloat(KEY_SCREEN_LIGHT_INTENSITY, clamped)
        if (!environmentId.isNullOrBlank()) {
            editor.putFloat("${KEY_SCREEN_LIGHT_INTENSITY_PREFIX}$environmentId", clamped)
        }
        editor.apply()
    }

    fun getImmersiveEnvBrightness(environmentId: String? = null): Float {
        val perEnvKey = environmentId?.takeIf { it.isNotBlank() }
            ?.let { "${KEY_IMMERSIVE_ENV_BRIGHTNESS_PREFIX}$it" }
        val raw = when {
            perEnvKey != null && playbackPrefs.contains(perEnvKey) ->
                playbackPrefs.getFloat(perEnvKey, 1.0f)
            playbackPrefs.contains(KEY_IMMERSIVE_ENV_BRIGHTNESS) ->
                playbackPrefs.getFloat(KEY_IMMERSIVE_ENV_BRIGHTNESS, 1.0f)
            perEnvKey != null && prefs.contains(perEnvKey) ->
                prefs.getFloat(perEnvKey, 1.0f)
            prefs.contains(KEY_IMMERSIVE_ENV_BRIGHTNESS) ->
                prefs.getFloat(KEY_IMMERSIVE_ENV_BRIGHTNESS, 1.0f)
            else -> 1.0f
        }
        return raw.coerceIn(0.15f, 1.35f)
    }

    fun setImmersiveEnvBrightness(value: Float, environmentId: String? = null) {
        val clamped = value.coerceIn(0.15f, 1.35f)
        val editor = playbackPrefs.edit().putFloat(KEY_IMMERSIVE_ENV_BRIGHTNESS, clamped)
        if (!environmentId.isNullOrBlank()) {
            editor.putFloat("${KEY_IMMERSIVE_ENV_BRIGHTNESS_PREFIX}$environmentId", clamped)
        }
        editor.apply()
    }

    fun hasRequestedSpatialDataPermission(): Boolean =
        playbackPrefs.getBoolean(KEY_SPATIAL_DATA_REQUESTED, false)

    fun markSpatialDataPermissionRequested() {
        playbackPrefs.edit().putBoolean(KEY_SPATIAL_DATA_REQUESTED, true).apply()
    }

    fun getHdrBrightness(): Float =
        prefs.getFloat(KEY_HDR_BRIGHTNESS, 0.5f).coerceIn(0f, 1f)

    fun setHdrBrightness(value: Float) {
        prefs.edit().putFloat(KEY_HDR_BRIGHTNESS, value.coerceIn(0f, 1f)).apply()
    }

    fun getVideoSaturation(): Float =
        prefs.getFloat(KEY_VIDEO_SATURATION, 0.5f).coerceIn(0f, 1f)

    fun setVideoSaturation(value: Float) {
        prefs.edit().putFloat(KEY_VIDEO_SATURATION, value.coerceIn(0f, 1f)).apply()
    }

    fun getVideoContrast(): Float =
        prefs.getFloat(KEY_VIDEO_CONTRAST, 0.5f).coerceIn(0f, 1f)

    fun setVideoContrast(value: Float) {
        prefs.edit().putFloat(KEY_VIDEO_CONTRAST, value.coerceIn(0f, 1f)).apply()
    }

    fun getHighNitsClip(): Int =
        prefs.getInt(KEY_HIGH_NITS_CLIP, 0).coerceIn(0, 3)

    fun setHighNitsClip(value: Int) {
        prefs.edit().putInt(KEY_HIGH_NITS_CLIP, value.coerceIn(0, 3)).apply()
    }

    fun getColorVivid(): Float =
        prefs.getFloat(KEY_COLOR_VIVID, 0.15f).coerceIn(0f, 1f)

    fun setColorVivid(value: Float) {
        prefs.edit().putFloat(KEY_COLOR_VIVID, value.coerceIn(0f, 1f)).apply()
    }

    fun getHdrDarkDetail(): Boolean = prefs.getBoolean(KEY_HDR_DARK_DETAIL, true)

    fun setHdrDarkDetail(value: Boolean) {
        prefs.edit().putBoolean(KEY_HDR_DARK_DETAIL, value).apply()
    }

    fun getWideOutput(): Boolean = prefs.getBoolean(KEY_WIDE_OUTPUT, true)

    fun setWideOutput(value: Boolean) {
        prefs.edit().putBoolean(KEY_WIDE_OUTPUT, value).apply()
    }

    fun getHighBitDepth(): Boolean = prefs.getBoolean(KEY_HIGH_BIT_DEPTH, true)

    fun setHighBitDepth(value: Boolean) {
        prefs.edit().putBoolean(KEY_HIGH_BIT_DEPTH, value).apply()
    }

    fun getSpatialAudio(): Boolean = prefs.getBoolean(KEY_SPATIAL_AUDIO, false)

    fun setSpatialAudio(value: Boolean) {
        prefs.edit().putBoolean(KEY_SPATIAL_AUDIO, value).apply()
    }

    fun getSubtitleSettings() = SubtitleSettings(
        heightPercent = prefs.getInt(KEY_SUBTITLE_HEIGHT, SubtitleSettings.DEFAULT_HEIGHT),
        delayMs = prefs.getInt(KEY_SUBTITLE_DELAY_MS, 0),
        fontSizePercent = prefs.getInt(KEY_SUBTITLE_FONT_SIZE, SubtitleSettings.DEFAULT_FONT_SIZE),
    ).bounded()

    fun setSubtitleSettings(settings: SubtitleSettings) {
        prefs.edit()
            .putInt(KEY_SUBTITLE_HEIGHT, settings.heightPercent)
            .putInt(KEY_SUBTITLE_DELAY_MS, settings.delayMs)
            .putInt(KEY_SUBTITLE_FONT_SIZE, settings.fontSizePercent)
            .apply()
    }

    fun getSubtitle3DDistance(): Float =
        prefs.getFloat(KEY_SUBTITLE_3D_DISTANCE, 0.5f).coerceIn(0f, 1f)

    fun setSubtitle3DDistance(value: Float) {
        prefs.edit().putFloat(KEY_SUBTITLE_3D_DISTANCE, value.coerceIn(0f, 1f)).apply()
    }

    fun getScreenScale(): Float =
        prefs.getFloat(KEY_SCREEN_SCALE, 1.0f).coerceIn(0.6f, 2.2f)

    fun setScreenScale(value: Float) {
        prefs.edit().putFloat(KEY_SCREEN_SCALE, value.coerceIn(0.6f, 2.2f)).apply()
    }

    fun getVrFov(): Float =
        prefs.getFloat(KEY_VR_FOV_V2, 180f).coerceIn(90f, 180f)

    fun setVrFov(value: Float) {
        prefs.edit().putFloat(KEY_VR_FOV_V2, value.coerceIn(90f, 180f)).apply()
    }

    fun getVrScreenDistance(): Float =
        prefs.getFloat(KEY_VR_SCREEN_DISTANCE, 20f).coerceIn(5f, 30f)

    fun setVrScreenDistance(value: Float) {
        prefs.edit().putFloat(KEY_VR_SCREEN_DISTANCE, value.coerceIn(5f, 30f)).apply()
    }

    fun getVrHudPosition(): VrHudPosition {
        val home = VrHudPosition.Home
        val position = when {
            playbackPrefs.contains(KEY_VR_HUD_POSITION_Z) -> VrHudPosition(
                playbackPrefs.getFloat(KEY_VR_HUD_POSITION_X, home.x),
                playbackPrefs.getFloat(KEY_VR_HUD_POSITION_Y, home.y),
                playbackPrefs.getFloat(KEY_VR_HUD_POSITION_Z, home.z),
            )
            prefs.contains(KEY_VR_HUD_POSITION_Z) -> VrHudPosition(
                prefs.getFloat(KEY_VR_HUD_POSITION_X, home.x),
                prefs.getFloat(KEY_VR_HUD_POSITION_Y, home.y),
                prefs.getFloat(KEY_VR_HUD_POSITION_Z, home.z),
            )
            else -> VrHudPosition.fromLegacy(
                prefs.getFloat(KEY_VR_HUD_X, 0f),
                prefs.getFloat(KEY_VR_HUD_OFFSET, 0f),
            )
        }
        return position.takeIf { it.isFinite } ?: home
    }

    fun setVrHudPosition(position: VrHudPosition) {
        if (!position.isFinite) return
        playbackPrefs.edit()
            .putFloat(KEY_VR_HUD_POSITION_X, position.x)
            .putFloat(KEY_VR_HUD_POSITION_Y, position.y)
            .putFloat(KEY_VR_HUD_POSITION_Z, position.z)
            .apply()
    }

    fun getAutoSkip(): Boolean = prefs.getBoolean(KEY_AUTO_SKIP, true)

    fun setAutoSkip(value: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_SKIP, value).apply()
    }

    fun getForceHevcToH264(): Boolean = prefs.getBoolean(KEY_FORCE_HEVC_H264, false)

    fun setForceHevcToH264(value: Boolean) {
        prefs.edit().putBoolean(KEY_FORCE_HEVC_H264, value).apply()
    }

    fun getForceSdr(): Boolean = prefs.getBoolean(KEY_FORCE_SDR, true)

    fun setForceSdr(value: Boolean) {
        prefs.edit().putBoolean(KEY_FORCE_SDR, value).apply()
    }

    fun getDecoderMode(): String = prefs.getString(KEY_DECODER_MODE, "HARDWARE") ?: "HARDWARE"

    fun setDecoderMode(value: String) {
        prefs.edit().putString(KEY_DECODER_MODE, value).apply()
    }

    fun getShowVideoDetails(): Boolean = prefs.getBoolean(KEY_SHOW_VIDEO_DETAILS, false)

    fun setShowVideoDetails(value: Boolean) {
        prefs.edit().putBoolean(KEY_SHOW_VIDEO_DETAILS, value).apply()
    }

    fun getDolbyVision(): Boolean = prefs.getBoolean(KEY_DOLBY_VISION, false)

    fun setDolbyVision(value: Boolean) {
        prefs.edit().putBoolean(KEY_DOLBY_VISION, value).apply()
    }

    fun getPreferredFormat(): String = prefs.getString(KEY_FORMAT, "AUTO") ?: "AUTO"

    fun setPreferredFormat(value: String) {
        prefs.edit().putString(KEY_FORMAT, value).apply()
    }

    fun getDepthModel(): String? = prefs.getString(KEY_DEPTH_MODEL, null)

    fun setDepthModel(value: String) {
        prefs.edit().putString(KEY_DEPTH_MODEL, value).apply()
    }

    fun getStereo3DLevel(): String = prefs.getString(KEY_STEREO_3D_LEVEL, "STANDARD") ?: "STANDARD"

    fun setStereo3DLevel(value: String) {
        prefs.edit().putString(KEY_STEREO_3D_LEVEL, value).apply()
    }

    fun getSuperResolutionMode(): String = prefs.getString(KEY_SUPER_RES_MODE, "OFF") ?: "OFF"

    fun setSuperResolutionMode(value: String) {
        prefs.edit().putString(KEY_SUPER_RES_MODE, value).apply()
    }

    fun getUseNasLocal(): Boolean = prefs.getBoolean(KEY_NAS_LOCAL, false)

    fun setUseNasLocal(value: Boolean) {
        prefs.edit().putBoolean(KEY_NAS_LOCAL, value).apply()
    }

    fun getPlaybackCacheEnabled(): Boolean =
        prefs.getBoolean(KEY_PLAYBACK_CACHE_ENABLED, true)

    fun setPlaybackCacheEnabled(value: Boolean) {
        prefs.edit().putBoolean(KEY_PLAYBACK_CACHE_ENABLED, value).apply()
    }

    fun getPlaybackCacheCapacityGb(): Int =
        prefs.getInt(KEY_PLAYBACK_CACHE_CAPACITY_GB, DEFAULT_PLAYBACK_CACHE_CAPACITY_GB)
            .coerceIn(1, MAX_PLAYBACK_CACHE_CAPACITY_GB)

    fun setPlaybackCacheCapacityGb(value: Int) {
        prefs.edit()
            .putInt(KEY_PLAYBACK_CACHE_CAPACITY_GB, value.coerceIn(1, MAX_PLAYBACK_CACHE_CAPACITY_GB))
            .apply()
    }

    fun getFnConnectPreference(): String =
        prefs.getString(KEY_FN_CONNECT_PREFERENCE, "AUTO") ?: "AUTO"

    fun setFnConnectPreference(value: String) {
        prefs.edit().putString(KEY_FN_CONNECT_PREFERENCE, value).apply()
    }

    fun getAppearanceMode(): String =
        prefs.getString(KEY_APPEARANCE_MODE, "LIGHT") ?: "LIGHT"

    fun setAppearanceMode(value: String) {
        prefs.edit().putString(KEY_APPEARANCE_MODE, value).apply()
    }

    fun getDiagnosticDeviceId(): String {
        val existing = prefs.getString(KEY_DIAGNOSTIC_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val generated = java.util.UUID.randomUUID().toString()
        prefs.edit().putString(KEY_DIAGNOSTIC_DEVICE_ID, generated).apply()
        return generated
    }

    fun getLastBaseUrl(): String = prefs.getString(KEY_LAST_BASE, "") ?: ""

    fun setLastBaseUrl(value: String) {
        prefs.edit().putString(KEY_LAST_BASE, value).apply()
    }

    fun getTrustedHosts(): Set<String> {
        val raw = prefs.getString(KEY_TRUSTED, "") ?: ""
        return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    fun trustHost(host: String) {
        val updated = getTrustedHosts() + host
        prefs.edit().putString(KEY_TRUSTED, updated.joinToString(",")).apply()
    }

    companion object {
        private const val TAG = "ConfigStore"
        private const val SECURE_PREFS = "fntv_secure_config"
        private const val FALLBACK_PREFS = "fntv_private_config"
        internal const val PLAYBACK_PREFS = "fntv_playback_prefs"

        private fun createSecurePreferences(appContext: Context): SharedPreferences {
            return try {
                val masterKey = MasterKey.Builder(appContext)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                EncryptedSharedPreferences.create(
                    appContext,
                    SECURE_PREFS,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
                )
            } catch (error: Throwable) {
                Log.e(TAG, "Keystore-backed preferences unavailable; using private fallback", error)
                appContext.getSharedPreferences(FALLBACK_PREFS, Context.MODE_PRIVATE)
            }
        }
        private const val HISTORY_LIMIT = 12
        private const val KEY_ACCOUNT = "account_v1"
        private const val KEY_HISTORY = "login_history_v1"
        private const val KEY_VOLUME = "player_volume"
        private const val KEY_BRIGHTNESS = "player_brightness"
        private const val KEY_CINEMA_ENABLED = "player_cinema_enabled"
        private const val KEY_IMMERSIVE_ENVIRONMENT = "player_immersive_environment"
        private const val KEY_IMMERSIVE_SEAT_PREFIX = "player_immersive_seat_"
        private const val KEY_SCREEN_LIGHT_INTENSITY = "player_screen_light_intensity"
        private const val KEY_SCREEN_LIGHT_INTENSITY_PREFIX = "player_screen_light_intensity_"
        private const val KEY_IMMERSIVE_ENV_BRIGHTNESS = "player_immersive_env_brightness"
        private const val KEY_IMMERSIVE_ENV_BRIGHTNESS_PREFIX = "player_immersive_env_brightness_"
        private const val KEY_SPATIAL_DATA_REQUESTED = "spatial_data_permission_requested"
        private const val KEY_HDR_BRIGHTNESS = "player_hdr_brightness"
        private const val KEY_VIDEO_SATURATION = "player_video_saturation"
        private const val KEY_VIDEO_CONTRAST = "player_video_contrast"
        private const val KEY_HIGH_NITS_CLIP = "player_high_nits_clip"
        private const val KEY_COLOR_VIVID = "player_color_vivid"
        private const val KEY_HDR_DARK_DETAIL = "player_hdr_dark_detail"
        private const val KEY_WIDE_OUTPUT = "player_wide_output"
        private const val KEY_HIGH_BIT_DEPTH = "player_high_bit_depth"
        private const val KEY_SPATIAL_AUDIO = "player_spatial_audio_v2"
        private const val KEY_SUBTITLE_3D_DISTANCE = "player_subtitle_3d_distance"
        private const val KEY_SUBTITLE_HEIGHT = "player_subtitle_height_percent"
        private const val KEY_SUBTITLE_DELAY_MS = "player_subtitle_delay_ms"
        private const val KEY_SUBTITLE_FONT_SIZE = "player_subtitle_font_size_percent"
        private const val KEY_SCREEN_SCALE = "player_screen_scale"
        private const val KEY_VR_FOV = "player_vr_fov"
        private const val KEY_VR_FOV_V2 = "player_vr_fov_v2"
        private const val KEY_VR_SCREEN_DISTANCE = "player_vr_screen_distance"
        private const val KEY_VR_HUD_OFFSET = "player_vr_hud_offset"
        private const val KEY_VR_HUD_X = "player_vr_hud_x"
        private const val KEY_VR_HUD_POSITION_X = "player_vr_hud_position_x"
        private const val KEY_VR_HUD_POSITION_Y = "player_vr_hud_position_y"
        private const val KEY_VR_HUD_POSITION_Z = "player_vr_hud_position_z"
        private const val KEY_AUTO_SKIP = "player_auto_skip"
        private const val KEY_FORCE_HEVC_H264 = "player_force_hevc_h264"
        private const val KEY_FORCE_SDR = "player_force_sdr"
        private const val KEY_DECODER_MODE = "player_decoder_mode"
        private const val KEY_SHOW_VIDEO_DETAILS = "player_show_video_details"
        private const val KEY_DOLBY_VISION = "player_dolby_vision"
        private const val KEY_FORMAT = "player_format"
        private const val KEY_STEREO_3D_LEVEL = "player_stereo_3d_level"
        private const val KEY_DEPTH_MODEL = "player_depth_model"
        private const val KEY_SUPER_RES_MODE = "player_super_res_mode"
        private const val KEY_NAS_LOCAL = "player_nas_local"
        private const val KEY_PLAYBACK_CACHE_ENABLED = "player_playback_cache_enabled"
        private const val KEY_PLAYBACK_CACHE_CAPACITY_GB = "player_playback_cache_capacity_gb"
        private const val DEFAULT_PLAYBACK_CACHE_CAPACITY_GB = 5
        private const val MAX_PLAYBACK_CACHE_CAPACITY_GB = 50
        val PLAYBACK_CACHE_CAPACITY_OPTIONS_GB = listOf(1, 2, 5, 10, 20)
        private const val KEY_FN_CONNECT_PREFERENCE = "fn_connect_preference"
        private const val KEY_APPEARANCE_MODE = "appearance_mode"
        private const val KEY_DIAGNOSTIC_DEVICE_ID = "diagnostic_device_id"
        private const val KEY_LAST_BASE = "last_base_url"
        private const val KEY_TRUSTED = "trusted_hosts"
    }
}
