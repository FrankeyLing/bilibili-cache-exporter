package com.frankey.bilicache

import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException

internal fun originalReadError(error: Throwable): String {
    val cause = generateSequence(error) { it.cause }.take(10).firstOrNull {
        it is AccessDeniedException || it is SecurityException || it is NoSuchFileException
    }
    return when (cause) {
        is AccessDeniedException, is SecurityException ->
            "系统拒绝访问哔哩哔哩的原目录。如果系统文件选择器允许选中 download，请授权读取该目录。"
        is NoSuchFileException ->
            "找不到哔哩哔哩的缓存目录，请检查客户端的下载位置。"
        else -> "无法列出原目录中的文件，请检查存储设备是否可用。"
    }
}
