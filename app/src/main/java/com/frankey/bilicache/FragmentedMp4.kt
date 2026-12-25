package com.frankey.bilicache

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Flattens a pair of single-track ISO BMFF streams. The trun entries are in decode
 * order. Keeping their composition offsets and the edit list is essential for B frames.
 * Only the sample tables and a bounded copy buffer are retained in memory.
 */
object FragmentedMp4 {
    private const val MAX_BOX = 16 * 1024 * 1024
    private const val MAX_SAMPLES = 4_000_000
    private const val INVALID = "缓存分片不完整或格式不受支持，请在哔哩哔哩中重新缓存。"

    /** Returns false without touching the output for ordinary (non-fragmented) inputs. */
    fun merge(video: FileChannel, audio: FileChannel, output: FileChannel, onProgress: (Int) -> Unit): Boolean {
        val v = source(video) ?: return false
        val a = source(audio) ?: return false
        val movie = v.moov.child("mvhd")
        val scale = movie.timescale()
        val picture = Track(v, "vide", 1)
        val sound = Track(a, "soun", 2)
        val chunks = (picture.chunks + sound.chunks).sortedBy { it.time }
        val ftyp = box("ftyp", binary {
            writeBytes("isom")
            writeInt(512)
            writeBytes("isomiso2iso6mp41")
        })
        val bytes = chunks.sumOf { it.length }
        var offset = ftyp.size + 16L
        for (chunk in chunks) {
            chunk.destination = offset
            offset = Math.addExact(offset, chunk.length)
        }
        val duration = maxOf(picture.movieDuration(scale), sound.movieDuration(scale))
        movie.duration(duration)
        movie.buffer().putInt(movie.size - 4, 3)
        val moov = box("moov", movie, picture.build(scale), sound.build(scale))
        output.truncate(0)
        output.position(0)
        output.send(ByteBuffer.wrap(ftyp))
        output.send(ByteBuffer.wrap(binary {
            writeInt(1)
            writeBytes("mdat")
            writeLong(bytes + 16L)
        }))
        val buffer = ByteBuffer.allocateDirect(512 * 1024)
        var copied = 0L
        var lastProgress = -1
        for (chunk in chunks) {
            var pos = 0L
            while (pos < chunk.length) {
                buffer.clear()
                buffer.limit(minOf(buffer.capacity().toLong(), chunk.length - pos).toInt())
                val n = chunk.file.read(buffer, chunk.start + pos)
                check(n > 0) { INVALID }
                buffer.flip()
                output.send(buffer)
                pos += n
                copied += n
                val progress = (copied * 99.0 / bytes).toInt()
                if (lastProgress != progress) {
                    onProgress(progress)
                    lastProgress = progress
                }
            }
        }
        output.send(ByteBuffer.wrap(moov))
        onProgress(100)
        return true
    }

    private class Chunk(
        val file: FileChannel, val start: Long, val length: Long,
        val samples: Int, val time: Double, var destination: Long = 0,
    )

    private class Source(val file: FileChannel, val moov: ByteArray, val fragments: List<Span>)

    private class Track(private val source: Source, kind: String, private val id: Int) {
        private val trak = source.moov.child("trak")
        private val tkhd = trak.child("tkhd")
        private val mdia = trak.child("mdia")
        private val mdhd = mdia.child("mdhd")
        private val minf = mdia.child("minf")
        private val stsd = minf.child("stbl").child("stsd")
        private val trex = source.moov.child("mvex").child("trex").buffer()
        private val scale = mdhd.timescale()
        private val decode = Runs()
        private val composition = Runs()
        private var hasComposition = false
        private val sizes = ByteArrayOutputStream()
        private val sync = ByteArrayOutputStream()
        private val sizeWriter = DataOutputStream(sizes)
        private val syncWriter = DataOutputStream(sync)
        private var duration = 0L
        private var count = 0
        val chunks = mutableListOf<Chunk>()

