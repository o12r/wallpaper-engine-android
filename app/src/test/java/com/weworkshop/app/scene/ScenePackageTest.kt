package com.weworkshop.app.scene

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

class ScenePackageTest {
    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("scene-test").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    /** Little-endian writer for the pkg header format (length-prefixed strings, int32 fields). */
    private class Le {
        val out = ByteArrayOutputStream()
        fun int(v: Int) = apply { out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()) }
        fun str(s: String) = apply { val b = s.toByteArray(); int(b.size); out.write(b) }
        fun bytes(b: ByteArray) = apply { out.write(b) }
    }

    /** A scene.pkg holding [files] in order, with the given [magic]. */
    private fun pkg(files: List<Pair<String, ByteArray>>, magic: String = "PKGV0019"): ByteArray {
        val w = Le().str(magic).int(files.size)
        var off = 0
        for ((name, data) in files) {
            w.str(name).int(off).int(data.size)
            off += data.size
        }
        files.forEach { w.bytes(it.second) }
        return w.out.toByteArray()
    }

    private fun writePkg(bytes: ByteArray) = File(dir, "scene.pkg").writeBytes(bytes)

    private inline fun assertIoError(contains: String, block: () -> Unit) {
        try {
            block()
            fail("expected an IOException containing \"$contains\"")
        } catch (e: IOException) {
            assertTrue("\"${e.message}\" should contain \"$contains\"", e.message.orEmpty().contains(contains))
        }
    }

    @Test
    fun readsEntriesOfAPackedScene() {
        val json = """{"objects":[]}""".toByteArray()
        val tex = byteArrayOf(1, 2, 3, 4, 5)
        writePkg(pkg(listOf("scene.json" to json, "materials/a.tex" to tex, "empty.txt" to ByteArray(0))))

        ScenePackage.open(dir)!!.use { p ->
            assertTrue(p.has("scene.json"))
            assertTrue(p.has("materials/a.tex"))
            assertFalse(p.has("materials/missing.tex"))
            assertEquals("""{"objects":[]}""", p.readText("scene.json"))
            assertArrayEquals(tex, p.read("materials/a.tex"))
            assertArrayEquals(ByteArray(0), p.read("empty.txt"))
            assertNull(p.read("materials/missing.tex"))
        }
    }

    @Test
    fun namesAreUtf8() {
        writePkg(pkg(listOf("fonts/字体.ttf" to byteArrayOf(9))))
        ScenePackage.open(dir)!!.use { assertArrayEquals(byteArrayOf(9), it.read("fonts/字体.ttf")) }
    }

    @Test
    fun aPackageWinsOverLooseFiles() {
        writePkg(pkg(listOf("scene.json" to "packed".toByteArray())))
        File(dir, "scene.json").writeText("loose")
        ScenePackage.open(dir)!!.use { assertEquals("packed", it.readText("scene.json")) }
    }

    @Test
    fun readsAnUnpackedFolder() {
        File(dir, "scene.json").writeText("{}")
        File(dir, "materials").mkdirs()
        File(dir, "materials/a.tex").writeBytes(byteArrayOf(7, 8))

        ScenePackage.open(dir)!!.use { p ->
            assertTrue(p.has("materials/a.tex"))
            assertFalse(p.has("materials")) // a folder is not an entry
            assertEquals("{}", p.readText("scene.json"))
            assertArrayEquals(byteArrayOf(7, 8), p.read("materials/a.tex"))
            assertNull(p.read("nope.json"))
        }
    }

    @Test
    fun aFolderWithoutASceneIsNotOne() {
        File(dir, "project.json").writeText("{}")
        assertNull(ScenePackage.open(dir))
    }

    @Test
    fun anEmptyPackageAsksForARedownload() {
        writePkg(ByteArray(64))
        assertIoError("incomplete download") { ScenePackage.open(dir) }
    }

    @Test
    fun aWrongMagicIsRefused() {
        writePkg(pkg(listOf("scene.json" to ByteArray(1)), magic = "ZIPV0001"))
        assertIoError("Not a scene package (ZIPV0001)") { ScenePackage.open(dir) }
    }

    @Test
    fun aHugeStringLengthIsRefused() {
        writePkg(Le().int(1_000_000).out.toByteArray() + ByteArray(16))
        assertIoError("bad string length") { ScenePackage.open(dir) }
    }

    @Test
    fun aNegativeEntryCountIsRefused() {
        writePkg(Le().str("PKGV0001").int(-1).out.toByteArray())
        assertIoError("Bad entry count") { ScenePackage.open(dir) }
    }
}
