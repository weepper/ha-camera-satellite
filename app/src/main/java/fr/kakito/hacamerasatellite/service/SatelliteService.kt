package fr.kakito.hacamerasatellite.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import fr.kakito.hacamerasatellite.audio.LocalTts
import fr.kakito.hacamerasatellite.camera.CameraPipeline
import fr.kakito.hacamerasatellite.config.AppSettings
import fr.kakito.hacamerasatellite.config.SecretsStore
import fr.kakito.hacamerasatellite.config.SettingsStore
import fr.kakito.hacamerasatellite.ha.HaClient
import fr.kakito.hacamerasatellite.ha.HaPayloads
import fr.kakito.hacamerasatellite.ha.SnapshotQueue
import fr.kakito.hacamerasatellite.motion.GrayFrame
import fr.kakito.hacamerasatellite.motion.MotionDetector
import fr.kakito.hacamerasatellite.motion.MotionResult
import fr.kakito.hacamerasatellite.stream.LanCallbacks
import fr.kakito.hacamerasatellite.stream.LanHttpServer
import fr.kakito.hacamerasatellite.system.DeviceStatusReader
import fr.kakito.hacamerasatellite.system.ThermalPolicy
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * The ONE foreground service. It hosts:
 *  - the Camera2 pipeline (analysis frames + JPEG frames),
 *  - motion detection (frame-diff over zones),
 *  - the LAN HTTP server (MJPEG stream + /speak, /snapshot, /status),
 *  - HA pushes (webhook state, snapshot-event queue replay),
 *  - local TTS announcements,
 *  - the thermal listener that degrades fps under heat.
 *
 * Phase 2 adds the Wyoming microphone pipeline into this same service
 * (foregroundServiceType camera|microphone already declared); there will
 * never be a second competing service.
 */
class SatelliteService : Service() {

    @Volatile var settings: AppSettings = AppSettings()
        private set
    @Volatile var thermalStatus: Int = ThermalPolicy.STATUS_NONE
        private set
    @Volatile var effectiveFps: Int = 3
        private set
    @Volatile var lastMotionAtMs: Long = 0
        private set
    @Volatile var lastSnapshotAtMs: Long = 0
        private set
    @Volatile var lastError: String = ""
        private set
    @Volatile var startedAtMs: Long = 0
        private set

    lateinit var secrets: SecretsStore
        private set

    private val detector = MotionDetector(AppSettings().toMotionConfig())
    private lateinit var camera: CameraPipeline
    private lateinit var lanServer: LanHttpServer
    private lateinit var tts: LocalTts
    private lateinit var haClient: HaClient
    private lateinit var queue: SnapshotQueue

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ha-satellite-worker").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null
    private var lastUiFrameWriteMs: Long = 0
    private var pipelinesStarted = false

