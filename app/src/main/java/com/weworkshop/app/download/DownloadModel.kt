package com.weworkshop.app.download

import org.json.JSONArray
import org.json.JSONObject

sealed interface DownloadStatus {
    data object Queued : DownloadStatus
    data class Running(val progress: Float, val message: String, val speedBps: Long = 0) : DownloadStatus
    /** [filesMissing] is set when the folder a finished item points at is gone (deleted elsewhere). */
    data class Done(val exportedTo: String?, val filesMissing: Boolean = false) : DownloadStatus
    data class Failed(val message: String) : DownloadStatus
}

data class DownloadEntry(
    val id: Long,
    val title: String,
    val previewUrl: String,
    val type: String?,
    val fileSize: Long,
    val status: DownloadStatus,
    /** Set for items found by [DownloadManager.scanPublic]: their files are read in place from here. */
    val localDir: String? = null,
)

/** Queue ordering rules of [DownloadManager], free of Android so they can be unit tested. */
internal object DownloadQueue {
    /** Whether an item with this entry may be queued (again): not while it is queued or running. */
    fun canEnqueue(current: DownloadEntry?): Boolean =
        current == null || (current.status !is DownloadStatus.Queued && current.status !is DownloadStatus.Running)

    /** [queue] with [id] moved by [delta] places (negative = earlier), clamped to the ends. */
    fun move(queue: List<Long>, id: Long, delta: Int): List<Long> {
        val i = queue.indexOf(id)
        if (i < 0) return queue
        val j = (i + delta).coerceIn(0, queue.lastIndex)
        return queue.toMutableList().apply { removeAt(i); add(j, id) }
    }

    /** [queue] with [id] first, or unchanged when it isn't queued. */
    fun moveToFront(queue: List<Long>, id: Long): List<Long> =
        if (id in queue) listOf(id) + (queue - id) else queue
}

/** The downloads.json index and the wallpaper-type guesses, free of Android so they can be unit tested. */
internal object DownloadIndex {
    val VIDEO_EXTENSIONS = setOf("mp4", "webm", "mkv", "mov", "m4v")

    /**
     * Wallpaper type from the names of an item's files. A web project can carry an mp4 and a scene
     * can carry its converted video, so the markers are checked in order of certainty.
     */
    fun typeFromFileNames(names: Iterable<String>): String? {
        val lower = names.map { it.lowercase() }
        return when {
            "scene.pkg" in lower -> "Scene"
            "index.html" in lower -> "Web"
            lower.any { it.substringAfterLast('.', "") in VIDEO_EXTENSIONS } -> "Video"
            else -> null
        }
    }

    /** project.json's "type" ("scene", "VIDEO" ...) as a workshop type tag ("Scene", "Video"), or null when blank. */
    fun typeFromProject(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.replaceFirstChar { it.uppercase() }

    /**
     * Index JSON for [entries]. Queued and running items are stored as failed with [interrupted],
     * since a restarted app won't resume them.
     */
    fun encode(entries: Collection<DownloadEntry>, interrupted: () -> String): String {
        val arr = JSONArray()
        for (e in entries) {
            val o = JSONObject()
                .put("id", e.id).put("title", e.title).put("preview", e.previewUrl)
                .put("type", e.type ?: "").put("size", e.fileSize)
            if (e.localDir != null) o.put("dir", e.localDir)
            when (val s = e.status) {
                is DownloadStatus.Done -> {
                    o.put("status", "done").put("exported", s.exportedTo ?: "")
                    if (s.filesMissing) o.put("missing", true)
                }
                is DownloadStatus.Failed -> o.put("status", "failed").put("error", s.message)
                else -> o.put("status", "failed").put("error", interrupted())
            }
            arr.put(o)
        }
        return arr.toString()
    }

    /** Entries read back from index JSON; anything not finished comes back failed ([interrupted] when it has no error). */
    fun decode(text: String, interrupted: () -> String): MutableMap<Long, DownloadEntry> {
        val arr = JSONArray(text)
        val map = mutableMapOf<Long, DownloadEntry>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val id = o.getLong("id")
            val status = when (o.optString("status")) {
                "done" -> DownloadStatus.Done(o.optString("exported").ifEmpty { null }, o.optBoolean("missing"))
                else -> DownloadStatus.Failed(o.optString("error").ifEmpty { interrupted() })
            }
            map[id] = DownloadEntry(
                id, o.getString("title"), o.optString("preview"),
                o.optString("type").ifEmpty { null }, o.optLong("size"), status,
                o.optString("dir").ifEmpty { null },
            )
        }
        return map
    }
}