        init {
            check(mdia.child("hdlr").type(16) == kind && stsd.buffer().getInt(12) == 1) { INVALID }
            check(stsd.type(20) !in listOf("encv", "enca")) { "此缓存包含受保护的媒体轨道，无法导出。" }
            check(tkhd.buffer().getInt(tkhd.timePosition()) == trex.getInt(12)) { INVALID }
            source.fragments.forEach { readFragment(it) }
            check(count > 0 && sync.size() > 0) { INVALID }
        }

        private fun readFragment(fragment: Span) {
            val traf = source.file.load(fragment).child("traf")
            val header = traf.child("tfhd").buffer(8)
            val flags = header.int
            check(header.int == trex.getInt(12)) { INVALID }
            val base = if (flags and 1 != 0) header.long else fragment.start
            val description = if (flags and 2 != 0) header.int else trex.getInt(16)
            check(description == 1) { INVALID }
            val defaultTime = if (flags and 8 != 0) header.int else trex.getInt(20)
            val defaultSize = if (flags and 16 != 0) header.int else trex.getInt(24)
            val defaultFlags = if (flags and 32 != 0) header.int else trex.getInt(28)
            traf.children("tfdt").singleOrNull()?.let {
                val time = it.buffer(12)
                val startTime = if (it[8].toInt() == 1) time.long else time.uint()
                check(startTime == duration) { "音视频缓存的时间戳不连续，可能缺少分片。" }
            }
            val runs = traf.children("trun")
            check(runs.isNotEmpty()) { INVALID }
            var next = fragment.dataStart
            for (run in runs) {
                val input = run.buffer(8)
                val options = input.int
                val n = input.int
                check(n in 1..(MAX_SAMPLES - count)) { INVALID }
                val start = if (options and 1 != 0) Math.addExact(base, input.int.toLong()) else next
                val firstFlags = if (options and 4 != 0) input.int else defaultFlags
                val time = duration.toDouble() / scale
                var length = 0L
                repeat(n) { index ->
                    val delta = if (options and 0x100 != 0) input.int else defaultTime
                    val size = if (options and 0x200 != 0) input.int else defaultSize
                    val sampleFlags = when {
                        options and 0x400 != 0 -> input.int
                        index == 0 -> firstFlags
                        else -> defaultFlags
                    }
                    val offset = if (options and 0x800 != 0) input.int else 0
                    check(delta > 0 && size > 0 && (offset >= 0 || options ushr 24 == 1)) { INVALID }
                    if (offset != 0) hasComposition = true
                    duration += delta
                    length += size
                    count++
                    decode.add(delta)
                    composition.add(offset)
                    sizeWriter.writeInt(size)
                    if (sampleFlags and 0x10000 == 0) syncWriter.writeInt(count)
                }
                check(!input.hasRemaining() && start >= next && start <= fragment.dataEnd - length) { INVALID }
                chunks.add(Chunk(source.file, start, length, n, time))
                next = start + length
            }
        }

        fun movieDuration(movieScale: Long): Long {
            // A movie tick can cover many audio samples. A synthesized end time
            // must never fall before the last sample, even by a fraction of a tick.
            val ticks = Math.multiplyExact(duration, movieScale)
            return ticks / scale + if (ticks % scale == 0L) 0L else 1L
        }

