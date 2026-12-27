package com.frankey.bilicache

import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException

internal fun originalReadError(error: Throwable): String {
    val cause = generateSequence(error) { it.cause }.take(10).firstOrNull {
        it is AccessDeniedException || it is SecurityException || it is NoSuchFileException
    }
    return when (cause) {
        is AccessDeniedException, is SecurityException ->
            "系统拒绝访问哔哩哔哩的缓存目录，这台手机不支持直接读取原目录。" +
                "请用文件管理器把缓存目录压缩后分享给本应用导入。"
        is NoSuchFileException ->
            "找不到哔哩哔哩的缓存目录，请检查客户端的下载位置。"
        else -> "无法列出原目录中的文件，请检查存储设备是否可用。"
    }
}
