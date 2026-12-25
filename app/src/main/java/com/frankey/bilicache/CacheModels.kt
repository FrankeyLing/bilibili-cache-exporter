package com.frankey.bilicache

import android.net.Uri

data class CachedVideo(
    val id: String,
    val title: String,
    val bvid: String?,
    val coverUri: Uri?,
    val videoUri: Uri,
    val audioUri: Uri,
    val relativePath: String,
    val durationMs: Long?,
)

data class ScanResult(
    val videos: List<CachedVideo>,
    val warnings: List<String>,
)
