package fr.kakito.hacamerasatellite.wyoming

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Wyoming protocol framing (Phase 2 satellite will speak this over TCP).
 *
 * Written and unit-tested in Phase 1 so the wire format is locked down
 * before the satellite service exists. Format (upstream wyoming README):
 *
 * ```
 * {"type":"...","data":{...},"data_length":N,"payload_length":M}\n
 * <data_length bytes: UTF-8 JSON object, merged on top of header data>
 * <payload_length bytes: binary, typically PCM audio>
 * ```
 *
 * Our encoder puts `data` inline in the header and never emits a separate
 * data section; our decoder accepts both forms.
 */
data class WyomingMessage(
    val type: String,
    /** Merged header `data` + data-section object (empty object if neither). */
    val data: JSONObject = JSONObject(),
    val payload: ByteArray = ByteArray(0)
) {
    // ByteArray needs content equality for tests/callers.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WyomingMessage) return false
        return type == other.type &&
            data.toString() == other.data.toString() &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = type.hashCode()
        result = 31 * result + data.toString().hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }
}

object WyomingFraming {

    const val MAX_HEADER_BYTES = 64 * 1024
    const val MAX_DATA_BYTES = 1024 * 1024
    const val MAX_PAYLOAD_BYTES = 16 * 1024 * 1024

    fun encode(message: WyomingMessage): ByteArray {
        val header = JSONObject()
        header.put("type", message.type)
        if (message.data.length() > 0) {
            header.put("data", message.data)
        }
        if (message.payload.isNotEmpty()) {
            header.put("payload_length", message.payload.size)
        }
        val out = ByteArrayOutputStream()
        out.write(header.toString().toByteArray(Charsets.UTF_8))
        out.write('\n'.code)
        out.write(message.payload)
        return out.toByteArray()
    }

    /**
     * Blocking read of one message from a socket stream (Phase 2).
     * Returns null on clean EOF before a new header starts.
     */
    fun readMessage(input: InputStream): WyomingMessage? {
        val headerLine = StringBuilder()
        var first = true
        while (true) {
            val b = input.read()
            if (b == -1) {
                if (first) return null
                throw IllegalStateException("EOF inside Wyoming header")
            }
            first = false
            if (b == '\n'.code) break
            headerLine.append(b.toChar())
            if (headerLine.length > MAX_HEADER_BYTES) {
                throw IllegalStateException("Wyoming header too large")
            }
        }
        val header = JSONObject(headerLine.toString())
        return readBody(header, input)
    }

    private fun readBody(header: JSONObject, input: InputStream): WyomingMessage {
        val type = header.getString("type")
        val dataLength = header.optInt("data_length", 0)
        val payloadLength = header.optInt("payload_length", 0)
        require(dataLength in 0..MAX_DATA_BYTES) { "data_length out of range: $dataLength" }
        require(payloadLength in 0..MAX_PAYLOAD_BYTES) {
            "payload_length out of range: $payloadLength"
        }

        val merged = if (header.has("data") && !header.isNull("data")) {
            JSONObject(header.get("data").toString())
        } else {
            JSONObject()
        }
        if (dataLength > 0) {
            val extra = readFully(input, dataLength)
            val extraObj = JSONObject(String(extra, Charsets.UTF_8))
            val keys = extraObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                merged.put(k, extraObj.get(k))
            }
        }
        val payload = if (payloadLength > 0) readFully(input, payloadLength) else ByteArray(0)
        return WyomingMessage(type, merged, payload)
    }

    private fun readFully(input: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var off = 0
        while (off < count) {
            val n = input.read(buf, off, count - off)
            if (n == -1) throw IllegalStateException("EOF inside Wyoming body")
            off += n
        }
        return buf
    }
}

/**
 * Incremental decoder for non-blocking code: feed arbitrary TCP chunks,
 * get back every complete message contained in them. Leftover partial
 * bytes are retained internally.
 */
class WyomingStreamDecoder {
    private var buffer = ByteArray(0)

    @Synchronized
    fun feed(chunk: ByteArray): List<WyomingMessage> {
        if (chunk.isNotEmpty()) {
            buffer = buffer + chunk
        }
        val messages = mutableListOf<WyomingMessage>()
        while (true) {
            val newline = buffer.indexOf('\n'.code.toByte())
            if (newline < 0) break
            val header = JSONObject(String(buffer, 0, newline, Charsets.UTF_8))
            val dataLength = header.optInt("data_length", 0)
            val payloadLength = header.optInt("payload_length", 0)
            require(dataLength in 0..WyomingFraming.MAX_DATA_BYTES)
            require(payloadLength in 0..WyomingFraming.MAX_PAYLOAD_BYTES)
            val total = newline + 1 + dataLength + payloadLength
            if (buffer.size < total) break // wait for the rest of the body
            val bodyStream = buffer.inputStream(newline + 1, total)
            // Reuse the blocking body reader on the buffered slice.
            messages += decodeBody(header, bodyStream, dataLength, payloadLength)
            buffer = buffer.copyOfRange(total, buffer.size)
        }
        return messages
    }

    private fun decodeBody(
        header: JSONObject,
        stream: InputStream,
        dataLength: Int,
        payloadLength: Int
    ): WyomingMessage {
        val type = header.getString("type")
        val merged = if (header.has("data") && !header.isNull("data")) {
            JSONObject(header.get("data").toString())
        } else {
            JSONObject()
        }
        if (dataLength > 0) {
            val extra = stream.readBytes()
            val extraObj = JSONObject(String(extra, Charsets.UTF_8))
            val keys = extraObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                merged.put(k, extraObj.get(k))
            }
        }
        val payload = stream.readBytes()
        return WyomingMessage(type, merged, payload)
    }
}
