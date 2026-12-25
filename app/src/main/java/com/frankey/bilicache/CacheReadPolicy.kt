package com.frankey.bilicache

internal object CacheReadPolicy {
    private val segment = Regex("[a-zA-Z0-9_-]{1,180}")
    const val MAX_ROWS = 20_000
    const val MAX_DEPTH = 12

    fun folder(path: String): Boolean {
        if (path.isEmpty()) return true
        val segments = path.split('/')
        return segments.size <= MAX_DEPTH && segments.all { segment.matches(it) }
    }

    fun fileName(name: String) = name.equals("entry.json", true) || name.equals("index.json", true) ||
        CacheMetadata.cover.matches(name) || CacheMetadata.video.matches(name) || CacheMetadata.audio.matches(name)

    fun readable(path: String): Boolean =
        !path.startsWith('/') && folder(path.substringBeforeLast('/', "")) && fileName(path.substringAfterLast('/'))
}

internal data class CacheChild(val name: String, val directory: Boolean, val size: Long)

internal object CacheWire {
    const val APP = "com.frankey.bilicache"
    const val SHELL = 2000
    const val STATUS = 1
    const val LIST = 2
    const val OPEN = 3
    const val STOP = 4
    const val OK = 42
    fun address(appId: Int) = "$APP.reader.v1.$appId"
}
