package com.frankey.bilicache

import org.json.JSONObject

internal object CacheMetadata {
    val video = Regex("""^video(?:[_-]?\d+)?\.(?:m4s|mp4)$""", RegexOption.IGNORE_CASE)
    val audio = Regex("""^audio(?:[_-]?\d+)?\.(?:m4s|mp4)$""", RegexOption.IGNORE_CASE)
    val cover = Regex("""^cover\.(?:jpe?g|png|webp)$""", RegexOption.IGNORE_CASE)
    private val bvidPattern = Regex("""(?i)^bv[0-9a-z]{10}$""")

    fun title(json: JSONObject): String? {
        val page = json.optJSONObject("page_data")
        val title = json.text("title") ?: page?.text("download_title")
        val part = page?.text("part") ?: page?.text("title")
        return when {
            title == null -> part
            part == null || part == title -> title
            else -> "$title · $part"
        }
    }

    fun bvid(metadata: List<JSONObject>): String? {
        val sources = metadata.flatMap { listOfNotNull(it, it.optJSONObject("page_data")) }
        // The payload uses mixed case. Only the prefix is case insensitive.
        for (source in sources) {
            for (field in listOf("bvid", "bv", "BV")) {
                val value = source.text(field) ?: continue
                if (bvidPattern.matches(value)) return "BV" + value.drop(2)
            }
        }
        for (source in sources) {
            for (field in listOf("avid", "aid")) {
                BiliIdConverter.avToBv(source.optLong(field, -1L))?.let { return it }
            }
        }
        return null
    }

    fun durationMs(json: JSONObject): Long? {
        for (key in listOf("total_time_milli", "timelength")) {
            json.optLong(key, -1L).takeIf { it > 0L }?.let { return it }
        }
        return json.optLong("duration", -1L).takeIf { it in 1..(Long.MAX_VALUE / 1000) }?.times(1000L)
    }

    private fun JSONObject.text(key: String): String? =
        (opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }
}
