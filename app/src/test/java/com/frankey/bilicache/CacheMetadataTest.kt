package com.frankey.bilicache

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheMetadataTest {
    @Test
    fun parentEntrySuppliesTitleIdAndMilliseconds() {
        val index = JSONObject("""{"video":[],"audio":[]}""")
        val entry = JSONObject(
            """{"title":"示例","page_data":{"part":"示例"},"bvid":"BV17ihjtyxs4","total_time_milli":1213012}"""
        )
        val records = listOf(index, entry)
        assertEquals("示例", records.firstNotNullOfOrNull(CacheMetadata::title))
        assertEquals("BV17ihjtyxs4", CacheMetadata.bvid(records))
        assertEquals(1213012L, records.firstNotNullOfOrNull(CacheMetadata::durationMs))
    }

    @Test
    fun prefersExplicitMixedCaseIdToUnrelatedNumericFallback() {
        val index = JSONObject("""{"aid":170001,"bvid":"BV"}""")
        val entry = JSONObject("""{"page_data":{"bvid":"bv1MK3N43EBr"}}""")
        assertEquals("BV1MK3N43EBr", CacheMetadata.bvid(listOf(index, entry)))
        assertEquals("BV17x411w7KC", CacheMetadata.bvid(listOf(index)))
        assertNull(CacheMetadata.bvid(listOf(JSONObject("""{"bvid":null}"""))))
    }

    @Test
    fun distinctPagesKeepThePartName() {
        val entry = JSONObject("""{"title":"课程","page_data":{"part":"第二讲"},"duration":3}""")
        assertEquals("课程 · 第二讲", CacheMetadata.title(entry))
        assertEquals(3000L, CacheMetadata.durationMs(entry))
    }

    @Test
    fun onlyMatchesCompleteStreamNames() {
        for (file in listOf("video.m4s", "VIDEO_16.M4S", "video-1.mp4", "video7.m4s")) {
            assertTrue(file, CacheMetadata.video.matches(file))
        }
        assertTrue(CacheMetadata.audio.matches("Audio_30280.m4s"))
        assertTrue(CacheMetadata.cover.matches("Cover.JPG"))
        for (file in listOf("myvideo.m4s", "video.m4s.tmp", "video-.mp4", "video1xm4s")) {
            assertFalse(file, CacheMetadata.video.matches(file))
        }
    }
}
