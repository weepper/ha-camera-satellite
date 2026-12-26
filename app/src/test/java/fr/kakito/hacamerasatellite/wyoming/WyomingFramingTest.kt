package fr.kakito.hacamerasatellite.wyoming

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class WyomingFramingTest {

    @Test
    fun roundTripHeaderOnlyMessage() {
        val msg = WyomingMessage("run-satellite")
        val decoded = WyomingFraming.readMessage(ByteArrayInputStream(WyomingFraming.encode(msg)))
        assertEquals(msg, decoded)
    }

    @Test
    fun roundTripAudioChunkWithDataAndPayload() {
        val data = JSONObject()
            .put("rate", 16000)
            .put("width", 2)
            .put("channels", 1)
        val pcm = ByteArray(320) { (it % 128).toByte() }
        val msg = WyomingMessage("audio-chunk", data, pcm)
        val decoded = WyomingFraming.readMessage(ByteArrayInputStream(WyomingFraming.encode(msg)))!!
        assertEquals("audio-chunk", decoded.type)
        assertEquals(16000, decoded.data.getInt("rate"))
        assertEquals(2, decoded.data.getInt("width"))
        assertEquals(1, decoded.data.getInt("channels"))
        assertArrayEquals(pcm, decoded.payload)
    }

    @Test
    fun decoderAcceptsSeparateDataSection() {
        // Upstream style: data carried in a data_length section after the
        // header line, merged on top of any inline header data.
        val extra = JSONObject().put("rate", 44100)
        val header = JSONObject()
            .put("type", "audio-start")
            .put("data", JSONObject().put("width", 2))
            .put("data_length", extra.toString().toByteArray(Charsets.UTF_8).size)
            .put("payload_length", 0)
        val wire = header.toString().toByteArray(Charsets.UTF_8) +
            byteArrayOf('\n'.code.toByte()) +
            extra.toString().toByteArray(Charsets.UTF_8)
        val decoded = WyomingFraming.readMessage(ByteArrayInputStream(wire))!!
        assertEquals("audio-start", decoded.type)
        assertEquals(44100, decoded.data.getInt("rate")) // from data section
        assertEquals(2, decoded.data.getInt("width")) // from header data
    }

    @Test
    fun streamDecoderHandlesSplitAndBatchedChunks() {
        val m1 = WyomingMessage("run-satellite")
        val m2 = WyomingMessage(
            "audio-chunk",
            JSONObject().put("rate", 16000),
            byteArrayOf(1, 2, 3, 4, 5)
        )
        val wire = WyomingFraming.encode(m1) + WyomingFraming.encode(m2)

        // Feed one byte at a time: nothing completes until the last bytes.
        val decoder = WyomingStreamDecoder()
        val out = mutableListOf<WyomingMessage>()
        for (b in wire) {
            out += decoder.feed(byteArrayOf(b))
        }
        assertEquals(2, out.size)
        assertEquals(m1, out[0])
        assertEquals(m2, out[1])

        // Feed everything at once.
        val decoder2 = WyomingStreamDecoder()
        val out2 = decoder2.feed(wire)
        assertEquals(2, out2.size)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), out2[1].payload)
    }

    @Test
    fun streamDecoderKeepsPartialTailForNextFeed() {
        val m1 = WyomingMessage("run-satellite")
        val wire = WyomingFraming.encode(m1)
        val half = wire.size / 2
        val decoder = WyomingStreamDecoder()
        assertTrue(decoder.feed(wire.copyOfRange(0, half)).isEmpty())
        val rest = decoder.feed(wire.copyOfRange(half, wire.size))
        assertEquals(listOf(m1), rest)
    }

    @Test(expected = IllegalStateException::class)
    fun oversizedHeaderRejected() {
        val huge = ByteArray(WyomingFraming.MAX_HEADER_BYTES + 2) { 'x'.code.toByte() }
        WyomingFraming.readMessage(ByteArrayInputStream(huge))
    }
}
