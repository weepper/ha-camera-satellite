package fr.kakito.hacamerasatellite.ha

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * Bounded on-disk queue for snapshots taken while HA is unreachable
 * (airplane mode / LAN down). Local work — motion detection, TTS, capture —
 * never waits for HA; queued items are replayed oldest-first when HA
 * answers again, and dropped (oldest first) once the cap is hit so a
 * wedged phone can never fill its storage.
 *
 * The replayed payload is the event metadata for the webhook; HA then
 * pulls a *fresh* JPEG from the phone's LAN `/snapshot.jpg` endpoint
 * (see README), because a queued JPEG may be minutes stale by replay time.
 * The queued JPEG itself is kept until the event is accepted, so nothing
 * is lost if the phone dies first.
 */
class SnapshotQueue(context: Context) {

    data class QueuedEvent(
        val id: String,
        val jpegFile: File,
        val metaFile: File,
        val createdAtMs: Long,
        val meta: JSONObject
    )

    private val dir: File = File(context.filesDir, "snapshot-queue").apply { mkdirs() }
    private val lock = Any()

    val size: Int
        get() = synchronized(lock) {
            dir.listFiles { f -> f.name.endsWith(".jpg") }?.size ?: 0
        }

    /**
     * @return the queued event, or null if [jpeg] was empty.
     */
    fun enqueue(jpeg: ByteArray, meta: JSONObject, nowMs: Long): QueuedEvent? {
        if (jpeg.isEmpty()) return null
        val id = nowMs.toString()
        synchronized(lock) {
            trimLocked()
            val jpegFile = File(dir, "$id.jpg")
            val metaFile = File(dir, "$id.json")
            jpegFile.writeBytes(jpeg)
            metaFile.writeText(meta.toString())
            // fsync-ish best effort: app-private file writes are flushed on
            // close by writeBytes/writeText.
            return QueuedEvent(id, jpegFile, metaFile, nowMs, meta)
        }
    }

    /**
     * Replay queued events oldest-first via [deliver]. Stops at the first
     * failure (HA still down) leaving the rest queued. Successfully
     * delivered events are deleted. Runs on the caller's thread — call off
     * the main thread.
     *
     * @return number of events delivered in this pass.
     */
    fun flush(deliver: (QueuedEvent) -> Boolean): Int {
        val pending = synchronized(lock) { listLocked() }
        var delivered = 0
        for (event in pending) {
            val ok = try {
                deliver(event)
            } catch (t: Throwable) {
                Log.w(TAG, "flush delivery failed (${t.javaClass.simpleName})")
                false
            }
            if (!ok) break
            synchronized(lock) {
                event.jpegFile.delete()
                event.metaFile.delete()
            }
            delivered++
        }
        return delivered
    }

    /** Oldest-first snapshot of the queue (metadata only). */
    fun pending(): List<QueuedEvent> = synchronized(lock) { listLocked() }

    private fun listLocked(): List<QueuedEvent> {
        val jpgs = dir.listFiles { f -> f.name.endsWith(".jpg") } ?: return emptyList()
        return jpgs.sortedBy { it.name }.mapNotNull { jpg ->
            val id = jpg.name.removeSuffix(".jpg")
            val metaFile = File(dir, "$id.json")
            val created = id.toLongOrNull() ?: 0L
            val meta = try {
                JSONObject(metaFile.readText())
            } catch (_: Exception) {
                JSONObject()
            }
            QueuedEvent(id, jpg, metaFile, created, meta)
        }
    }

    private fun trimLocked() {
        val excess = (dir.listFiles { f -> f.name.endsWith(".jpg") }?.size ?: 0) - MAX_QUEUED + 1
        if (excess <= 0) return
        val all = dir.listFiles { f -> f.name.endsWith(".jpg") }?.sortedBy { it.name } ?: return
        for (i in 0 until minOf(excess, all.size)) {
            all[i].delete()
            File(dir, all[i].name.removeSuffix(".jpg") + ".json").delete()
            Log.w(TAG, "queue full: dropped oldest snapshot")
        }
    }

    companion object {
        private const val TAG = "SnapshotQueue"
        const val MAX_QUEUED = 50
    }
}
