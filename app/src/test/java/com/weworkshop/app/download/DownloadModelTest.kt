package com.weworkshop.app.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadQueueTest {
    private fun entry(status: DownloadStatus) = DownloadEntry(1, "t", "", "Video", 0, status)

    @Test
    fun onlyIdleItemsCanBeQueued() {
        assertTrue(DownloadQueue.canEnqueue(null))
        assertTrue(DownloadQueue.canEnqueue(entry(DownloadStatus.Done("Download/WallpaperEngine/1"))))
        assertTrue(DownloadQueue.canEnqueue(entry(DownloadStatus.Failed("boom"))))
        assertFalse(DownloadQueue.canEnqueue(entry(DownloadStatus.Queued)))
        assertFalse(DownloadQueue.canEnqueue(entry(DownloadStatus.Running(0.5f, "x"))))
    }

    @Test
    fun moveShiftsAnItemByDelta() {
        val q = listOf(1L, 2L, 3L, 4L)
        assertEquals(listOf(1L, 3L, 2L, 4L), DownloadQueue.move(q, 2, 1))
        assertEquals(listOf(1L, 2L, 4L, 3L), DownloadQueue.move(q, 4, -1))
        assertEquals(listOf(2L, 3L, 1L, 4L), DownloadQueue.move(q, 1, 2))
    }

    @Test
    fun moveStopsAtTheEnds() {
        val q = listOf(1L, 2L, 3L)
        assertEquals(listOf(2L, 1L, 3L), DownloadQueue.move(q, 2, -10))
        assertEquals(listOf(1L, 3L, 2L), DownloadQueue.move(q, 2, 10))
        assertEquals(q, DownloadQueue.move(q, 1, -1))
        assertEquals(q, DownloadQueue.move(q, 3, 1))
    }

    @Test
    fun moveIgnoresItemsNotQueued() {
        val q = listOf(1L, 2L)
        assertEquals(q, DownloadQueue.move(q, 9, 1))
        assertEquals(emptyList<Long>(), DownloadQueue.move(emptyList(), 9, -1))
    }

    @Test
    fun moveToFrontPutsAnItemFirst() {
        assertEquals(listOf(3L, 1L, 2L), DownloadQueue.moveToFront(listOf(1L, 2L, 3L), 3))
        assertEquals(listOf(1L, 2L), DownloadQueue.moveToFront(listOf(1L, 2L), 1))
        assertEquals(listOf(1L, 2L), DownloadQueue.moveToFront(listOf(1L, 2L), 9))
    }
}

class DownloadIndexTest {
    private val interrupted = { "Interrupted" }

    @Test
    fun typeFromFilesPrefersTheMostCertainMarker() {
        assertEquals("Scene", DownloadIndex.typeFromFileNames(listOf("preview.gif", "scene.pkg", "converted.mp4")))
        assertEquals("Web", DownloadIndex.typeFromFileNames(listOf("index.html", "bg.mp4")))
        assertEquals("Video", DownloadIndex.typeFromFileNames(listOf("project.json", "clip.WEBM")))
        assertEquals("Scene", DownloadIndex.typeFromFileNames(listOf("Scene.PKG")))
        assertNull(DownloadIndex.typeFromFileNames(listOf("project.json", "preview.jpg", "mp4")))
        assertNull(DownloadIndex.typeFromFileNames(emptyList()))
    }

    @Test
    fun projectTypesBecomeTagNames() {
        assertEquals("Scene", DownloadIndex.typeFromProject("scene"))
        assertEquals("Video", DownloadIndex.typeFromProject(" VIDEO "))
        assertEquals("Web", DownloadIndex.typeFromProject("Web"))
        assertNull(DownloadIndex.typeFromProject(""))
        assertNull(DownloadIndex.typeFromProject("   "))
        assertNull(DownloadIndex.typeFromProject(null))
    }

    @Test
    fun finishedAndFailedEntriesSurviveARoundTrip() {
        val entries = listOf(
            DownloadEntry(1, "Done", "https://p/1.jpg", "Video", 1234, DownloadStatus.Done("Download/WallpaperEngine/1")),
            DownloadEntry(2, "Gone", "", "Scene", 0, DownloadStatus.Done(null, filesMissing = true)),
            DownloadEntry(3, "Broken", "", null, 5, DownloadStatus.Failed("No files")),
            DownloadEntry(
                4, "Scanned 雨", "file:///sdcard/Download/WallpaperEngine/4/preview.jpg", "Web", 99,
                DownloadStatus.Done("Download/WallpaperEngine/4"), localDir = "/sdcard/Download/WallpaperEngine/4",
            ),
        )
        val back = DownloadIndex.decode(DownloadIndex.encode(entries, interrupted), interrupted)
        assertEquals(entries.associateBy { it.id }, back)
    }

    @Test
    fun unfinishedEntriesComeBackAsInterrupted() {
        val entries = listOf(
            DownloadEntry(1, "Waiting", "", "Video", 0, DownloadStatus.Queued),
            DownloadEntry(2, "Halfway", "", "Video", 0, DownloadStatus.Running(0.5f, "chunk", 1000)),
        )
        val back = DownloadIndex.decode(DownloadIndex.encode(entries, interrupted), interrupted)
        assertEquals(DownloadStatus.Failed("Interrupted"), back[1]!!.status)
        assertEquals(DownloadStatus.Failed("Interrupted"), back[2]!!.status)
    }

    @Test
    fun decodeFillsMissingOptionalFields() {
        val back = DownloadIndex.decode("""[{"id":7,"title":"Old"},{"id":8,"title":"x","status":"failed"}]""", interrupted)
        assertEquals(DownloadEntry(7, "Old", "", null, 0, DownloadStatus.Failed("Interrupted")), back[7])
        assertEquals(DownloadStatus.Failed("Interrupted"), back[8]!!.status)
    }

    @Test
    fun decodeReadsAnEmptyIndex() {
        assertTrue(DownloadIndex.decode("[]", interrupted).isEmpty())
    }

    @Test
    fun encodeAsksForTheInterruptedTextOnlyWhenNeeded() {
        var asked = 0
        DownloadIndex.encode(listOf(DownloadEntry(1, "t", "", null, 0, DownloadStatus.Done(null)))) { asked++; "x" }
        assertEquals(0, asked)
    }
}
