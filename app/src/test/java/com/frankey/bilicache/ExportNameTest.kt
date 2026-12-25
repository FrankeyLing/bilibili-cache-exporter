package com.frankey.bilicache

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportNameTest {
    @Test fun keepsCaseAndCleansSeparators() {
        assertEquals("甲_乙_BV17ihjtyxs4.mp4", exportName(" ...甲/:乙  ", "BV17ihjtyxs4"))
        assertEquals("哔哩哔哩视频.mp4", exportName(" ... ", null))
    }

    @Test fun limitsUtf8BytesWithoutSplittingCharacters() {
        val name = exportName("标题📽".repeat(130), "BV17ihjtyxs4")
        assertTrue(name.toByteArray().size <= 202)
        assertTrue(name.endsWith("_BV17ihjtyxs4.mp4"))
        assertEquals(name, String(name.toByteArray()))
    }
}
