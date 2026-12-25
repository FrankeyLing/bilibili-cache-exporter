package com.frankey.bilicache

internal fun exportName(title: String, bvid: String?): String {
    // Leave room for the pending-file prefix and the suffix MediaStore adds for a duplicate.
    val safe = title.replace(Regex("""[\\/:*?"<>|\p{Cc}]+"""), "_")
        .trim { it == '.' || it.isWhitespace() }.ifBlank { "哔哩哔哩视频" }
    var end = minOf(184, safe.length)
    while (end > 0 && (safe[end - 1].isHighSurrogate() || safe.substring(0, end).toByteArray().size > 184)) end--
    return safe.take(end).trimEnd() + bvid?.let { "_$it" }.orEmpty() + ".mp4"
}
