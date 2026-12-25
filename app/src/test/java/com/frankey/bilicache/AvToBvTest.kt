package com.frankey.bilicache

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AvToBvTest {
    @Test fun metadataWithoutBvidDoesNotInventAnIdentifier() {
        val entry = JSONObject("""{"title":"示例","page_data":{"aid":0}}""")
        assertEquals("示例", CacheMetadata.title(entry))
        assertNull(CacheMetadata.bvid(listOf(entry)))
    }

    @Test fun canReadNumericIdFromNestedPageWhenTheIndexIsEmpty() {
        val entry = JSONObject("""{"page_data":{"avid":987654321098765}}""")
        assertEquals("BV17ihjtyxs4", CacheMetadata.bvid(listOf(JSONObject(), entry)))
    }
}
