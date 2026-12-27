package com.frankey.bilicache

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheFilesTest {
    @Test fun keepsMetadataCoversAndBothTracks() {
        for (file in listOf("entry.json", "INDEX.JSON", "cover.jpg", "Cover.PNG", "cover.webp",
                "video.m4s", "video_16.m4s", "VIDEO-30280.mp4", "audio.m4s", "Audio_30280.m4s", "audio-1.mp4")) {
            assertTrue(file, CacheFiles.isCacheFile(file))
        }
    }

    @Test fun ignoresEverythingElseInTheFolder() {
        for (file in listOf("danmaku.xml", "001.subtitle", "video.m4s.tmp", "cover.jpg.bak",
                "myvideo.m4s", "videom4s", "", "entry.json.bak")) {
            assertFalse(file, CacheFiles.isCacheFile(file))
        }
    }
}
