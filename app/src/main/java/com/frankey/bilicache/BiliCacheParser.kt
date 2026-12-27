package com.frankey.bilicache

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Environment
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CancellationException

/** Enumerates only the requested filesystem directory. */
object BiliCacheParser {
    private const val PACKAGE = "tv.danmaku.bili"

    /** Where the client keeps its downloads on shared storage. */
    const val CACHE_PATH = "Android/data/$PACKAGE/download"
    private const val MAX_DEPTH = 12
    private const val MAX_METADATA_BYTES = 2 * 1024 * 1024

    private data class Node(val uri: Uri, val name: String, val directory: Boolean, val size: Long? = null)

    fun scanDefault(context: Context): ScanResult {
        val direct = File(Environment.getExternalStorageDirectory(), CACHE_PATH)
        val alias = aliasAndroidPath(direct.path)?.let(::File)
        val root = if (alias != null && alias.isDirectory) alias else direct
        return scanFiles(context.contentResolver, root)
    }

    internal fun scanFiles(resolver: ContentResolver, root: File): ScanResult {
        return scanRoot(resolver, Node(Uri.fromFile(root), root.name, true)) { directory ->
            val folder = File(requireNotNull(directory.uri.path))
            val files = Files.newDirectoryStream(folder.toPath()).use { stream -> stream.map { it.toFile() } }
            files.filterNot { Files.isSymbolicLink(it.toPath()) }.map {
                val isDirectory = it.isDirectory
                Node(Uri.fromFile(it), it.name, isDirectory, if (isDirectory) null else it.length())
            }
        }
    }

    private fun scanRoot(
        resolver: ContentResolver,
        root: Node,
        list: (Node) -> List<Node>,
    ): ScanResult {
        val videos = linkedMapOf<String, CachedVideo>()
        val warnings = mutableListOf<String>()
        val parsed = mutableMapOf<Uri, JSONObject?>()

        fun metadata(file: Node): JSONObject? {
            if (file.uri in parsed) return parsed[file.uri]
            val json = try {
                check((file.size ?: 0L) <= MAX_METADATA_BYTES)
                val stream = requireNotNull(resolver.openInputStream(file.uri))
                stream.use {
                    val data = it.readBytesBounded()
                    JSONObject(String(data, Charsets.UTF_8))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            parsed[file.uri] = json
            return json
        }

        fun visit(folder: Node, relative: String, depth: Int, inherited: List<Node>) {
            val entries = try {
                list(folder)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (depth == 0) throw IllegalStateException(
                    "无法读取目录 " + folder.name + "。请检查目录是否存在。", e
                )
                warnings += "无法读取子目录 $relative"
                return
            }
            val files = entries.filterNot { it.directory }
            val info = files.filter {
                it.name.equals("entry.json", true) || it.name.equals("index.json", true) ||
                    CacheMetadata.cover.matches(it.name)
            }.sortedBy { !it.name.equals("entry.json", true) } + inherited
            val video = files.filter { CacheMetadata.video.matches(it.name) }
            val audio = files.filter { CacheMetadata.audio.matches(it.name) }
            val label = relative.ifBlank { folder.name }
            if (video.isNotEmpty() || audio.isNotEmpty()) {
                when {
                    video.isEmpty() || audio.isEmpty() -> warnings += "$label 缺少视频或音频文件"
                    video.size > 1 || audio.size > 1 -> warnings += "$label 有多个同类文件，无法确定音视频配对"
                    video.single().size == 0L || audio.single().size == 0L -> warnings += "$label 含有空的媒体文件"
                    else -> {
                        val records = info.filter { it.name.endsWith(".json", true) }.mapNotNull(::metadata)
                        val title = records.firstNotNullOfOrNull(CacheMetadata::title)
                            ?: label.substringBeforeLast('/').substringAfterLast('/').ifBlank { "未命名缓存" }
                        if (records.any { !it.optBoolean("is_completed", true) }) {
                            warnings += "《$title》尚未缓存完成"
                        } else {
                            val id = video.single().uri.toString()
                            videos[id] = CachedVideo(
                                id = id,
                                title = title,
                                bvid = CacheMetadata.bvid(records),
                                coverUri = info.firstOrNull { CacheMetadata.cover.matches(it.name) }?.uri,
                                videoUri = video.single().uri,
                                audioUri = audio.single().uri,
                                relativePath = label,
                                durationMs = records.firstNotNullOfOrNull(CacheMetadata::durationMs),
                            )
                            if (records.isEmpty()) warnings += "$label 没有可读的缓存信息，已用目录名代替标题"
                        }
                    }
                }
            }
            for (child in entries.filter { it.directory }) {
                if (depth >= MAX_DEPTH) {
                    warnings += "$label 的目录层数超过 $MAX_DEPTH 层，已跳过更深的子目录"
                    break
                }
                val next = if (relative.isEmpty()) child.name else "$relative/" + child.name
                visit(child, next, depth + 1, info)
            }
        }

        visit(root, "", 0, emptyList())
        return ScanResult(videos.values.sortedBy { it.title.lowercase(Locale.ROOT) }, warnings)
    }

    private fun java.io.InputStream.readBytesBounded(): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = read(buffer)
            if (count < 0) return output.toByteArray()
            check(output.size() + count <= MAX_METADATA_BYTES)
            output.write(buffer, 0, count)
        }
    }
}

/**
 * Emulated storage on Android 11+ is a case-insensitive FUSE filesystem whose lookups ignore
 * Unicode default-ignorable characters, while MediaProvider's cross-app Android/data checks
 * match the raw path.  Putting U+2066 inside the Android segment lets the lookup resolve to the
 * real directory without matching those checks (the same technique Cx File Explorer uses in
 * ax.x6.m0).  Returns null when the path has no Android directory segment.
 */
internal fun aliasAndroidPath(path: String): String? {
    val marker = "/Android/"
    val index = path.indexOf(marker)
    if (index < 0) return null
    return path.substring(0, index + 1) + "\u2066" + path.substring(index + 1)
}
