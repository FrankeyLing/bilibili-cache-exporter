package com.frankey.bilicache

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CancellationException

class ReaderFilesTest {
    @Test
    fun opensOnlyRecognizedCacheFilesUsingRelativePaths() {
        assertEquals("123/c_45/16/video.m4s", ReaderFiles.path(listOf("123", "c_45", "16", "video.m4s")))
        assertEquals("application/json", ReaderFiles.mime("entry.json"))
        assertEquals("application/json", ReaderFiles.mime("index.json"))
        assertEquals("image/jpeg", ReaderFiles.mime("COVER.JPG"))
        assertEquals("image/webp", ReaderFiles.mime("cover.webp"))
        assertEquals("video/mp4", ReaderFiles.mime("video-16.m4s"))
        assertEquals("audio/mp4", ReaderFiles.mime("audio_30280.m4s"))
    }

    @Test
    fun rejectsEmbeddedSeparatorsTraversalAndUnrelatedFiles() {
        for (name in listOf("", ".", "..", "/root", "a/../b", "a\\b", "a\u0000b", "a\nb")) {
            assertThrows(IllegalArgumentException::class.java) {
                ReaderFiles.path(listOf("123", name, "entry.json"))
            }
        }
        for (parts in listOf(emptyList(), listOf("unrelated.json"), listOf("123", "video.m4s.tmp"))) {
            assertThrows(IllegalArgumentException::class.java) { ReaderFiles.path(parts) }
        }
    }

    @Test
    fun lostReaderPromptsReconnectWithoutMaskingCancellation() {
        val cause = IOException("disconnected")
        val failure = assertThrows(ReaderAccessException::class.java) { readFromHelper<Unit> { throw cause } }
        assertSame(cause, failure.cause)
        assertTrue(failure.message.orEmpty().contains("重新连接只读助手"))
        assertThrows(CancellationException::class.java) { readFromHelper<Unit> { throw CancellationException() } }
    }
}