        fun build(movieScale: Long): ByteArray {
            val trackTime = movieDuration(movieScale)
            tkhd.buffer().putInt(tkhd.timePosition(), id)
            tkhd.duration(trackTime, track = true)
            mdhd.duration(duration)
            val edits = trak.children("edts").singleOrNull()?.let { edts ->
                val list = edts.child("elst")
                val entries = list.buffer(12)
                val n = entries.int
                val originalScale = source.moov.child("mvhd").timescale()
                val wide = list[8].toInt() == 1
                val stride = if (wide) 20 else 12
                check(n >= 0 && n <= entries.remaining() / stride) { INVALID }
                // An open, normal-speed edit starting at zero does nothing. Giving it
                // a finite duration can trim the final audio frame or shift video.
                if (n == 1) {
                    val duration = if (wide) entries.getLong(16) else entries.getInt(16).toLong()
                    val start = if (wide) entries.getLong(24) else entries.getInt(20).toLong()
                    val rate = entries.getInt(16 + stride - 4)
                    if (duration == 0L && start == 0L && rate == 0x10000) return@let byteArrayOf()
                }
                repeat(n) {
                    val pos = entries.position()
                    val old = if (wide) entries.long else entries.uint()
                    // An open-ended fragment edit must specify the full duration in a flat file.
                    val replacement = when {
                        n == 1 && old == 0L -> trackTime
                        movieScale == originalScale -> old
                        else -> (old.toDouble() * movieScale / originalScale + 0.5).toLong()
                    }
                    entries.setTime(pos, replacement, wide)
                    entries.position(pos + stride)
                }
                box("edts", list)
            } ?: byteArrayOf()
            val stsc = binary {
                chunks.forEachIndexed { i, chunk ->
                    if (i == 0 || chunks[i - 1].samples != chunk.samples) {
                        writeInt(i + 1)
                        writeInt(chunk.samples)
                        writeInt(1)
                    }
                }
            }
            val stbl = box(
                "stbl", stsd, decode.finish("stts"),
                if (hasComposition) composition.finish("ctts") else byteArrayOf(),
                if (sync.size() / 4 == count) byteArrayOf() else table("stss", sync.toByteArray(), 4),
                table("stsc", stsc, 12),
                box("stsz", binary {
                    writeLong(0)
                    writeInt(count)
                }, sizes.toByteArray()),
                table("co64", binary { chunks.forEach { writeLong(it.destination) } }, 8)
            )
            val mediaInfo = box("minf", minf.child(if (id == 1) "vmhd" else "smhd"), minf.child("dinf"), stbl)
            return box("trak", tkhd, edits, box("mdia", mdhd, mdia.child("hdlr"), mediaInfo))
        }
    }

    private class Runs {
        private val data = ByteArrayOutputStream()
        private val writer = DataOutputStream(data)
        private var value = 0
        private var length = 0
        private var minimum = 0

        fun add(next: Int) {
            if (next != value) flush()
            value = next
            minimum = minOf(next, minimum)
            length++
        }

        private fun flush() {
            if (length == 0) return
            writer.writeInt(length)
            writer.writeInt(value)
            length = 0
        }

        fun finish(name: String): ByteArray {
            flush()
            val records = data.toByteArray()
            // Store the reorder delay in unsigned composition offsets. Players
            // otherwise shift the decoding timeline when reading signed ctts.
            if (minimum < 0) {
                val entries = records.buffer()
                for (pos in 4 until records.size step 8) {
                    entries.putInt(pos, Math.subtractExact(entries.getInt(pos), minimum))
                }
            }
            return table(name, records, 8)
        }
    }

    private class Span(val start: Long, val length: Long, var dataStart: Long = 0, var dataEnd: Long = 0)

    private fun source(file: FileChannel): Source? {
        val end = file.size()
        var pos = 0L
        var movie: ByteArray? = null
        val fragments = mutableListOf<Span>()
        while (pos < end) {
            val header = file.readBytes(pos, 8)
            val shortSize = header.buffer().uint()
            val length = when (shortSize) {
                0L -> end - pos
                1L -> file.readBytes(pos + 8, 8).buffer().long
                else -> shortSize
            }
            val prefix = if (shortSize == 1L) 16 else 8
            check(length >= prefix && length <= end - pos) { INVALID }
            when (header.type(4)) {
                "moov" -> {
                    check(prefix == 8) { INVALID }
                    movie = file.load(Span(pos, length))
                    if (movie.children("mvex").isEmpty()) return null
                }
                "sidx" -> {
                    check(prefix == 8) { INVALID }
                    checkIndex(file.load(Span(pos, length)), end - pos - length)
                }
                "moof" -> {
                    check(prefix == 8 && fragments.size < 200_000) { INVALID }
                    fragments.add(Span(pos, length))
                }
                "mdat" -> fragments.lastOrNull()?.let {
                    check(it.dataStart == 0L) { INVALID }
                    it.dataStart = pos + prefix
                    it.dataEnd = pos + length
                }
            }
            pos += length
        }
        if (movie == null) return null
        check(fragments.isNotEmpty()) { INVALID }
        return Source(file, movie, fragments)
    }

