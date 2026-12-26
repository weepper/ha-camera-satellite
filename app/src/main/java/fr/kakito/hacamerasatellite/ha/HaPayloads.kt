package fr.kakito.hacamerasatellite.ha

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure builders/parsers for Home Assistant REST payloads (org.json only,
 * unit-testable on the JVM). Nothing here hard-codes a model name, a HA URL,
 * or an entity id — the user picks the `ai_task.*` entity in settings.
 */
object HaPayloads {

    data class AiTaskQuestion(
        val type: String, // "noul" | "choice" | "score"
        val instructions: String,
        val criteriaObject: JSONObject? = null,
        val criteriaList: JSONArray? = null
    )

    /** Attachment in the media-selector shape HA expects. */
    fun attachment(mediaContentId: String, mediaContentType: String = "image/jpeg"): JSONObject {
        val o = JSONObject()
        o.put("media_content_id", mediaContentId)
        o.put("media_content_type", mediaContentType)
        return o
    }

    /**
     * Body for POST /api/services/ai_task/evaluate
     * (evaluate is the current HA service; generate_data is the sibling
     * free-text/structured service — see [buildGenerateDataBody]).
     */
    fun buildEvaluateBody(
        entityId: String,
        taskName: String,
        questions: Map<String, AiTaskQuestion>,
        attachmentMediaContentId: String? = null,
        state: Any? = null
    ): JSONObject {
        val body = JSONObject()
        body.put("entity_id", entityId)
        body.put("task_name", taskName)
        val q = JSONObject()
        for ((id, question) in questions) {
            val qo = JSONObject()
            qo.put("type", question.type)
            qo.put("instructions", question.instructions)
            question.criteriaObject?.let { qo.put("criteria", it) }
            question.criteriaList?.let { qo.put("criteria", it) }
            q.put(id, qo)
        }
        body.put("questions", q)
        if (attachmentMediaContentId != null ) {
            val arr = JSONArray()
            arr.put(attachment(attachmentMediaContentId))
            body.put("attachments", arr)
        }
        if (state != null) body.put("state", state)
        return body
    }

    /** Body for POST /api/services/ai_task/generate_data. */
    fun buildGenerateDataBody(
        entityId: String,
        taskName: String,
        instructions: String,
        attachmentMediaContentId: String? = null
    ): JSONObject {
        val body = JSONObject()
        body.put("entity_id", entityId)
        body.put("task_name", taskName)
        body.put("instructions", instructions)
        if (attachmentMediaContentId != null) {
            val arr = JSONArray()
            arr.put(attachment(attachmentMediaContentId))
            body.put("attachments", arr)
        }
        return body
    }

    /**
     * Parse GET /api/states and return the entity_ids in the `ai_task` domain.
     * Sorted for a stable picker.
     */
    fun parseAiTaskEntityIds(statesJson: String): List<String> {
        val arr = JSONArray(statesJson)
        val ids = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val entityId = arr.optJSONObject(i)?.optString("entity_id", "") ?: ""
            if (entityId.startsWith("ai_task.")) ids += entityId
        }
        return ids.sorted()
    }

    /** Default questions for the "snapshot-to-HA-AI" test button. */
    fun defaultSnapshotQuestions(): Map<String, AiTaskQuestion> = mapOf(
        "person_present" to AiTaskQuestion(
            type = "noul",
            instructions = "Is there a person visible in this image?"
        ),
        "activity" to AiTaskQuestion(
            type = "choice",
            instructions = "What best describes the scene?",
            criteriaObject = JSONObject()
                .put("person", "A person is present")
                .put("pet", "An animal is present, no person")
                .put("vehicle", "A vehicle is present, no person")
                .put("empty", "Nothing of interest is visible")
        )
    )

    /**
     * Generic webhook state payload (flat JSON). The HA side is a
     * webhook-trigger automation (see README) that turns this into template
     * sensors — that is what makes this work on any HA install with no
     * custom integration.
     */
    fun buildWebhookStatePayload(fields: Map<String, Any?>): JSONObject {
        val o = JSONObject()
        o.put("device", "ha-camera-satellite")
        for ((k, v) in fields) {
            if (v != null) o.put(k, v)
        }
        return o
    }

    /**
     * Companion-app style sensor update, used only when the device was
     * registered via /api/mobile_app/registrations. Each entry becomes one
     * sensor entity on the companion device.
     */
    fun buildCompanionSensorUpdate(
        deviceId: String,
        sensors: List<CompanionSensor>
    ): JSONObject {
        val data = JSONArray()
        for (s in sensors) {
            val o = JSONObject()
            o.put("unique_id", s.uniqueId)
            o.put("state", s.state)
            o.put("type", "sensor")
            o.put("icon", s.icon)
            val attrs = JSONObject()
            attrs.put("friendly_name", s.friendlyName)
            s.unitOfMeasurement?.let { attrs.put("unit_of_measurement", it) }
            for ((k, v) in s.attributes) attrs.put(k, v)
            o.put("attributes", attrs)
            data.put(o)
        }
        val root = JSONObject()
        root.put("type", "update_sensor_states")
        root.put("device_id", deviceId)
        root.put("data", data)
        return root
    }

    data class CompanionSensor(
        val uniqueId: String,
        val state: Any,
        val friendlyName: String,
        val icon: String = "mdi:information-outline",
        val unitOfMeasurement: String? = null,
        val attributes: Map<String, Any> = emptyMap()
    )
}
