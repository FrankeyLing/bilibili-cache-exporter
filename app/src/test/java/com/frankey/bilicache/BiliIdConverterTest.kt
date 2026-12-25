package com.frankey.bilicache

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BiliIdConverterTest {
    @Test
    fun convertsClassicAid() {
        assertEquals("BV17x411w7KC", BiliIdConverter.avToBv(170001L))
    }

    @Test
    fun convertsLargeAid() {
        assertEquals("BV1MK3N43EBr", BiliIdConverter.avToBv(123456789012345L))
    }

    @Test
    fun rejectsInvalidAid() {
        assertNull(BiliIdConverter.avToBv(0L))
        assertNull(BiliIdConverter.avToBv(1L shl 51))
    }
}
