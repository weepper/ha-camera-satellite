package fr.kakito.hacamerasatellite.ha

import android.os.Build
import android.util.Log
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Minimal Home Assistant REST client (HttpURLConnection only — no OkHttp,
 * no Google libraries). Talks to whatever HA URL the user configured.
 *
 * The bearer token is read from [tokenProvider] per call, sent only in the
 * Authorization header to the configured HA host, and never logged.
 */
class HaClient(
    private val baseUrlProvider: () -> String,
    private val tokenProvider: () -> String,
    private val webhookIdProvider: () -> String = { "" },
    private val webhookSecretProvider: () -> String = { "" }
) {

    data class HttpResult(val code: Int, val body: String) {
        val isSuccess: Boolean get() = code in 200..299
    }

    private fun baseUrl(): String = baseUrlProvider().trim().trimEnd('/')

    /** GET /api/states, filtered to the ai_task domain (user picks one). */
    @Throws(IOException::class)
    fun listAiTaskEntities(): List<String> {
        val result = get("/api/states")
        if (!result.isSuccess) {
            throw IOException("GET /api/states failed: HTTP ${result.code}")
        }
        return HaPayloads.parseAiTaskEntityIds(result.body)
    }

    /**
     * POST /api/services/ai_task/evaluate?return_response=true
     * Returns the raw response body on success so callers can show it.
     */
    @Throws(IOException::class)
    fun evaluate(
        entityId: String,
        taskName: String = "phone snapshot check",
        attachmentMediaContentId: String? = null,
        questions: Map<String, HaPayloads.AiTaskQuestion> = HaPayloads.defaultSnapshotQuestions()
    ): HttpResult {
        val body = HaPayloads.buildEvaluateBody(
            entityId = entityId,
            taskName = taskName,
            questions = questions,
            attachmentMediaContentId = attachmentMediaContentId
        )
        return post(
            "/api/services/ai_task/evaluate?return_response=true",
            body.toString(),
            bearer = true
        )
    }

    /** POST /api/services/ai_task/generate_data?return_response=true. */
    @Throws(IOException::class)
    fun generateData(
        entityId: String,
        taskName: String,
        instructions: String,
        attachmentMediaContentId: String? = null
    ): HttpResult {
        val body = HaPayloads.buildGenerateDataBody(
            entityId, taskName, instructions, attachmentMediaContentId
        )
        return post(
            "/api/services/ai_task/generate_data?return_response=true",
            body.toString(),
            bearer = true
        )
    }

    /**
     * Push one state update to the user's configured HA webhook.
     *
     * Two shapes are understood by HA webhooks:
     *  - generic webhook trigger automations expect the flat payload as-is;
     *  - companion-registered devices expect {"type": ..., "data": ...}
     *    (see [HaPayloads.buildCompanionSensorUpdate]).
     *
     * `payloadJson` is chosen by the caller (service) accordingly. Returns
     * false (does not throw) when no webhook/base URL is configured or HA is
     * unreachable — callers treat push failure as a queue-and-continue case,
     * never as a fatal error.
     */
    fun pushWebhook(payloadJson: String): Boolean {
        val base = baseUrl()
        val webhookId = webhookIdProvider().trim()
        if (base.isBlank() || webhookId.isBlank()) return false
        return try {
            val result = post("/api/webhook/$webhookId", payloadJson, bearer = false)
            if (!result.isSuccess) {
                Log.w(TAG, "webhook push HTTP ${result.code}")
            }
            result.isSuccess
        } catch (e: Exception) {
            Log.w(TAG, "webhook push failed (${e.javaClass.simpleName})")
            false
        }
    }

    /**
     * Companion-style registration (optional/experimental alternative to a
     * hand-made webhook trigger). POSTs /api/mobile_app/registrations with
     * the long-lived token and returns (webhookId, secret, deviceId).
     * Field set follows the companion app registration API; some HA
     * versions are pickier than others, hence "experimental" in the UI.
     */
    @Throws(IOException::class)
    fun registerCompanionDevice(
        deviceName: String,
        existingDeviceId: String
    ): Triple<String, String, String> {
        val deviceId = existingDeviceId.ifBlank { UUID.randomUUID().toString() }
        val body = JSONObject()
        body.put("device_id", deviceId)
        body.put("device_name", deviceName)
        body.put("manufacturer", Build.MANUFACTURER ?: "unknown")
        body.put("model", Build.MODEL ?: "unknown")
        body.put("os_version", "Android ${Build.VERSION.RELEASE ?: "?"} (API ${Build.VERSION.SDK_INT})")
        body.put("app_id", "fr.kakito.hacamerasatellite")
        body.put("app_version", "0.1.0")
        body.put("device_type", "android")
        body.put("supports_encryption", false)
        body.put("encryption_key", "")
        val result = post("/api/mobile_app/registrations", body.toString(), bearer = true)
        if (!result.isSuccess) {
            throw IOException("registration failed: HTTP ${result.code}")
        }
        val json = JSONObject(result.body)
        val webhookId = json.optString("webhook_id", "")
        val secret = json.optString("secret", "")
        if (webhookId.isBlank()) throw IOException("registration response had no webhook_id")
        return Triple(webhookId, secret, deviceId)
    }

    @Throws(IOException::class)
    private fun get(path: String): HttpResult {
        val conn = openConnection(path, "GET", bearer = true)
        return readResult(conn)
    }

    @Throws(IOException::class)
    private fun post(path: String, jsonBody: String, bearer: Boolean): HttpResult {
        val conn = openConnection(path, "POST", bearer)
        conn.setRequestProperty("Content-Type", "application/json")
        conn.doOutput = true
        conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
        return readResult(conn)
    }

    @Throws(IOException::class)
    private fun openConnection(path: String, method: String, bearer: Boolean): HttpURLConnection {
        val base = baseUrl()
        require(base.isNotBlank()) { "HA base URL not configured" }
        val conn = URL(base + path).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 10_000
        conn.readTimeout = 30_000
        conn.setRequestProperty("Accept", "application/json")
        if (bearer) {
            val token = tokenProvider()
            require(token.isNotBlank()) { "HA token not configured" }
            conn.setRequestProperty("Authorization", "Bearer $token")
        }
        val secret = webhookSecretProvider()
        if (!bearer && secret.isNotBlank()) {
            // Companion sensor-state webhooks are authenticated by the
            // registration secret in some setups; sending it as a header is
            // harmless for plain webhook triggers (they ignore it).
            conn.setRequestProperty("X-HomeAssistant-Secret", secret)
        }
        return conn
    }

    private fun readResult(conn: HttpURLConnection): HttpResult {
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.readBytes()?.toString(Charsets.UTF_8) ?: ""
            HttpResult(code, body)
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val TAG = "HaClient"
    }
}
