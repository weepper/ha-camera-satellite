package fr.kakito.hacamerasatellite.ha

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HaPayloadsTest {

    @Test
    fun evaluateBodyCarriesChosenEntityAndAttachment() {
        val body = HaPayloads.buildEvaluateBody(
            entityId = "ai_task.user_chosen_one",
            taskName = "phone snapshot check",
            questions = HaPayloads.defaultSnapshotQuestions(),
            attachmentMediaContentId = "media-source://camera.camera.phone"
        )
        assertEquals("ai_task.user_chosen_one", body.getString("entity_id"))
        assertEquals("phone snapshot check", body.getString("task_name"))
        val questions = body.getJSONObject("questions")
        assertEquals("noul", questions.getJSONObject("person_present").getString("type"))
        assertEquals(
            "choice",
            questions.getJSONObject("activity").getString("type")
        )
        val attachments = body.getJSONArray("attachments")
        assertEquals(1, attachments.length())
        assertEquals(
            "media-source://camera.camera.phone",
            attachments.getJSONObject(0).getString("media_content_id")
        )
        assertEquals(
            "image/jpeg",
            attachments.getJSONObject(0).getString("media_content_type")
        )
    }

    @Test
    fun evaluateBodyOmitsAttachmentsWhenNoneGiven() {
        val body = HaPayloads.buildEvaluateBody(
            entityId = "ai_task.x",
            taskName = "t",
            questions = HaPayloads.defaultSnapshotQuestions()
        )
        assertFalse(body.has("attachments"))
    }

    @Test
    fun generateDataBodyHasInstructionsAndNoHardcodedModel() {
        val body = HaPayloads.buildGenerateDataBody(
            entityId = "ai_task.whatever_user_picked",
            taskName = "describe",
            instructions = "What do you see?"
        )
        assertEquals("ai_task.whatever_user_picked", body.getString("entity_id"))
        assertEquals("What do you see?", body.getString("instructions"))
        // The model lives entirely in HA configuration; the app must never
        // name one.
        assertFalse(body.has("model"))
    }

    @Test
    fun parseAiTaskEntitiesFiltersAndSorts() {
        val states = """
            [
              {"entity_id":"sensor.temperature","state":"21"},
              {"entity_id":"ai_task.zeta","state":"idle"},
              {"entity_id":"ai_task.alpha","state":"idle"},
              {"entity_id":"camera.front_door","state":"idle"}
            ]
        """.trimIndent()
        assertEquals(
            listOf("ai_task.alpha", "ai_task.zeta"),
            HaPayloads.parseAiTaskEntityIds(states)
        )
    }

    @Test
    fun webhookPayloadIsFlatAndDropsNulls() {
        val payload = HaPayloads.buildWebhookStatePayload(
            mapOf<String, Any?>(
                "motion" to true,
                "battery_percent" to 87,
                "soc_temperature_c" to null
            )
        )
        assertTrue(payload.getBoolean("motion"))
        assertEquals(87, payload.getInt("battery_percent"))
        assertFalse(payload.has("soc_temperature_c"))
        assertEquals("ha-camera-satellite", payload.getString("device"))
    }

    @Test
    fun companionSensorUpdateShape() {
        val body = HaPayloads.buildCompanionSensorUpdate(
            deviceId = "phone-1",
            sensors = listOf(
                HaPayloads.CompanionSensor(
                    uniqueId = "phone_motion",
                    state = "on",
                    friendlyName = "Phone Motion",
                    icon = "mdi:motion-sensor",
                    unitOfMeasurement = null,
                    attributes = mapOf("device_class" to "occupancy")
                )
            )
        )
        assertEquals("update_sensor_states", body.getString("type"))
        assertEquals("phone-1", body.getString("device_id"))
        val data = body.getJSONArray("data")
        assertEquals("phone_motion", data.getJSONObject(0).getString("unique_id"))
        assertEquals("sensor", data.getJSONObject(0).getString("type"))
    }
}
