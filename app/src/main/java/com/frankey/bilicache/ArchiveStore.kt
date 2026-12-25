package com.frankey.bilicache

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Each import has its own private directory. Only publish a complete, readable set. */
internal class ArchiveStore(
    private val context: Context,
    private val preferences: SharedPreferences,
) {
    private val root = File(context.noBackupFilesDir, "imports")
    private val resolver = context.contentResolver
    private val key = "archive_directory"

    val hasCopy: Boolean get() = preferences.contains(key)

    private fun active(): File? = preferences.getString(key, null)
        ?.takeIf { it.matches(Regex("copy-[-0-9a-zA-Z_]+")) }?.let { File(root, it) }

    fun scan(): ScanResult {
        val folder = active()
        check(folder != null && folder.isDirectory) { "找不到导入的副本，请重新分享缓存文件夹。" }
        return BiliCacheParser.scanFiles(resolver, folder)
    }

    fun cleanUnused() {
        val keep = active()
        root.listFiles()?.filter { it != keep && it.name.startsWith("copy-") }?.forEach {
            it.deleteRecursively()
        }
    }

    fun clear() {
        val folder = active()
        check(folder == null || folder.deleteRecursively()) { "未能完全清除副本，请重试。" }
        val editor = preferences.edit().remove(key)
        if (preferences.getString("source", null) == Source.IMPORT.name) editor.remove("source")
        check(editor.commit()) { "清除记录失败，请检查手机剩余空间。" }
        cleanUnused()
    }

    suspend fun load(uri: Uri, onProgress: (Long) -> Unit): ScanResult {
        require(uri.scheme == "content" && !uri.authority.isNullOrBlank() &&
            context.checkUriPermission(uri, Process.myPid(), Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED) {
            "没有收到压缩包的读取授权，请在文件管理器中重新分享。"
        }
        check(root.mkdirs() || root.isDirectory) { "无法创建导入目录，请检查手机剩余空间。" }
        val next = Files.createTempDirectory(root.toPath(), "copy-").toFile()
        var published = false
        try {
            val job = currentCoroutineContext()
            val input = resolver.openInputStream(uri) ?: error("无法打开压缩包，请重新分享缓存文件夹。")
            input.use { stream ->
                CacheArchive.extract(stream, next) { bytes ->
                    job.ensureActive()
                    onProgress(bytes)
                }
            }
            val scan = BiliCacheParser.scanFiles(resolver, next)
            check(scan.videos.isNotEmpty()) {
                scan.warnings.firstOrNull() ?: "压缩包中找不到完整的音视频。请分享 download 文件夹或其中的缓存文件夹。"
            }
            job.ensureActive()
            check(preferences.edit().putString(key, next.name).putString("source", Source.IMPORT.name).commit()) {
                "保存导入记录失败，请检查手机剩余空间。"
            }
            published = true
            cleanUnused()
            return scan
        } finally {
            if (!published) next.deleteRecursively()
        }
    }
}
