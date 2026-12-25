package com.frankey.bilicache

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class CacheArchiveTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun archive(vararg entries: Pair<String, ByteArray>): ByteArray {
        val data = ByteArrayOutputStream()
        ZipOutputStream(data).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return data.toByteArray()
    }

    @Test
    fun streamsUnknownSizesAndPreservesNestedCachesOnly() {
        val first = "download/987654321098765/c_200000000000001"
        val second = "其他视频/2"
        val payload = ByteArray(1_234_567) { it.toByte() }
        val tiny = byteArrayOf(1, 2, 3)
        val data = archive(
            "$first/16/video.m4s" to payload,
            "$first/16/audio.m4s" to tiny,
            "$first/16/index.json" to tiny,
            "$first/entry.json" to tiny,
            "$first/cover.jpg" to tiny,
            "$first/subtitles/001.subtitle" to tiny,
            "$second/80/" to byteArrayOf(),
            "$second/80/video_16.mp4" to tiny,
            "$second/80/AUDIO-30280.M4S" to tiny,
            "$second/COVER.WEBP" to tiny,
            "unknown.bin" to tiny,
        )
        ZipInputStream(data.inputStream()).use { assertEquals(-1L, it.nextEntry.size) }
        val out = temporary.newFolder()
        val progress = mutableListOf<Long>()
        CacheArchive.extract(data.inputStream(), out) { progress += it }
        assertTrue(progress.zipWithNext().all { (a, b) -> b > a })
        assertEquals(payload.size + 9L * tiny.size, progress.last())
        assertArrayEquals(payload, File(out, "$first/16/video.m4s").readBytes())
        assertEquals(8, out.walkTopDown().count { it.isFile })
        assertTrue(File(out, "$second/80/AUDIO-30280.M4S").isFile)
        assertTrue(File(out, "$first/entry.json").isFile)
        assertTrue(File(out, "$first/cover.jpg").isFile)
        assertFalse(File(out, "unknown.bin").exists())
        assertFalse(File(out, "$first/subtitles").exists())
    }

    @Test
    fun acceptsStoredFilesAndRejectsCorruptContent() {
        val bytes = byteArrayOf(17, 32, 6, 98)
        val data = ByteArrayOutputStream()
        ZipOutputStream(data).use { zip ->
            zip.putNextEntry(ZipEntry("video.m4s").apply {
                method = ZipEntry.STORED
                size = bytes.size.toLong()
                crc = CRC32().apply { update(bytes) }.value
            })
            zip.write(bytes)
        }
        val out = temporary.newFolder()
        val raw = data.toByteArray()
        CacheArchive.extract(raw.inputStream(), out)
        assertArrayEquals(bytes, File(out, "video.m4s").readBytes())
        val payload = raw.indices.first { raw.asList().subList(it, it + bytes.size) == bytes.asList() }
        raw[payload] = 0
        assertThrows(IllegalStateException::class.java) {
            CacheArchive.extract(raw.inputStream(), temporary.newFolder())
        }
    }

    @Test
    fun rejectsTraversalAbsolutePathsAndOversizedDepth() {
        for (invalid in listOf(
            "../entry.json", "folder/../entry.json", "/entry.json", "C:/entry.json",
            "a\\..\\entry.json", "a//entry.json", "a/".repeat(13) + "entry.json",
        )) {
            val data = archive(invalid to byteArrayOf(1))
            assertThrows(IllegalStateException::class.java) {
                CacheArchive.extract(data.inputStream(), temporary.newFolder())
            }
        }
        assertFalse(File(temporary.root, "entry.json").exists())
    }

    @Test
    fun refusesCaseCollisionsAndExistingFiles() {
        val out = temporary.newFolder()
        val data = archive("a/video.m4s" to byteArrayOf(1), "a/VIDEO.m4s" to byteArrayOf(2))
        assertThrows(IllegalStateException::class.java) { CacheArchive.extract(data.inputStream(), out) }
        assertArrayEquals(byteArrayOf(1), File(out, "a/video.m4s").readBytes())
        assertThrows(IllegalStateException::class.java) { CacheArchive.extract(data.inputStream(), out) }
    }

    @Test
    fun rejectsOversizeMetadataEvenWhenDeflateOmitsItsLength() {
        val data = archive("entry.json" to ByteArray(2 * 1024 * 1024 + 1))
        val out = temporary.newFolder()
        assertThrows(IllegalStateException::class.java) { CacheArchive.extract(data.inputStream(), out) }
        assertTrue(File(out, "entry.json").length() <= 2 * 1024 * 1024)
    }

    @Test
    fun rejectsEmptyAndUnrecognizedArchives() {
        for (data in listOf(byteArrayOf(1, 2), archive(), archive("text.txt" to byteArrayOf(3)))) {
            assertThrows(IllegalStateException::class.java) {
                CacheArchive.extract(data.inputStream(), temporary.newFolder())
            }
        }
    }
}
