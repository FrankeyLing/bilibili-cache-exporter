package com.frankey.bilicache

import java.io.RandomAccessFile
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FragmentedMp4Test {
    @get:Rule val folder = TemporaryFolder()
    private val output = byteArrayOf(7, 8, 9)
    private val progress = mutableListOf<Int>()

    private fun ints(vararg values: Int): ByteArray =
        ByteBuffer.allocate(values.size * 4).apply { values.forEach { putInt(it) } }.array()

    private fun box(type: String, vararg parts: ByteArray): ByteArray =
        ints(8 + parts.sumOf { it.size }) + type.toByteArray() + parts.fold(byteArrayOf(), ByteArray::plus)

    private fun track(video: Boolean, gap: Int = 0, missing: Int = 0, signed: Boolean = false): ByteArray {
        val name = if (video) "vide" else "soun"
        val codec = if (video) "hvc1" else "mp4a"
        val stsd = box("stsd", ints(0, 1), box(codec, ints(0, 1)))
        val minf = box("minf", box(if (video) "vmhd" else "smhd"), box("dinf"), box("stbl", stsd))
        val rate = ints(0, 0, 0, 1000, 0)
        val mdia = box("mdia", box("mdhd", rate), box("hdlr", ints(0, 0), name.toByteArray()), minf)
        val tkhd = box("tkhd", ints(3, 0, 0, 1, 0, 0))
        val edts = box("edts", box("elst", ints(0, 1, 0, if (video && !signed) 10 else 0, 65536)))
        val trex = box("trex", ints(0, 1, 1, 10, 1, 0))
        val moov = box("moov", box("mvhd", rate, ints(2)), box("trak", tkhd, edts, mdia), box("mvex", trex))
        fun fragment(time: Int, payload: String): ByteArray {
            val tfhd = box("tfhd", ints(0x20000, 1))
            val tfdt = box("tfdt", ints(0, time))
            // Two one-byte samples. Only the first video sample is a sync frame.
            fun moof(offset: Int): ByteArray {
                val run = when {
                    signed -> ints(0x01000c01, 2, offset, 0, 10, 0x10000, -10)
                    video -> ints(0xc01, 2, offset, 0, 10, 0x10000, 0)
                    else -> ints(1, 2, offset)
                }
                return box("moof", box("traf", tfhd, tfdt, box("trun", run)))
            }
            return moof(moof(0).size + 8) + box("mdat", payload.toByteArray())
        }
        val first = fragment(0, if (video) "AB" else "ab")
        val second = fragment(20 + gap, if (video) "CD" else "cd")
        val sidx = box("sidx", ints(0, 1, 1000, 0, 0, 2, first.size, 20, 0, second.size + missing, 20, 0))
        return moov + sidx + first + second
    }

    private fun merge(video: ByteArray, audio: ByteArray, result: java.io.File): Boolean {
        result.writeBytes(output)
        val v = folder.newFile().apply { writeBytes(video) }
        val a = folder.newFile().apply { writeBytes(audio) }
        return v.inputStream().use { vin ->
            a.inputStream().use { ain ->
                RandomAccessFile(result, "rw").use { out ->
                    FragmentedMp4.merge(vin.channel, ain.channel, out.channel) { progress.add(it) }
                }
            }
        }
    }

    @Test fun preservesPayloadTimingAndChunkOffsets() {
        val result = folder.newFile()
        assertTrue(merge(track(true), track(false), result))
        val data = result.readBytes()
        val text = String(data, Charsets.ISO_8859_1)
        val payload = text.indexOf("mdat") + 12
        assertEquals("ABabCDcd", text.substring(payload, payload + 8))
        assertFalse(text.contains("moof"))
        assertFalse(text.contains("mvex"))
        val buffer = ByteBuffer.wrap(data)
        val videoOffsets = text.indexOf("co64") + 12
        val audioOffsets = text.lastIndexOf("co64") + 12
        assertEquals(payload.toLong(), buffer.getLong(videoOffsets))
        assertEquals(payload + 4L, buffer.getLong(videoOffsets + 8))
        assertEquals(payload + 2L, buffer.getLong(audioOffsets))
        assertEquals(payload + 6L, buffer.getLong(audioOffsets + 8))
        val sync = text.indexOf("stss") + 12
        assertEquals(1, buffer.getInt(sync))
        assertEquals(3, buffer.getInt(sync + 4))
        assertEquals(40, buffer.getInt(text.indexOf("elst") + 12))
        assertEquals(10, buffer.getInt(text.indexOf("elst") + 16))
        assertEquals(10, buffer.getInt(text.indexOf("ctts") + 16))
        assertEquals(0, buffer.getInt(text.indexOf("ctts") + 24))
        assertEquals(100, progress.last())
        assertEquals(progress.distinct().sorted(), progress)
    }

    @Test fun convertsSignedReorderingIntoNonNegativeOffsets() {
        val result = folder.newFile()
        assertTrue(merge(track(true, signed = true), track(false), result))
        val data = result.readBytes()
        val text = String(data, Charsets.ISO_8859_1)
        assertTrue(text.indexOf("elst") > text.indexOf("ctts"))
        val ctts = text.indexOf("ctts")
        val buffer = ByteBuffer.wrap(data)
        assertEquals(0, buffer.getInt(ctts + 4))
        assertEquals(20, buffer.getInt(ctts + 16))
        assertEquals(0, buffer.getInt(ctts + 24))
    }

    @Test fun ordinaryMovieLeavesDestinationIntactForFallback() {
        val result = folder.newFile()
        assertFalse(merge(track(true), box("moov", box("trak")), result))
        assertArrayEquals(output, result.readBytes())
    }

    @Test fun rejectsMissingFragmentsAndTimeGapsBeforeWriting() {
        for (input in listOf(track(true, missing = 128), track(true, gap = 1), track(true).copyOf(19))) {
            val result = folder.newFile()
            assertThrows(IllegalStateException::class.java) { merge(input, track(false), result) }
            assertArrayEquals(output, result.readBytes())
        }
    }
}
