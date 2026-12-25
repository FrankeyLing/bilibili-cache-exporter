package com.frankey.bilicache

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheReadPolicyTest {
    @Test fun onlyRelativeDirectoriesWithinTheDepthLimitAreAccepted() {
        assertTrue(CacheReadPolicy.folder(""))
        assertTrue(CacheReadPolicy.folder("123/c_456/112"))
        assertTrue(CacheReadPolicy.folder(List(12) { "ok" }.joinToString("/")))
        for (value in listOf("/abs", "a//b", "a/../b", "./", "a/", "other:path", "a\\b", "x/./y",
                "x/../x", "a".repeat(181), "x/".repeat(12) + "x")) {
            assertFalse(value, CacheReadPolicy.folder(value))
        }
    }

    @Test fun unrelatedCacheFilesAreNeverServed() {
        for (path in listOf("1/c_1/16/video.m4s", "1/c_1/16/audio_30280.m4s", "1/entry.json",
                "1/cover.jpg", "1/c_1/16/index.json")) assertTrue(path, CacheReadPolicy.readable(path))
        for (path in listOf("/entry.json", "../entry.json", "1/c_1/16/other.mp4", "1/danmaku.xml",
                "1/cover.jpg.bak", "1//video.m4s", "1/16/audio.m4s.tmp")) assertFalse(path, CacheReadPolicy.readable(path))
    }
}
