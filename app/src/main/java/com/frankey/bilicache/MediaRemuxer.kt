package com.frankey.bilicache

import android.content.ContentResolver
import android.content.ContentValues
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import java.nio.ByteBuffer

class MediaRemuxer(private val resolver: ContentResolver) {
    fun export(video: CachedVideo, onProgress: (Int) -> Unit): Uri {
        val values = ContentValues().apply {
            put(MediaColumns.DISPLAY_NAME, exportName(video.title, video.bvid))
            put(MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/BiliCacheExport/")
            put(MediaColumns.IS_PENDING, 1)
        }
        val output = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("无法在下载目录中创建文件。")
        try {
            val merged = ParcelFileDescriptor.AutoCloseInputStream(open(video.videoUri)).use { picture ->
                ParcelFileDescriptor.AutoCloseInputStream(open(video.audioUri)).use { sound ->
                    ParcelFileDescriptor.AutoCloseOutputStream(open(output, "rw")).use { destination ->
                        FragmentedMp4.merge(picture.channel, sound.channel, destination.channel) {
                            onProgress(it.coerceAtMost(99))
                        }
                    }
                }
            }
            if (!merged) copyWithPlatform(video, output, onProgress)

            // A failed writer can leave a valid header with one or both tracks empty.
            withExtractor(output) { file ->
                check(file.trackCount == 2) { "导出文件缺少音轨或视频轨。" }
                for (type in listOf("video/", "audio/")) {
                    val index = file.track(type)
                    file.selectTrack(index)
                    file.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    check(file.sampleTrackIndex == index && file.sampleSize > 0L) { "导出文件中有空轨道。" }
                    file.unselectTrack(index)
                }
            }
            val ready = ContentValues().apply { put(MediaColumns.IS_PENDING, 0) }
            check(resolver.update(output, ready, null, null) == 1) { "系统没有确认导出文件。" }
            return output
        } catch (failure: Throwable) {
            runCatching { resolver.delete(output, null, null) }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    private fun open(uri: Uri, mode: String = "r") =
        resolver.openFileDescriptor(uri, mode) ?: error("系统无法打开媒体文件。")

    private inline fun withExtractor(uri: Uri, block: (MediaExtractor) -> Unit) {
        val extractor = MediaExtractor()
        try {
            open(uri).use { extractor.setDataSource(it.fileDescriptor) }
            block(extractor)
        } finally {
            extractor.release()
        }
    }

    private fun MediaExtractor.track(prefix: String): Int = (0 until trackCount).firstOrNull {
        getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true
    } ?: error("缓存中的媒体轨道无法识别。")

    // Ordinary, non-fragmented track files can be copied by the platform muxer.
    private fun copyWithPlatform(item: CachedVideo, output: Uri, progress: (Int) -> Unit) {
        withExtractor(item.videoUri) { video ->
            withExtractor(item.audioUri) { audio ->
                val vi = video.track("video/")
                val ai = audio.track("audio/")
                val vf = video.getTrackFormat(vi)
                val af = audio.getTrackFormat(ai)
                val duration = maxOf(1L, vf.getLong(MediaFormat.KEY_DURATION, 0), af.getLong(MediaFormat.KEY_DURATION, 0))
                video.selectTrack(vi)
                audio.selectTrack(ai)
                check(video.sampleSize > 0 && audio.sampleSize > 0) { "缓存文件中有空轨道。" }
                open(output, "rwt").use { fd ->
                    val muxer = MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    try {
                        val outVideo = muxer.addTrack(vf)
                        val outAudio = muxer.addTrack(af)
                        if (vf.containsKey(MediaFormat.KEY_ROTATION)) muxer.setOrientationHint(vf.getInteger(MediaFormat.KEY_ROTATION))
                        muxer.start()
                        var buffer = ByteBuffer.allocateDirect(512 * 1024)
                        val info = MediaCodec.BufferInfo()
                        var previous = -1
                        while (video.sampleTrackIndex >= 0 || audio.sampleTrackIndex >= 0) {
                            val picture = audio.sampleTrackIndex < 0 ||
                                (video.sampleTrackIndex >= 0 && video.sampleTime <= audio.sampleTime)
                            val source = if (picture) video else audio
                            val size = source.sampleSize
                            check(size in 1..32L * 1024 * 1024) { "缓存中的媒体帧大小异常。" }
                            check(source.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED == 0) {
                                "此缓存包含受保护的媒体轨道，无法导出。"
                            }
                            if (size > buffer.capacity()) buffer = ByteBuffer.allocateDirect(size.toInt())
                            buffer.clear()
                            check(source.readSampleData(buffer, 0) == size.toInt()) { "缓存流提前结束。" }
                            val flags = if (source.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                                MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                            info.set(0, size.toInt(), source.sampleTime, flags)
                            muxer.writeSampleData(if (picture) outVideo else outAudio, buffer, info)
                            val pct = (info.presentationTimeUs * 100.0 / duration).toInt().coerceIn(0, 99)
                            if (pct > previous) {
                                progress(pct)
                                previous = pct
                            }
                            source.advance()
                        }
                        muxer.stop()
                    } finally {
                        muxer.release()
                    }
                }
            }
        }
    }
}
