package com.frankey.bilicache

import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class OriginalTreeGrantTest {
    private val authority = "com.android.externalstorage.documents"
    private val mounted = setOf("A1B2-C3D4")

    @Test fun prioritizesDefaultDownloadThenNarrowestParentOnTheSameVolume() {
        val expected = listOf(
            "primary:$CACHE_PATH", "primary:Android/data/tv.danmaku.bili",
            "primary:Android/data", "primary:Android", "A1B2-C3D4:$CACHE_PATH",
        )
        assertEquals(expected, expected.reversed().sortedBy {
            requireNotNull(OriginalTreeGrant.match(authority, it)?.priority(mounted))
        })
    }

    @Test fun rejectsSimilarPathsCopiesAndOtherProviders() {
        for (id in listOf(
            "primary:", "primary:Download/$CACHE_PATH", "primary:$CACHE_PATH.old",
            "primary:$CACHE_PATH/child", "primary:Android/data/tv.danmaku.bili.hd",
            "primary:Android/data/../data/tv.danmaku.bili/download", "home:$CACHE_PATH",
            "primary:Android/obb", ":$CACHE_PATH", CACHE_PATH,
        )) {
            assertNull(id, OriginalTreeGrant.match(authority, id))
        }
        assertNull(OriginalTreeGrant.match("other.provider", "primary:$CACHE_PATH"))
    }

    @Test fun keepsTheIdentityOfAnUnmountedOriginalButSkipsItsScan() {
        val grant = requireNotNull(OriginalTreeGrant.match(authority, "A1B2-C3D4:$CACHE_PATH"))
        assertNull(grant.priority(emptySet()))
        assertEquals(4, grant.priority(mounted))
    }

    @Test fun retriesOnlyOnFailureAndReturnsTheTreeThatActuallyOpened() {
        val attempts = mutableListOf<String>()
        val result = readFirstAvailableTree(listOf("stale", "empty", "unused")) {
            attempts.add(it)
            if (it == "stale") throw SecurityException()
            emptyList<String>()
        }
        assertEquals("empty" to emptyList<String>(), result)
        assertEquals(listOf("stale", "empty"), attempts)
    }

    @Test fun neverRetriesCancellationOrReplacesTheLastError() {
        assertThrows(CancellationException::class.java) {
            readFirstAvailableTree(listOf("first", "second")) {
                if (it == "first") throw CancellationException()
                it
            }
        }
        val error = assertThrows(IllegalStateException::class.java) {
            readFirstAvailableTree(listOf("stale", "last")) { error(it) }
        }
        assertEquals("last", error.message)
    }
}