    private val periodicPush = object : Runnable {
        override fun run() {
            executor.execute {
                pushStatus()
                flushQueue()
            }
            mainHandler.postDelayed(this, STATUS_PUSH_INTERVAL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        startedAtMs = System.currentTimeMillis()
        settings = SettingsStore.load(this)
        secrets = SecretsStore(this)
        detector.config = settings.toMotionConfig()
        effectiveFps = settings.analysisFps
        tts = LocalTts(this)
        queue = SnapshotQueue(this)
        haClient = HaClient(
            baseUrlProvider = { settings.haBaseUrl },
            tokenProvider = { secrets.haToken },
            webhookIdProvider = { secrets.haWebhookId },
            webhookSecretProvider = { secrets.webhookSecret }
        )
        camera = CameraPipeline(this, object : CameraPipeline.Listener {
            override fun onGrayFrame(frame: GrayFrame, atMs: Long) {
                if (!settings.motionEnabled) return
                val result = detector.process(frame, System.currentTimeMillis())
                if (result.motion) handleMotion(result)
            }

            override fun onJpegFrame(jpeg: ByteArray, atMs: Long) {
                lastSnapshotAtMs = atMs
                // Throttled copy for the settings zones-preview image.
                val now = System.currentTimeMillis()
                if (now - lastUiFrameWriteMs > UI_FRAME_INTERVAL_MS) {
                    lastUiFrameWriteMs = now
                    try {
                        File(filesDir, LAST_FRAME_FILE).writeBytes(jpeg)
                    } catch (_: Exception) {
                    }
                }
            }

            override fun onError(message: String) {
                lastError = message
                Log.w(TAG, message)
            }
        })
        lanServer = LanHttpServer(
            port = settings.lanPort,
            tokenProvider = { secrets.lanToken },
            jpegProvider = { camera.latestJpeg },
            jpegAtMsProvider = { camera.latestJpegAtMs },
            callbacks = object : LanCallbacks {
                override fun onSpeak(text: String) {
                    Log.i(TAG, "speak requested via LAN (${text.length} chars)")
                    tts.speak(text)
                }

                override fun onSnapshotRequest(): Boolean {
                    // The pipeline captures continuously at analysis fps, so
                    // the latest JPEG is at most ~1/fps old. A "fresh"
                    // snapshot is that frame; ensure a preview copy exists.
                    return camera.latestJpeg != null
                }

                override fun statusJson(): String = buildStatusJson()
            },
            streamingEnabledProvider = { settings.streamingEnabled }
        )
        createNotificationChannel()
        acquireLocks()
        registerThermalListener()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!startForegroundCompat()) {
            lastError = "could not start foreground service (permission?)"
            Log.w(TAG, lastError)
            stopSelf()
            return START_NOT_STICKY
        }
        // Camera/server startup involves binder + socket work that must not
        // block the main thread (service lifecycle runs there; a block
        // freezes the UI and looks like a stall). startForeground above is
        // already posted synchronously, satisfying the Android 12+ ~5s rule.
        executor.execute { startPipelinesIfNeeded() }
        mainHandler.removeCallbacks(periodicPush)
        mainHandler.postDelayed(periodicPush, STATUS_PUSH_INTERVAL_MS)
        return START_STICKY
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(periodicPush)
        unregisterThermalListener()
        try {
            if (::camera.isInitialized) camera.stop()
        } catch (_: Throwable) {
        }
        try {
            if (::lanServer.isInitialized) lanServer.stop()
        } catch (_: Throwable) {
        }
        try {
            if (::tts.isInitialized) tts.shutdown()
        } catch (_: Throwable) {
        }
        executor.shutdownNow()
        releaseLocks()
        if (instance === this) instance = null
        super.onDestroy()
    }

    /** Speak locally (used by the UI test button and LAN /speak). */
    fun speakNow(text: String) {
        if (::tts.isInitialized) tts.speak(text)
    }

    /** Re-read settings after the user edits them in the UI. */
    fun reloadSettings() {
        settings = SettingsStore.load(this)
        detector.config = settings.toMotionConfig()
        detector.reset()
        val newFps = ThermalPolicy.degradedFps(settings.analysisFps, thermalStatus)
        if (::camera.isInitialized && camera.isRunning && newFps != effectiveFps) {
            effectiveFps = newFps
            executor.execute { if (::camera.isInitialized) camera.restart(newFps) }
        } else {
            effectiveFps = newFps
        }
    }

    fun buildStatusJson(): String {
        val ds = DeviceStatusReader.read(this)
        val o = JSONObject()
        o.put("service", "ha-camera-satellite")
        o.put("running", pipelinesStarted)
        o.put("device_name", settings.deviceName)
        o.put("started_at_ms", startedAtMs)
        o.put("camera_running", if (::camera.isInitialized) camera.isRunning else false)
        o.put("analysis_size", if (::camera.isInitialized) camera.analysisSizeDescription else "—")
        o.put("jpeg_size", if (::camera.isInitialized) camera.jpegSizeDescription else "—")
        o.put("configured_fps", settings.analysisFps)
        o.put("effective_fps", effectiveFps)
        o.put("motion_enabled", settings.motionEnabled)
        o.put("motion", lastMotionAtMs > 0 && System.currentTimeMillis() - lastMotionAtMs <
            settings.cooldownSeconds.coerceAtLeast(1) * 1000L)
        o.put("last_motion_at", if (lastMotionAtMs > 0) lastMotionAtMs else JSONObject.NULL)
        o.put("last_snapshot_at", if (lastSnapshotAtMs > 0) lastSnapshotAtMs else JSONObject.NULL)
        o.put("battery_percent", ds.batteryPercent)
        o.put("battery_temperature_c", ds.batteryTemperatureC ?: JSONObject.NULL)
        o.put("thermal_status", ThermalPolicy.nameOf(thermalStatus))
        o.put("charging", ds.isCharging)
        o.put("queued_snapshots", if (::queue.isInitialized) queue.size else 0)
        o.put("lan_endpoint", if (::lanServer.isInitialized) lanServer.boundDescription else "—")
        o.put("ha_configured", settings.haBaseUrl.isNotBlank())
        o.put("ai_task_entity_id", settings.aiTaskEntityId)
        if (lastError.isNotBlank()) o.put("last_error", lastError)
        return o.toString()
    }

    fun statusSummaryText(): String {
        val ds = DeviceStatusReader.read(this)
        return buildString {
            append("Service: ").append(if (pipelinesStarted) "running" else "stopped")
            append("\nCamera: ")
                .append(if (::camera.isInitialized && camera.isRunning) "running" else "off")
            append("  analysis ").append(
                if (::camera.isInitialized) camera.analysisSizeDescription else "—")
            append("  jpeg ").append(
                if (::camera.isInitialized) camera.jpegSizeDescription else "—")
            append("\nFPS: ").append(effectiveFps).append(" (configured ")
                .append(settings.analysisFps).append(")")
            append("\nThermal: ").append(ThermalPolicy.nameOf(thermalStatus))
            append("  Battery: ").append(ds.batteryPercent).append("%")
            ds.batteryTemperatureC?.let { append("  batt temp ").append(it).append(" °C") }
            if (ds.isCharging) append("  (charging)")
            append("\nLast motion: ")
                .append(if (lastMotionAtMs > 0) java.util.Date(lastMotionAtMs).toString() else "never")
            append("\nLast snapshot: ")
                .append(if (lastSnapshotAtMs > 0) java.util.Date(lastSnapshotAtMs).toString() else "never")
            append("\nQueued snapshots: ").append(if (::queue.isInitialized) queue.size else 0)
            append("\nLAN: ").append(
                if (::lanServer.isInitialized) lanServer.boundDescription else "—")
            append("\nHA: ").append(settings.haBaseUrl.ifBlank { "(not configured)" })
            append("\nAI task: ").append(settings.aiTaskEntityId.ifBlank { "(none chosen)" })
            append("\nPermissions: camera=")
                .append(if (hasPermission(android.Manifest.permission.CAMERA)) "granted" else "DENIED")
                .append(" microphone=")
                .append(if (hasPermission(android.Manifest.permission.RECORD_AUDIO)) "granted" else "denied")
            if (lastError.isNotBlank()) append("\nLast error: ").append(lastError)
        }
    }

    // ------------------------------------------------------------------ motion

    private fun handleMotion(result: MotionResult) {
        lastMotionAtMs = result.atMs
        Log.i(TAG, "motion detected (changed=${result.changedFraction})")
        val jpeg = camera.latestJpeg
        val meta = JSONObject()
        meta.put("event", "motion")
        meta.put("at_ms", result.atMs)
        meta.put("changed_fraction", result.changedFraction.toDouble())
        meta.put("zone_changed_fractions", JSONObject(result.zoneChangedFractions.mapValues { it.value.toDouble() }))
        if (jpeg != null) {
            try {
                queue.enqueue(jpeg, meta, result.atMs)
            } catch (t: Throwable) {
                Log.w(TAG, "snapshot queue failed (${t.javaClass.simpleName})")
            }
        }
        // Instant local announcement (works with HA unreachable).
        if (settings.localTtsOnMotion) {
            tts.speak(settings.motionTtsText)
        }
        executor.execute {
            pushMotionEvent(meta)
            flushQueue()
        }
        updateNotification()
    }

    private fun pushMotionEvent(meta: JSONObject) {
        if (!settings.pushStateToHa) return
        if (::haClient.isInitialized.not()) return
        val payload = if (settings.companionRegistered) {
            HaPayloads.buildCompanionSensorUpdate(
                deviceId = settings.companionDeviceId,
                sensors = listOf(
                    HaPayloads.CompanionSensor(
                        uniqueId = "phone_motion",
                        state = "on",
                        friendlyName = "Phone Motion",
                        icon = "mdi:motion-sensor",
                        attributes = mapOf("device_class" to "occupancy")
                    )
                )
            )
        } else {
            HaPayloads.buildWebhookStatePayload(
                mapOf<String, Any?>(
                    "event" to "motion",
                    "motion" to true,
                    "at_ms" to meta.optLong("at_ms"),
                    "changed_fraction" to meta.optDouble("changed_fraction", 0.0),
                    "last_snapshot_at" to lastSnapshotAtMs
                )
            )
        }
        haClient.pushWebhook(payload.toString())
    }

    private fun pushStatus() {
        if (!settings.pushStateToHa || !::haClient.isInitialized) return
        val ds = DeviceStatusReader.read(this)
        val payload = if (settings.companionRegistered) {
            val motionOn = lastMotionAtMs > 0 &&
                System.currentTimeMillis() - lastMotionAtMs < 30_000L
            HaPayloads.buildCompanionSensorUpdate(
                deviceId = settings.companionDeviceId,
                sensors = listOf(
                    HaPayloads.CompanionSensor(
                        uniqueId = "phone_motion",
                        state = if (motionOn) "on" else "off",
                        friendlyName = "Phone Motion",
                        icon = "mdi:motion-sensor",
                        attributes = mapOf("device_class" to "occupancy")
                    ),
                    HaPayloads.CompanionSensor(
                        uniqueId = "phone_battery",
                        state = ds.batteryPercent,
                        friendlyName = "Phone Battery",
                        icon = "mdi:battery",
                        unitOfMeasurement = "%",
                        attributes = mapOf("device_class" to "battery")
                    ),
                    HaPayloads.CompanionSensor(
                        uniqueId = "phone_thermal",
                        state = ThermalPolicy.nameOf(thermalStatus),
                        friendlyName = "Phone Thermal Status",
                        icon = "mdi:thermometer"
                    ),
                    HaPayloads.CompanionSensor(
                        uniqueId = "phone_fps",
                        state = effectiveFps,
                        friendlyName = "Phone Analysis FPS",
                        icon = "mdi:gauge"
                    )
                )
            )
        } else {
            HaPayloads.buildWebhookStatePayload(
                mapOf<String, Any?>(
                    "event" to "status",
                    "motion" to (lastMotionAtMs > 0 &&
                        System.currentTimeMillis() - lastMotionAtMs <
                            settings.cooldownSeconds.coerceAtLeast(1) * 1000L),
                    "person_event" to false,
                    "last_snapshot_at" to (if (lastSnapshotAtMs > 0) lastSnapshotAtMs else null),
                    "last_motion_at" to (if (lastMotionAtMs > 0) lastMotionAtMs else null),
                    "battery_percent" to ds.batteryPercent,
                    "battery_temperature_c" to ds.batteryTemperatureC,
                    // Android has no SoC temp API on most devices; the
                    // thermal *status* is the honest signal (see findings).
                    "thermal_status" to ThermalPolicy.nameOf(thermalStatus),
                    "charging" to ds.isCharging,
                    "fps" to effectiveFps,
                    "configured_fps" to settings.analysisFps,
                    "queued_snapshots" to queue.size
                )
            )
        }
        haClient.pushWebhook(payload.toString())
    }

    private fun flushQueue() {
        if (!::queue.isInitialized || !::haClient.isInitialized) return
        if (secrets.haWebhookId.isBlank()) return // nowhere to deliver yet
        queue.flush { event ->
            val meta = JSONObject(event.meta.toString())
            meta.put("event", "snapshot_replay")
            meta.put("queued_at_ms", event.createdAtMs)
            val payload = if (settings.companionRegistered) {
                HaPayloads.buildCompanionSensorUpdate(
                    deviceId = settings.companionDeviceId,
                    sensors = listOf(
                        HaPayloads.CompanionSensor(
                            uniqueId = "phone_motion",
                            state = "on",
                            friendlyName = "Phone Motion",
                            icon = "mdi:motion-sensor",
                            attributes = mapOf("device_class" to "occupancy")
                        )
                    )
                )
            } else {
                HaPayloads.buildWebhookStatePayload(
                    mapOf<String, Any?>(
                        "event" to "snapshot_replay",
                        "motion" to true,
                        "queued_at_ms" to event.createdAtMs,
                        "changed_fraction" to meta.optDouble("changed_fraction", 0.0)
                    )
                )
            }
            haClient.pushWebhook(payload.toString())
        }
    }

    // ------------------------------------------------------------- foreground

    private fun startForegroundCompat(): Boolean {
        val notification = buildNotification()
        // Phase 1 never opens the microphone, so we never request the
        // microphone FGS type at runtime (Phase 2 will, once the Wyoming
        // mic pipeline exists). Requesting it here needlessly fails the
        // start on Android 14+ devices where RECORD_AUDIO was denied.
        // The manifest still declares camera|microphone as the maximum
        // allowed set for the service. NOTE: never fall back to the
        // untyped startForeground() on API 29+ — that infers *all*
        // manifest types and needs every matching permission.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (!hasPermission(android.Manifest.permission.CAMERA)) {
                lastError = "camera permission not granted (needed for foreground service)"
                Log.w(TAG, lastError)
                return false
            }
            return try {
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                )
                true
            } catch (t: Throwable) {
                lastError = "startForeground(camera) failed: " +
                    "${t.javaClass.simpleName}: ${t.message}"
                Log.w(TAG, lastError)
                false
            }
        }
        return try {
            startForeground(NOTIFICATION_ID, notification)
            true
        } catch (t: Throwable) {
            lastError = "startForeground failed: ${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, lastError)
            false
        }
    }

    private fun hasPermission(permission: String): Boolean =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private val pipelineLock = Any()

    private fun startPipelinesIfNeeded() {
        synchronized(pipelineLock) {
            if (pipelinesStarted) return
            pipelinesStarted = true
        }
        if (hasPermission(android.Manifest.permission.CAMERA)) {
            effectiveFps = ThermalPolicy.degradedFps(settings.analysisFps, thermalStatus)
            camera.start(effectiveFps)
        } else {
            lastError = "camera permission not granted"
            Log.w(TAG, lastError)
        }
        try {
            lanServer.start()
        } catch (t: Throwable) {
            lastError = "LAN server failed: ${t.message}"
            Log.w(TAG, lastError)
        }
        // First flush attempt shortly after start (e.g. after reboot with
        // queued snapshots from before).
        executor.execute { flushQueue() }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID, "Camera satellite", NotificationManager.IMPORTANCE_LOW
            )
            channel.description = "Shows while motion detection / streaming is running"
            nm?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val motionText = if (lastMotionAtMs > 0) {
            "Last motion ${java.util.Date(lastMotionAtMs)}"
        } else {
            "Watching for motion…"
        }
        return builder
            .setContentTitle("HA Camera Satellite")
            .setContentText("$motionText · ${effectiveFps} fps · thermal ${ThermalPolicy.nameOf(thermalStatus)}")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification() {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIFICATION_ID, buildNotification())
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------- locks

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "ha-camera-satellite:service"
            ).apply { acquire() }
        } catch (_: Throwable) {
        }
        try {
            val wm = getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL
            }
            wifiLock = wm.createWifiLock(mode, "ha-camera-satellite:wifi").apply { acquire() }
        } catch (_: Throwable) {
        }
    }

    private fun releaseLocks() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Throwable) {
        }
        wakeLock = null
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Throwable) {
        }
        wifiLock = null
    }

    // ----------------------------------------------------------------- thermal

    private fun registerThermalListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            thermalStatus = pm.currentThermalStatus
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                onThermalStatusChanged(status)
            }
            thermalListener = listener
            pm.addThermalStatusListener(executor, listener)
        } catch (t: Throwable) {
            Log.w(TAG, "thermal listener unavailable (${t.javaClass.simpleName})")
        }
    }

    private fun unregisterThermalListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val listener = thermalListener ?: return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.removeThermalStatusListener(listener)
        } catch (_: Throwable) {
        }
        thermalListener = null
    }

    private fun onThermalStatusChanged(status: Int) {
        Log.i(TAG, "thermal status -> ${ThermalPolicy.nameOf(status)}")
        thermalStatus = status
        val newFps = ThermalPolicy.degradedFps(settings.analysisFps, status)
        if (newFps != effectiveFps && ::camera.isInitialized && camera.isRunning) {
            effectiveFps = newFps
            // Restarting the session on the worker thread at the new fps:
            // camera HAL does the rest; motion detection keeps running
            // because the detector state is independent of the session.
            camera.restart(newFps)
        }
        updateNotification()
    }

    companion object {
        private const val TAG = "SatelliteService"
        private const val CHANNEL_ID = "camera_satellite"
        private const val NOTIFICATION_ID = 4201
        private const val STATUS_PUSH_INTERVAL_MS = 60_000L
        private const val UI_FRAME_INTERVAL_MS = 5_000L

        const val ACTION_STOP = "fr.kakito.hacamerasatellite.STOP"
        const val LAST_FRAME_FILE = "last_frame.jpg"

        @Volatile var instance: SatelliteService? = null
            private set

        fun startIntent(context: Context): Intent =
            Intent(context, SatelliteService::class.java)

        fun lastFrameFile(context: Context): File = File(context.filesDir, LAST_FRAME_FILE)
    }
}
