package com.frankey.bilicache

import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException
import org.junit.Assert.assertTrue
import org.junit.Test

class OriginalReadErrorTest {
    @Test fun reportsAccessDenialAcrossParserWrapper() {
        val denied = IllegalStateException("read failed", AccessDeniedException("download"))
        assertTrue(originalReadError(denied).contains("拒绝访问"))
        assertTrue(originalReadError(SecurityException()).contains("拒绝访问"))
    }

    @Test fun missingDirectoryAndIoFailureAreDistinguished() {
        assertTrue(originalReadError(NoSuchFileException("download")).contains("找不到"))
        assertTrue(originalReadError(IOException("unavailable")).contains("存储设备"))
    }
}
