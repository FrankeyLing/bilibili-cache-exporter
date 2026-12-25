package com.frankey.bilicache

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import java.util.concurrent.CancellationException

/** Only files used by the parser, the cover loader and the remuxer may be opened. */
internal object ReaderFiles {
    fun mime(name: String): String? = when {
        name.equals("entry.json", true) || name.equals("index.json", true) -> "application/json"
        CacheMetadata.cover.matches(name) -> when (name.substringAfterLast('.').lowercase()) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> "image/jpeg"
        }
        CacheMetadata.video.matches(name) -> "video/mp4"
        CacheMetadata.audio.matches(name) -> "audio/mp4"
        else -> null
    }

    fun path(segments: List<String>): String {
        val relative = segments.joinToString("/")
        require(segments.none { '/' in it } && CacheReadPolicy.readable(relative)) {
            "只读助手收到无效的缓存路径。"
        }
        return relative
    }
}

internal class ReaderAccessException(cause: Exception) : IllegalStateException(
    "只读助手无法读取缓存。请重新连接只读助手，然后重新扫描。", cause
)

internal inline fun <T> readFromHelper(block: () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    throw ReaderAccessException(e)
}

/** Private to this application. Each open returns its own seekable, read-only descriptor. */
class CacheContentProvider : ContentProvider() {
    companion object {
        fun root(context: Context): Uri = Uri.Builder()
            .scheme(ContentResolver.SCHEME_CONTENT)
            .authority(context.packageName + ".cache")
            .build()
    }

    override fun onCreate() = true

    override fun getType(uri: Uri): String? = uri.lastPathSegment?.let(ReaderFiles::mime)

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (Binder.getCallingUid() != Process.myUid() || mode != "r") {
            throw SecurityException("只读助手只允许本应用读取缓存。")
        }
        val path = ReaderFiles.path(uri.pathSegments)
        return readFromHelper { CacheReaderClient.open(path) }
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?,
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
