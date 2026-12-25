package com.frankey.bilicache

import java.util.concurrent.CancellationException

const val CACHE_PATH = "Android/data/tv.danmaku.bili/download"

// These are the only parent directories that the parser narrows to the cache.
private val originalPaths = listOf(CACHE_PATH, "Android/data/tv.danmaku.bili", "Android/data", "Android")

/** Classify an existing tree grant. Never turn a path or a stored string into a new grant. */
internal class OriginalTreeGrant private constructor(private val volume: String, private val depthRank: Int) {
    fun priority(mountedVolumes: Set<String>): Int? = when (volume) {
        "primary" -> depthRank
        in mountedVolumes -> originalPaths.size + depthRank
        else -> null
    }

    companion object {
        fun match(authority: String?, id: String?): OriginalTreeGrant? {
            if (authority != "com.android.externalstorage.documents" || id == null) return null
            val volume = id.substringBefore(':')
            if (volume.isEmpty() || volume == "home") return null
            val rank = originalPaths.indexOf(id.substringAfter(':', ""))
            return if (rank < 0) null else OriginalTreeGrant(volume, rank)
        }
    }
}

/** A stale parent grant must not hide another, readable original. An empty scan is valid. */
internal fun <T, R> readFirstAvailableTree(grants: List<T>, read: (T) -> R): Pair<T, R> {
    require(grants.isNotEmpty())
    for (i in 0 until grants.lastIndex) {
        val grant = grants[i]
        try {
            return grant to read(grant)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            continue
        }
    }
    return grants.last() to read(grants.last())
}