    // A download can stop exactly at a fragment boundary. All the individual boxes
    // would still be valid, but the index would point past the end of the file.
    private fun checkIndex(index: ByteArray, available: Long) {
        val wide = index[8].toInt() == 1
        val input = index.buffer(if (wide) 28 else 24)
        val first = if (wide) input.long else input.uint()
        check(first in 0..available) { INVALID }
        var remaining = available - first
        val count = input.int and 0xffff
        check(input.remaining() == count * 12) { INVALID }
        repeat(count) {
            remaining -= input.int and Int.MAX_VALUE
            check(remaining >= 0L) { "缓存文件缺少分片，请等待哔哩哔哩完成下载。" }
            input.position(input.position() + 8)
        }
    }

    private fun FileChannel.load(box: Span): ByteArray {
        check(box.length <= MAX_BOX) { INVALID }
        return readBytes(box.start, box.length.toInt())
    }

    private fun FileChannel.readBytes(pos: Long, size: Int): ByteArray {
        val buffer = ByteBuffer.allocate(size)
        while (buffer.hasRemaining()) check(read(buffer, pos + buffer.position()) > 0) { INVALID }
        return buffer.array()
    }

    private fun FileChannel.send(buffer: ByteBuffer) {
        while (buffer.hasRemaining()) check(write(buffer) > 0) { "无法写入下载目录，请检查剩余空间。" }
    }

    private fun ByteArray.buffer(position: Int = 0): ByteBuffer =
        ByteBuffer.wrap(this).also { it.position(position) }

    private fun ByteArray.type(pos: Int) = String(this, pos, 4, Charsets.US_ASCII)
    private fun ByteBuffer.uint() = int.toLong() and 0xffffffffL
    private fun ByteArray.timePosition() = if (this[8].toInt() == 1) 28 else 20
    private fun ByteArray.timescale() = buffer(timePosition()).uint().also { check(it > 0) { INVALID } }

    private fun ByteArray.duration(time: Long, track: Boolean = false) {
        buffer().setTime(timePosition() + if (track) 8 else 4, time, this[8].toInt() == 1)
    }

    private fun ByteBuffer.setTime(pos: Int, time: Long, wide: Boolean) {
        check(time >= 0L && (wide || time <= 0xffffffffL)) { INVALID }
        if (wide) putLong(pos, time) else putInt(pos, time.toInt())
    }

    private fun ByteArray.child(name: String): ByteArray = checkNotNull(children(name).singleOrNull()) { INVALID }

    private fun ByteArray.children(name: String): List<ByteArray> {
        val result = mutableListOf<ByteArray>()
        val input = buffer()
        var pos = 8
        while (pos < size) {
            check(size - pos >= 8) { INVALID }
            val length = input.getInt(pos)
            check(length in 8..(size - pos)) { INVALID }
            if (type(pos + 4) == name) result.add(copyOfRange(pos, pos + length))
            pos += length
        }
        return result
    }

    private fun binary(body: DataOutputStream.() -> Unit): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).apply(body)
        return buffer.toByteArray()
    }

    private fun box(name: String, vararg parts: ByteArray): ByteArray {
        val result = ByteBuffer.allocate(8 + parts.sumOf { it.size })
        result.putInt(result.capacity())
        result.put(name.toByteArray(Charsets.US_ASCII))
        parts.forEach { result.put(it) }
        return result.array()
    }

    private fun table(name: String, data: ByteArray, stride: Int): ByteArray =
        box(name, binary {
            writeInt(0)
            writeInt(data.size / stride)
        }, data)
}
