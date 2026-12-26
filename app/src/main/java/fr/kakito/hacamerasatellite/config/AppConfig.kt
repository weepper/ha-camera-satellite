package fr.kakito.hacamerasatellite.config

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import fr.kakito.hacamerasatellite.motion.MotionConfig
import fr.kakito.hacamerasatellite.motion.NormalizedZone
import fr.kakito.hacamerasatellite.motion.ZoneCodec
import java.security.SecureRandom

/**
 * All user settings. Non-secret values live in plain preferences; secrets
 * (HA long-lived token, LAN token, companion webhook secret) live only in
 * [SecretsStore]. Nothing secret is ever logged or committed to git.
 */
data class AppSettings(
    var haBaseUrl: String = "",
    var deviceName: String = "phone-satellite",
    var companionDeviceId: String = "",
    var aiTaskEntityId: String = "",
    var zones: List<NormalizedZone> = emptyList(),
    /** 1..100, higher = more sensitive (lower pixel threshold). */
    var sensitivityPercent: Int = 50,
    var analysisFps: Int = 3,
    var cooldownSeconds: Int = 10,
    var motionEnabled: Boolean = true,
    var streamingEnabled: Boolean = true,
    var localTtsOnMotion: Boolean = false,
    var motionTtsText: String = "Motion detected",
    var pushStateToHa: Boolean = true,
    var autostartOnBoot: Boolean = false,
    var lanPort: Int = 8080,
    var companionRegistered: Boolean = false
) {
    fun pixelDeltaThreshold(): Int {
        // 100 (most sensitive) -> 8, 1 (least) -> 60
        val s = sensitivityPercent.coerceIn(1, 100)
        return (60 - (s - 1) * 52 / 99).coerceIn(8, 60)
    }

    fun toMotionConfig(): MotionConfig = MotionConfig(
        pixelDeltaThreshold = pixelDeltaThreshold(),
        minChangedFraction = 0.02f,
        cooldownMs = cooldownSeconds.coerceAtLeast(0) * 1000L,
        zones = zones
    )
}

object SettingsStore {
    private const val PREFS = "settings"

    fun load(context: Context): AppSettings {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return AppSettings(
            haBaseUrl = p.getString("ha_base_url", "") ?: "",
            deviceName = p.getString("device_name", "phone-satellite") ?: "phone-satellite",
            companionDeviceId = p.getString("companion_device_id", "") ?: "",
            aiTaskEntityId = p.getString("ai_task_entity_id", "") ?: "",
            zones = ZoneCodec.decode(p.getString("zones", "")),
            sensitivityPercent = p.getInt("sensitivity_percent", 50),
            analysisFps = p.getInt("analysis_fps", 3),
            cooldownSeconds = p.getInt("cooldown_seconds", 10),
            motionEnabled = p.getBoolean("motion_enabled", true),
            streamingEnabled = p.getBoolean("streaming_enabled", true),
            localTtsOnMotion = p.getBoolean("local_tts_on_motion", false),
            motionTtsText = p.getString("motion_tts_text", "Motion detected")
                ?: "Motion detected",
            pushStateToHa = p.getBoolean("push_state_to_ha", true),
            autostartOnBoot = p.getBoolean("autostart_on_boot", false),
            lanPort = p.getInt("lan_port", 8080),
            companionRegistered = p.getBoolean("companion_registered", false)
        )
    }

    fun save(context: Context, s: AppSettings) {
        val p: SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        p.edit()
            .putString("ha_base_url", s.haBaseUrl.trim().trimEnd('/'))
            .putString("device_name", s.deviceName.ifBlank { "phone-satellite" })
            .putString("companion_device_id", s.companionDeviceId)
            .putString("ai_task_entity_id", s.aiTaskEntityId)
            .putString("zones", ZoneCodec.encode(s.zones))
            .putInt("sensitivity_percent", s.sensitivityPercent)
            .putInt("analysis_fps", s.analysisFps)
            .putInt("cooldown_seconds", s.cooldownSeconds)
            .putBoolean("motion_enabled", s.motionEnabled)
            .putBoolean("streaming_enabled", s.streamingEnabled)
            .putBoolean("local_tts_on_motion", s.localTtsOnMotion)
            .putString("motion_tts_text", s.motionTtsText)
            .putBoolean("push_state_to_ha", s.pushStateToHa)
            .putBoolean("autostart_on_boot", s.autostartOnBoot)
            .putInt("lan_port", s.lanPort)
            .putBoolean("companion_registered", s.companionRegistered)
            .apply()
    }
}

/**
 * Encrypted storage for secrets. If the platform keystore/EncryptedShared-
 * Preferences is unavailable (broken on some ancient ROMs), falls back to
 * plain private preferences and records [isEncrypted] = false so the
 * feature list can say so honestly. Secret *values* are never logged.
 */
class SecretsStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences
    val isEncrypted: Boolean

    init {
        var encrypted: SharedPreferences? = null
        var ok = false
        try {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            encrypted = EncryptedSharedPreferences.create(
                appContext,
                "secrets_encrypted",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
            ok = true
        } catch (t: Throwable) {
            Log.w(TAG, "EncryptedSharedPreferences unavailable (${t.javaClass.simpleName}); " +
                "falling back to private prefs")
        }
        prefs = encrypted
            ?: appContext.getSharedPreferences("secrets_fallback", Context.MODE_PRIVATE)
        isEncrypted = ok
    }

    var haToken: String
        get() = prefs.getString("ha_token", "") ?: ""
        set(v) = prefs.edit().putString("ha_token", v).apply()

    var haWebhookId: String
        get() = prefs.getString("ha_webhook_id", "") ?: ""
        set(v) = prefs.edit().putString("ha_webhook_id", v).apply()

    var webhookSecret: String
        get() = prefs.getString("webhook_secret", "") ?: ""
        set(v) = prefs.edit().putString("webhook_secret", v).apply()

    /** Token HA (and only the LAN) must present to the phone's HTTP endpoints. */
    val lanToken: String
        get() {
            val existing = prefs.getString("lan_token", "") ?: ""
            if (existing.isNotBlank()) return existing
            val generated = generateToken()
            prefs.edit().putString("lan_token", generated).apply()
            return generated
        }

    fun regenerateLanToken(): String {
        val generated = generateToken()
        prefs.edit().putString("lan_token", generated).apply()
        return generated
    }

    private fun generateToken(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "SecretsStore"
    }
}
