package com.frankey.bilicache

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import java.io.DataInputStream
import java.io.DataOutputStream

internal object CacheReaderClient {
    fun ready(): Boolean = runCatching { call(CacheWire.STATUS) { _, _ -> true } }.getOrDefault(false)

    fun stop() = call(CacheWire.STOP) { _, _ -> Unit }

    fun list(path: String) = call(CacheWire.LIST, path) { _, input ->
        val n = input.readInt()
        require(n in 0..CacheReadPolicy.MAX_ROWS)
        List(n) {
            val row = CacheChild(input.readUTF(), input.readBoolean(), input.readLong())
            require(row.name.isNotEmpty() && '/' !in row.name && row.size >= 0 &&
                (if (row.directory) CacheReadPolicy.folder(row.name) else CacheReadPolicy.fileName(row.name)))
            row
        }
    }

    fun open(path: String): ParcelFileDescriptor = call(CacheWire.OPEN, path) { socket, _ ->
        val files = checkNotNull(socket.ancillaryFileDescriptors) { "系统未返回可读文件。" }
        try {
            ParcelFileDescriptor.dup(files.single())
        } finally {
            files.forEach { Os.close(it) }
        }
    }

    private fun <T> call(operation: Int, path: String? = null, body: (LocalSocket, DataInputStream) -> T): T {
        return LocalSocket().use { socket ->
            socket.connect(LocalSocketAddress(CacheWire.address(Process.myUid())))
            socket.soTimeout = 8000
            check(socket.peerCredentials.uid == CacheWire.SHELL)
            val out = DataOutputStream(socket.outputStream.buffered())
            out.writeByte(operation)
            if (path != null) out.writeUTF(path)
            out.flush()
            val input = DataInputStream(socket.inputStream.buffered())
            check(input.readUnsignedByte() == CacheWire.OK) { "只读助手无法读取缓存，请检查下载目录。" }
            body(socket, input)
        }
    }
}
