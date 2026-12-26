package fr.kakito.hacamerasatellite.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import fr.kakito.hacamerasatellite.R
import fr.kakito.hacamerasatellite.audio.LocalTts
import fr.kakito.hacamerasatellite.config.AppSettings
import fr.kakito.hacamerasatellite.config.SecretsStore
import fr.kakito.hacamerasatellite.config.SettingsStore
import fr.kakito.hacamerasatellite.ha.HaClient
import fr.kakito.hacamerasatellite.motion.NormalizedZone
import fr.kakito.hacamerasatellite.service.SatelliteService
import fr.kakito.hacamerasatellite.system.CapabilityProbe
import fr.kakito.hacamerasatellite.system.NetworkInfo
import java.util.concurrent.Executors

/**
 * Single-screen UI: status dashboard + settings + feature-gate matrix +
 * zone drawing over the latest frame + test buttons. Classic Views on
 * purpose (no Compose): smallest footprint on old phones.
 */
class MainActivity : Activity() {

    private lateinit var settings: AppSettings
    private lateinit var secrets: SecretsStore
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ha-ui-worker").apply { isDaemon = true }
    }
    private var zones: MutableList<NormalizedZone> = mutableListOf()
    private var activityTts: LocalTts? = null

    private lateinit var tvStatus: TextView
    private lateinit var tvFeatures: TextView
    private lateinit var tvLog: TextView
    private lateinit var etHaUrl: EditText
    private lateinit var etHaToken: EditText
    private lateinit var etWebhookId: EditText
    private lateinit var etDeviceName: EditText
    private lateinit var spinnerAi: Spinner
    private lateinit var tvLanToken: TextView
    private lateinit var tvZones: TextView
    private lateinit var seekSensitivity: SeekBar
    private lateinit var tvSensitivity: TextView
    private lateinit var spinnerFps: Spinner
    private lateinit var etCooldown: EditText
    private lateinit var switchMotion: Switch
    private lateinit var switchStream: Switch
    private lateinit var switchTts: Switch
    private lateinit var etTtsText: EditText
    private lateinit var switchPush: Switch
    private lateinit var switchBoot: Switch
    private lateinit var etTestSpeak: EditText
    private lateinit var etAttachmentMedia: EditText
    private lateinit var ivFrame: ImageView
    private lateinit var zonesOverlay: ZonesOverlayView

    private val fpsOptions = listOf(1, 2, 3, 5)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        bindViews()
        settings = SettingsStore.load(this)
        secrets = SecretsStore(this)
        zones = settings.zones.toMutableList()
        populateFromSettings()
        wireButtons()
        refreshFeatures()
        refreshLanInfo()
        refreshFrame()
        updateZonesUi()
        requestCorePermissionsIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        refreshFrame()
    }

    // --------------------------------------------------------------- binding

    private fun bindViews() {
        tvStatus = findViewById(R.id.tv_status)
        tvFeatures = findViewById(R.id.tv_features)
        tvLog = findViewById(R.id.tv_log)
        etHaUrl = findViewById(R.id.et_ha_url)
        etHaToken = findViewById(R.id.et_ha_token)
        etWebhookId = findViewById(R.id.et_webhook_id)
        etDeviceName = findViewById(R.id.et_device_name)
        spinnerAi = findViewById(R.id.spinner_ai)
        tvLanToken = findViewById(R.id.tv_lan_token)
        tvZones = findViewById(R.id.tv_zones)
        seekSensitivity = findViewById(R.id.seek_sensitivity)
        tvSensitivity = findViewById(R.id.tv_sensitivity)
        spinnerFps = findViewById(R.id.spinner_fps)
        etCooldown = findViewById(R.id.et_cooldown)
        switchMotion = findViewById(R.id.switch_motion)
        switchStream = findViewById(R.id.switch_stream)
        switchTts = findViewById(R.id.switch_tts)
        etTtsText = findViewById(R.id.et_tts_text)
        switchPush = findViewById(R.id.switch_push)
        switchBoot = findViewById(R.id.switch_boot)
        etTestSpeak = findViewById(R.id.et_test_speak)
        etAttachmentMedia = findViewById(R.id.et_attachment_media)
        ivFrame = findViewById(R.id.iv_frame)
        zonesOverlay = findViewById(R.id.zones_overlay)
    }

    private fun populateFromSettings() {
        etHaUrl.setText(settings.haBaseUrl)
        etHaToken.setText(if (secrets.haToken.isNotBlank()) "••••••••••" else "")
        etWebhookId.setText(secrets.haWebhookId)
        etDeviceName.setText(settings.deviceName)
        seekSensitivity.progress = settings.sensitivityPercent.coerceIn(1, 100)
        tvSensitivity.text = "Sensitivity: ${settings.sensitivityPercent} " +
            "(pixel threshold ${settings.pixelDeltaThreshold()})"
        spinnerFps.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            fpsOptions.map { "$it fps" }
        )
        val fpsIdx = fpsOptions.indexOf(settings.analysisFps).coerceAtLeast(0)
        spinnerFps.setSelection(fpsIdx)
        etCooldown.setText(settings.cooldownSeconds.toString())
        switchMotion.isChecked = settings.motionEnabled
        switchStream.isChecked = settings.streamingEnabled
        switchTts.isChecked = settings.localTtsOnMotion
        etTtsText.setText(settings.motionTtsText)
        switchPush.isChecked = settings.pushStateToHa
        switchBoot.isChecked = settings.autostartOnBoot
        spinnerAi.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            listOf(settings.aiTaskEntityId.takeIf { it.isNotBlank() } ?: "(tap “List ai_task entities”)")
        )
        zonesOverlay.zones = zones.toList()
        zonesOverlay.onZoneDrawn = { zone ->
            zones += zone
            updateZonesUi()
            log("Zone added: ${zone.encode()} — tap Save settings to persist")
        }
    }

    private fun wireButtons() {
        seekSensitivity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val p = progress.coerceIn(1, 100)
                val tmp = settings.copy(sensitivityPercent = p)
                tvSensitivity.text = "Sensitivity: $p (pixel threshold ${tmp.pixelDeltaThreshold()})"
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        findViewById<Button>(R.id.btn_clear_zones).setOnClickListener {
            zones.clear()
            updateZonesUi()
            log("Zones cleared — tap Save settings to persist (empty = whole frame)")
        }
        findViewById<Button>(R.id.btn_refresh_frame).setOnClickListener {
            refreshFrame()
            refreshStatus()
        }
        findViewById<Button>(R.id.btn_save).setOnClickListener {
            saveAll()
            Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
            refreshStatus()
        }
        findViewById<Button>(R.id.btn_start).setOnClickListener {
            saveAll()
            if (!hasCameraPermission()) {
                requestCorePermissionsIfNeeded()
                toast("Grant camera (and microphone) permission first, then tap Start")
                return@setOnClickListener
            }
            try {
                startForegroundService(SatelliteService.startIntent(this))
                log("Service starting… (polling status)")
            } catch (t: Throwable) {
                log("Start failed: ${t.javaClass.simpleName} ${t.message}")
            }
            pollServiceStatus()
        }
        findViewById<Button>(R.id.btn_stop).setOnClickListener {
            stopService(SatelliteService.startIntent(this))
            log("Service stopping…")
            refreshStatusSoon()
            pollServiceStatus()
        }
        findViewById<Button>(R.id.btn_list_ai).setOnClickListener { listAiTasks() }
        findViewById<Button>(R.id.btn_register_companion).setOnClickListener {
            registerCompanion()
        }
        findViewById<Button>(R.id.btn_regen_lan).setOnClickListener {
            saveAll()
            secrets.regenerateLanToken()
            refreshLanInfo()
            log("LAN token regenerated — update your HA endpoint config")
        }
        findViewById<Button>(R.id.btn_test_speak).setOnClickListener {
            val text = etTestSpeak.text.toString().ifBlank { "Hello from the camera satellite" }
            val service = SatelliteService.instance
            if (service != null) {
                service.speakNow(text)
            } else {
                val tts = activityTts ?: LocalTts(this).also { activityTts = it }
                tts.speak(text)
            }
            log("Speak requested: $text")
        }
        findViewById<Button>(R.id.btn_snapshot_ai).setOnClickListener { testSnapshotToAi() }
        findViewById<Button>(R.id.btn_mic_test).setOnClickListener { micTest() }
    }

    // -------------------------------------------------------------- actions

    private fun saveAll() {
        settings.haBaseUrl = etHaUrl.text.toString()
        settings.deviceName = etDeviceName.text.toString().ifBlank { "phone-satellite" }
        val tokenText = etHaToken.text.toString()
        // The field shows a mask when a token already exists; only replace
        // the stored token when the user typed something different from it.
        if (tokenText.isNotBlank() && !tokenText.all { it == '•' }) {
            secrets.haToken = tokenText.trim()
        }
        secrets.haWebhookId = etWebhookId.text.toString().trim()
        settings.aiTaskEntityId = spinnerAi.selectedItem?.toString()
            ?.takeIf { it.startsWith("ai_task.") } ?: settings.aiTaskEntityId
        settings.zones = zones.toList()
        settings.sensitivityPercent = seekSensitivity.progress.coerceIn(1, 100)
        settings.analysisFps = fpsOptions.getOrElse(spinnerFps.selectedItemPosition) { 3 }
        settings.cooldownSeconds = etCooldown.text.toString().toIntOrNull() ?: 10
        settings.motionEnabled = switchMotion.isChecked
        settings.streamingEnabled = switchStream.isChecked
        settings.localTtsOnMotion = switchTts.isChecked
        settings.motionTtsText = etTtsText.text.toString().ifBlank { "Motion detected" }
        settings.pushStateToHa = switchPush.isChecked
        settings.autostartOnBoot = switchBoot.isChecked
        SettingsStore.save(this, settings)
        SatelliteService.instance?.reloadSettings()
        refreshLanInfo()
    }

    private fun haClient(): HaClient = HaClient(
        baseUrlProvider = { settings.haBaseUrl },
        tokenProvider = { secrets.haToken },
        webhookIdProvider = { secrets.haWebhookId },
        webhookSecretProvider = { secrets.webhookSecret }
    )

    private fun listAiTasks() {
        saveAll()
        if (settings.haBaseUrl.isBlank() || secrets.haToken.isBlank()) {
            log("Set HA base URL and token first (Save, then List)")
            return
        }
        log("Listing ai_task.* entities from HA…")
        executor.execute {
            try {
                val entities = haClient().listAiTaskEntities()
                runOnUiThread {
                    val adapter = ArrayAdapter(
                        this, android.R.layout.simple_spinner_dropdown_item,
                        if (entities.isEmpty()) listOf("(none found — create/configure an AI Task entity in HA)")
                        else entities
                    )
                    spinnerAi.adapter = adapter
                    val idx = entities.indexOf(settings.aiTaskEntityId)
                    if (idx >= 0) spinnerAi.setSelection(idx)
                    log(
                        if (entities.isEmpty()) "No ai_task.* entities returned by HA"
                        else "Found ${entities.size}: $entities — pick one, then Save"
                    )
                }
            } catch (t: Throwable) {
                runOnUiThread { log("List failed: ${t.message ?: t.javaClass.simpleName}") }
            }
        }
    }

    private fun registerCompanion() {
        saveAll()
        if (settings.haBaseUrl.isBlank() || secrets.haToken.isBlank()) {
            log("Set HA base URL and token first (Save, then Register)")
            return
        }
        log("Registering companion device (experimental)…")
        executor.execute {
            try {
                val (webhookId, secret, deviceId) = haClient().registerCompanionDevice(
                    deviceName = settings.deviceName,
                    existingDeviceId = settings.companionDeviceId
                )
                secrets.haWebhookId = webhookId
                secrets.webhookSecret = secret
                settings.companionDeviceId = deviceId
                settings.companionRegistered = true
                SettingsStore.save(this@MainActivity, settings)
                runOnUiThread {
                    etWebhookId.setText(webhookId)
                    log("Registered. Webhook id stored encrypted. State push now uses companion sensor updates.")
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    log("Registration failed (${t.message ?: t.javaClass.simpleName}). " +
                        "Manual webhook-trigger setup (README) is the primary path.")
                }
            }
        }
    }

    private fun testSnapshotToAi() {
        saveAll()
        val entity = settings.aiTaskEntityId
        if (entity.isBlank()) {
            log("Pick an ai_task entity first (List → pick → Save)")
            return
        }
        val attachment = etAttachmentMedia.text.toString().trim()
        if (attachment.isBlank()) {
            log("Enter the attachment media-content-id (media-source://camera/… of a HA camera " +
                "entity pointing at this phone's /snapshot.jpg). See README example automation.")
            return
        }
        if (SatelliteService.instance == null) {
            log("Start the service first so the phone serves a snapshot frame on the LAN")
            return
        }
        log("Asking HA $entity to evaluate the latest snapshot…")
        executor.execute {
            try {
                val result = haClient().evaluate(
                    entityId = entity,
                    taskName = "phone snapshot check",
                    attachmentMediaContentId = attachment
                )
                runOnUiThread {
                    log("HA evaluate HTTP ${result.code}: ${result.body.take(400)}")
                }
            } catch (t: Throwable) {
                runOnUiThread { log("Evaluate failed: ${t.message ?: t.javaClass.simpleName}") }
            }
        }
    }

    private fun micTest() {
        val granted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val lowLatency = packageManager.hasSystemFeature(PackageManager.FEATURE_AUDIO_LOW_LATENCY)
        val sb = StringBuilder()
        sb.append("Mic probe (Phase 2 Wyoming satellite is not built yet):\n")
        sb.append("RECORD_AUDIO granted: $granted\n")
        sb.append("FEATURE_AUDIO_LOW_LATENCY: $lowLatency\n")
        if (!granted) {
            sb.append("Grant the microphone permission, then test again.")
            log(sb.toString())
            return
        }
        // Create (but do not start) an AudioRecord to prove the path works.
        var record: AudioRecord? = null
        try {
            val minBuf = AudioRecord.getMinBufferSize(
                16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            record = AudioRecord(
                MediaRecorder.AudioSource.MIC, 16_000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                minBuf.coerceAtLeast(1024)
            )
            sb.append("AudioRecord 16kHz mono init: ")
                .append(if (record.state == AudioRecord.STATE_INITIALIZED) "OK" else "FAILED")
                .append(" (min buffer $minBuf bytes)")
        } catch (t: Throwable) {
            sb.append("AudioRecord failed: ${t.javaClass.simpleName}")
        } finally {
            try {
                record?.release()
            } catch (_: Throwable) {
            }
        }
        sb.append("\nOnly one mic owner at a time: when Phase 2 satellite is enabled, ")
        sb.append("disable the Companion app wake word (see README).")
        log(sb.toString())
    }

    // --------------------------------------------------------------- refresh

    private fun refreshStatus() {
        val service = SatelliteService.instance
        tvStatus.text = if (service != null) {
            "Status:\n${service.statusSummaryText()}"
        } else {
            "Status: service stopped.\nTap “Start service” after granting permissions and saving settings."
        }
    }

    private fun refreshStatusSoon() {
        tvStatus.postDelayed({ refreshStatus() }, 800)
    }

    /**
     * Poll the service instance for a few seconds after Start/Stop so the
     * log line reaches a definite outcome instead of sitting on
     * "Service starting…" forever (which is how a failed foreground start
     * used to present). The detailed cause, if any, is in the Status
     * block ("Last error: …" + permission states).
     */
    private var pollAttempts = 0
    private fun pollServiceStatus() {
        pollAttempts = 0
        val tick = object : Runnable {
            override fun run() {
                pollAttempts++
                refreshStatus()
                val instance = SatelliteService.instance
                if (instance != null) {
                    tvLog.text = "Service instance up — see Status block " +
                        "(camera/pipelines start on a worker thread)"
                    return
                }
                if (pollAttempts < 8) {
                    tvStatus.postDelayed(this, 1000)
                } else {
                    tvLog.text = "Service did not stay up — read the Status block " +
                        "above (Last error + Permissions) and tap “Refresh preview frame”"
                }
            }
        }
        tvStatus.postDelayed(tick, 1000)
    }

    private fun refreshFeatures() {
        val features = CapabilityProbe.probe(this, secrets.isEncrypted)
        tvFeatures.text = features.joinToString("\n") { f ->
            "${if (f.active) "● Active  " else "○ Inactive"} ${f.name} — ${f.reason}"
        }
    }

    private fun refreshLanInfo() {
        val lan = NetworkInfo.findLanIpv4()
        val instance = SatelliteService.instance
        val addrDesc = instance?.let { "running (see Status above)" }
            ?: lan?.let { "${it.ip}:${settings.lanPort}" }
            ?: "127.0.0.1:${settings.lanPort} (no LAN interface found)"
        val token = secrets.lanToken
        findViewById<TextView>(R.id.tv_lan_info).text = "Endpoints: http://$addrDesc  " +
            "(/stream.mjpeg, /snapshot.jpg, /status, POST /speak, POST /snapshot)"
        tvLanToken.text = "LAN token (for HA → phone calls): $token"
    }

    private fun refreshFrame() {
        val file = SatelliteService.lastFrameFile(this)
        if (!file.exists() || file.length() == 0L) return
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            var sample = 1
            while (bounds.outWidth / sample > 1280) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeFile(file.absolutePath, opts)
            if (bmp != null) ivFrame.setImageBitmap(bmp)
        } catch (_: Throwable) {
        }
    }

    private fun updateZonesUi() {
        zonesOverlay.zones = zones.toList()
        tvZones.text = if (zones.isEmpty()) {
            "Zones: (none — whole frame monitored)"
        } else {
            "Zones (${zones.size}):\n" + zones.joinToString("\n") { "• ${it.encode()}" }
        }
    }

    private fun log(message: String) {
        tvLog.text = message
        Toast.makeText(this, message.take(120), Toast.LENGTH_SHORT).show()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    // ------------------------------------------------------------ permissions

    private fun hasCameraPermission(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun requestCorePermissionsIfNeeded() {
        val wanted = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            wanted += Manifest.permission.CAMERA
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            wanted += Manifest.permission.RECORD_AUDIO
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            wanted += Manifest.permission.POST_NOTIFICATIONS
        }
        if (wanted.isNotEmpty()) {
            @Suppress("DEPRECATION")
            requestPermissions(wanted.toTypedArray(), REQUEST_PERMISSIONS)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_PERMISSIONS) {
            refreshFeatures()
            refreshStatus()
        }
    }

    companion object {
        private const val REQUEST_PERMISSIONS = 42
    }
}
