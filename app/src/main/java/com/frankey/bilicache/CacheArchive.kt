package com.frankey.bilicache

import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.Locale
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

internal object CacheArchive {
    private const val MIB = 1024L * 1024
    private const val MAX_BYTES = 32 * 1024 * MIB
    private const val RESERVE = 128 * MIB
    private const val MAX_ENTRIES = 20_000
    private const val INVALID_PATH = "压缩包中的文件路径不安全。"
    private const val NO_SPACE = "手机空间不足。请腾出空间或分批导入。"
    private const val BAD_ARCHIVE = "压缩包已损坏或格式不受支持。请重新创建未加密的压缩包。"

    /**
     * Consumes and closes the stream. The caller owns the empty private staging directory
     * and removes it on failure. Progress counts all inflated bytes, including skipped files.
     */
    fun extract(stream: InputStream, directory: File, onProgress: (Long) -> Unit = {}) {
        try {
            ZipInputStream(stream.buffered(64 * 1024)).use { zip ->
                val destination = directory.toPath()
                check(Files.isDirectory(destination, NOFOLLOW_LINKS) &&
                    Files.newDirectoryStream(destination).use { !it.iterator().hasNext() }) {
                    "导入目录必须是新建的空文件夹。"
                }
                unpack(zip, destination.toRealPath(), onProgress)
            }
        } catch (e: FileAlreadyExistsException) {
            throw IllegalStateException("压缩包中的文件重名。", e)
        } catch (e: ZipException) {
            throw IllegalStateException(BAD_ARCHIVE, e)
        } catch (e: EOFException) {
            throw IllegalStateException(BAD_ARCHIVE, e)
        } catch (e: IllegalArgumentException) {
            throw IllegalStateException(BAD_ARCHIVE, e)
        } catch (e: IOException) {
            val message = if (directory.usableSpace <= RESERVE) NO_SPACE else "无法读取压缩包或写入缓存文件。"
            throw IllegalStateException(message, e)
        }
    }

    private fun unpack(zip: ZipInputStream, root: Path, onProgress: (Long) -> Unit) {
        val buffer = ByteArray(64 * 1024)
        val written = HashSet<String>()
        var entries = 0
        var directories = 0
        var total = 0L
        var metadataBytes = 0L
        var reported = 0L
        var available = 0L
        while (true) {
            val entry = zip.nextEntry ?: break
            check(++entries <= MAX_ENTRIES) { "压缩包中的条目超过 2 万个，请分批导入。" }
            val name = entry.name.removeSuffix("/")
            check(name.length in 1..1024) { INVALID_PATH }
            val parts = name.split('/')
            check(parts.all { part ->
                part.isNotEmpty() && part != "." && part != ".." && !part.endsWith('.') &&
                    !part.endsWith(' ') && part.none { it == '\\' || it == ':' || it.isISOControl() } &&
                    part.toByteArray().size <= 255
            }) { INVALID_PATH }

            val leaf = parts.last()
            val keep = !entry.isDirectory && CacheReadPolicy.fileName(leaf)
            val json = keep && leaf.endsWith(".json", ignoreCase = true)
            val limit = when {
                json -> 2 * MIB
                keep && CacheMetadata.cover.matches(leaf) -> 16 * MIB
                else -> MAX_BYTES
            }
            val output = if (keep) {
                check(parts.size - 1 <= CacheReadPolicy.MAX_DEPTH) { "缓存目录超过 12 层，请单独压缩视频所在的文件夹。" }
                check(written.add(name.lowercase(Locale.ROOT))) { "压缩包中的文件重名。" }
                var parent = root
                for (part in parts.dropLast(1)) {
                    parent = parent.resolve(part)
                    if (!Files.isDirectory(parent, NOFOLLOW_LINKS)) {
                        check(++directories <= MAX_ENTRIES) { "压缩包中的目录过多，请分批导入。" }
                        Files.createDirectory(parent)
                    }
                }
                available = root.toFile().usableSpace - RESERVE
                check(available >= 0 && entry.size <= available) { NO_SPACE }
                Files.newOutputStream(parent.resolve(leaf), CREATE_NEW, WRITE)
            } else null

            // A deflated entry with a data descriptor has no size until EOF. Drain even
            // unwanted entries through the same counter instead of skipping via closeEntry.
            output.use { sink ->
                var size = 0L
                while (true) {
                    val count = zip.read(buffer)
                    if (count < 0) break
                    total += count
                    size += count
                    check(total <= MAX_BYTES) { "压缩包解压后超过 32 吉字节，请分批导入。" }
                    check(size <= limit) { "压缩包中的封面或视频信息文件过大。" }
                    if (json) {
                        metadataBytes += count
                        check(metadataBytes <= 32 * MIB) { "压缩包中的视频信息过多，请分批导入。" }
                    }
                    if (sink != null) {
                        check(count <= available) { NO_SPACE }
                        sink.write(buffer, 0, count)
                        available -= count
                    }
                    if (total - reported >= MIB) {
                        onProgress(total)
                        reported = total
                        if (sink != null) available = root.toFile().usableSpace - RESERVE
                    }
                }
            }
            zip.closeEntry()
        }
        check(written.isNotEmpty()) { "压缩包中没有找到哔哩哔哩缓存文件。" }
        if (reported != total) onProgress(total)
    }
}
