package com.frankey.bilicache

/** The files a Bilibili cache folder is made of, and how deep such a folder may nest. */
internal object CacheFiles {
    const val MAX_DEPTH = 12

    fun isCacheFile(name: String) = name.equals("entry.json", true) || name.equals("index.json", true) ||
        CacheMetadata.cover.matches(name) || CacheMetadata.video.matches(name) || CacheMetadata.audio.matches(name)
}
