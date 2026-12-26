package fr.kakito.hacamerasatellite.system

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaCodecList
import android.os.Build

/** One row of the feature-gate matrix shown in Settings. */
data class FeatureStatus(
    val name: String,
    val active: Boolean,
    val reason: String
)

/**
 * Runtime capability probes. The guiding rule: feature-gate by API level
 * and hardware, degrade gracefully, never crash on old devices. Every
 * feature gets a line in Settings: Active / Inactive + reason.
 */
object CapabilityProbe {

    fun probe(context: Context, secretsEncrypted: Boolean): List<FeatureStatus> {
        val out = mutableListOf<FeatureStatus>()
        val pm = context.packageManager

        // --- Camera2 back camera + hardware level ---
        var hasBackCamera = false
        var hwLevelName = "unknown"
        var hasJpeg = false
        var hasYuv = false
        try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            if (cm != null) {
                for (id in cm.cameraIdList) {
                    val chars = cm.getCameraCharacteristics(id)
                    val facing = chars.get(CameraCharacteristics.LENS_FACING)
                    if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                        hasBackCamera = true
                        hwLevelName = when (chars.get(
                            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                        ) {
                            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                            else -> "LIMITED"
                        }
                        val map = chars.get(
                            CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
                        )
                        hasJpeg = map?.getOutputSizes(android.graphics.ImageFormat.JPEG)
                            ?.isNotEmpty() == true
                        hasYuv = map?.getOutputSizes(android.graphics.ImageFormat.YUV_420_888)
                            ?.isNotEmpty() == true
                    }
                }
            }
        } catch (t: Throwable) {
            hwLevelName = "probe failed (${t.javaClass.simpleName})"
        }
        out += FeatureStatus(
            "Camera2 back camera",
            hasBackCamera && hasYuv,
            if (!hasBackCamera) "no back-facing camera found"
            else "hardware level $hwLevelName" + if (!hasYuv) " (no YUV_420_888 output)" else ""
        )
        out += FeatureStatus(
            "Full-res JPEG snapshots",
            hasJpeg,
            if (hasJpeg) "JPEG output sizes advertised" else "no JPEG sizes advertised by HAL"
        )
        out += FeatureStatus(
            "Screen-off capture (no preview surface)",
            hasBackCamera && hasYuv,
            "ImageReader-only session; works with screen off on devices whose HAL allows it"
        )

        // --- MediaCodec AVC encoder (future RTSP/H.264; probe only in Phase 1) ---
        var hasAvc = false
        try {
            val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            for (info in codecs.codecInfos) {
                if (!info.isEncoder) continue
                if (info.supportedTypes.any { it.equals("video/avc", ignoreCase = true) }) {
                    hasAvc = true
                    break
                }
            }
        } catch (_: Throwable) {
        }
        out += FeatureStatus(
            "H.264/AVC encoder (Phase 2 RTSP)",
            hasAvc,
            if (hasAvc) "encoder present; RTSP encode is a Phase 2 / non-goal-by-default feature"
            else "no AVC encoder advertised — RTSP path would be unavailable on this device"
        )

        // --- Thermal listener API 29+ ---
        val api29 = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        out += FeatureStatus(
            "Thermal-status listener",
            api29,
            if (api29) "API ${Build.VERSION.SDK_INT} supports OnThermalStatusChangedListener"
            else "requires API 29+ (device is API ${Build.VERSION.SDK_INT}); fps stays fixed"
        )

        // --- Low-latency audio (Phase 2 Wyoming mic) ---
        val lowLatency = pm.hasSystemFeature(PackageManager.FEATURE_AUDIO_LOW_LATENCY)
        out += FeatureStatus(
            "Low-latency AudioRecord (Phase 2)",
            lowLatency,
            when {
                !lowLatency -> "FEATURE_AUDIO_LOW_LATENCY not advertised; satellite mic would add latency"
                Build.VERSION.SDK_INT < 26 -> "unreachable (minSdk 26)"
                else -> "advertised; Wyoming satellite arrives in Phase 2"
            }
        )

        // --- Wake word (Phase 2) ---
        out += FeatureStatus(
            "On-device wake word (Phase 2)",
            false,
            "not in Phase 1 — openWakeWord/TFLite pluggable model lands with the Wyoming satellite"
        )

        // --- Encrypted secrets ---
        out += FeatureStatus(
            "Encrypted secret storage",
            secretsEncrypted,
            if (secretsEncrypted) "EncryptedSharedPreferences (AndroidKeyStore)"
            else "platform keystore unavailable; falling back to app-private prefs (see README)"
        )

        // --- Boot autostart ---
        out += FeatureStatus(
            "Boot autostart",
            true,
            "BOOT_COMPLETED receiver present; OEM battery savers (and Android 12+ background-FGS " +
                "rules) may still block it — whitelist the app in battery settings"
        )

        // --- Network / mDNS (Phase 2 NSD used to advertise Wyoming) ---
        out += FeatureStatus(
            "mDNS advertising (Phase 2)",
            pm.hasSystemFeature(PackageManager.FEATURE_WIFI),
            if (pm.hasSystemFeature(PackageManager.FEATURE_WIFI)) {
                "_wyoming._tcp advertisement arrives in Phase 2"
            } else {
                "no Wi-Fi feature advertised"
            }
        )
        return out
    }
}
