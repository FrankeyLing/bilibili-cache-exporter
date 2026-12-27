package com.frankey.bilicache

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AliasPathTest {
    @Test fun insertsIsolateBeforeAndroidSegment() {
        val path = "/storage/emulated/0/Android/data/tv.danmaku.bili/download"
        assertEquals(
            "/storage/emulated/0/\u2066Android/data/tv.danmaku.bili/download",
            aliasAndroidPath(path),
        )
    }

    @Test fun leavesPathsWithoutAndroidSegmentAlone() {
        assertNull(aliasAndroidPath("/storage/emulated/0/Download"))
        assertNull(aliasAndroidPath("/storage/emulated/0/MyAndroid/data"))
        assertNull(aliasAndroidPath("/storage/emulated/0/Android"))
    }
}
