package com.frankey.bilicache

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Process
import android.system.Os
import android.system.OsConstants
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.concurrent.thread

/**
 * Started explicitly from an authorized Android debugging session. The server has no
 * network listener. Only the installed exporter's uid can ask for a read-only file.
 */
object CacheReader {
    private val root = File("/storage/emulated/0/Android/data/tv.danmaku.bili/download")

    @JvmStatic
    fun main(args: Array<String>) {
        require(Process.myUid() == CacheWire.SHELL && args.isEmpty())
        val apk = File(requireNotNull(System.getenv("CLASSPATH")))
        check(apk.isFile && apk.name == "base.apk")
        val cmd = ProcessBuilder("/system/bin/cmd", "package", "list", "packages", "-U", "--user", "0", CacheWire.APP)
            .start()
        val line = cmd.inputStream.bufferedReader().use { it.readLines() }
            .single { it.startsWith("package:${CacheWire.APP} uid:") }
        check(cmd.waitFor() == 0)
        val appUid = line.substringAfter(" uid:").toInt()
        check(appUid >= 10000)
        val listener = LocalServerSocket(CacheWire.address(appUid))
        // An update or uninstall removes the old package path. Retire this instance too.
        thread(isDaemon = true, name = "Package lifetime") {
            while (apk.isFile) Thread.sleep(2500)
            kotlin.system.exitProcess(0)
        }
        try {
            while (apk.isFile) {
                val stop = listener.accept().use { socket ->
                    if (socket.peerCredentials.uid != appUid || !apk.isFile) return@use false
                    socket.soTimeout = 5000
                    try {
                        serve(socket)
                    } catch (failure: Exception) {
                        System.err.println("Cache read failed: ${failure.javaClass.simpleName}")
                        runCatching { socket.outputStream.write(0) }
                        false
                    }
                }
                if (stop) break
            }
        } finally {
            listener.close()
        }
    }

    private fun serve(socket: LocalSocket): Boolean {
        val input = DataInputStream(socket.inputStream)
        val out = DataOutputStream(socket.outputStream.buffered())
        when (input.readUnsignedByte()) {
            CacheWire.STATUS -> out.writeByte(CacheWire.OK)
            CacheWire.STOP -> {
                out.writeByte(CacheWire.OK)
                out.flush()
                return true
            }
            CacheWire.LIST -> {
                val directory = resolve(input.readUTF(), false)
                val rows = checkNotNull(directory.listFiles()).mapNotNull { entry ->
                    if (Files.isSymbolicLink(entry.toPath())) return@mapNotNull null
                    val folder = entry.isDirectory
                    if (folder && !CacheReadPolicy.folder(entry.name)) return@mapNotNull null
                    if (!folder && (!CacheReadPolicy.fileName(entry.name) || !entry.isFile)) return@mapNotNull null
                    CacheChild(entry.name, folder, if (folder) 0L else entry.length())
                }
                check(rows.size <= CacheReadPolicy.MAX_ROWS)
                out.writeByte(CacheWire.OK)
                out.writeInt(rows.size)
                for (row in rows) {
                    out.writeUTF(row.name)
                    out.writeBoolean(row.directory)
                    out.writeLong(row.size)
                }
            }
            CacheWire.OPEN -> {
                val file = resolve(input.readUTF(), true)
                val fd = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or
                    OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0)
                try {
                    check(OsConstants.S_ISREG(Os.fstat(fd).st_mode))
                    socket.setFileDescriptorsForSend(arrayOf(fd))
                    socket.outputStream.write(CacheWire.OK)
                    return false
                } finally {
                    Os.close(fd)
                }
            }
            else -> error("Unknown operation")
        }
        out.flush()
        return false
    }

    private fun resolve(path: String, file: Boolean): File {
        require(if (file) CacheReadPolicy.readable(path) else CacheReadPolicy.folder(path))
        check(root.isDirectory && !Files.isSymbolicLink(root.toPath()))
        var entry = root
        if (path.isNotEmpty()) for (part in path.split('/')) {
            entry = File(entry, part)
            check(!Files.isSymbolicLink(entry.toPath()))
        }
        check(entry.canonicalFile == entry.absoluteFile)
        check(if (file) entry.isFile else entry.isDirectory)
        return entry
    }
}
