package com.xayah.core.network.client

import android.content.Context
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.xayah.core.common.util.toPathString
import com.xayah.core.model.database.CloudEntity
import com.xayah.core.model.database.UsbSsdExtra
import com.xayah.core.network.R
import com.xayah.core.network.io.CountingInputStreamImpl
import com.xayah.core.network.io.CountingOutputStreamImpl
import com.xayah.core.rootservice.parcelables.PathParcelable
import com.xayah.core.util.GsonUtil
import com.xayah.core.util.LogUtil
import com.xayah.core.util.PathUtil
import com.xayah.core.util.toPathList
import com.xayah.core.util.withMainContext
import com.xayah.libpickyou.PickYouLauncher
import com.xayah.libpickyou.parcelables.DirChildrenParcelable
import com.xayah.libpickyou.parcelables.FileParcelable
import com.xayah.libpickyou.ui.model.PickerType
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets

/**
 * CloudClient backed by a laptop SSD daemon over ADB reverse TCP tunnel (`127.0.0.1:<port>`).
 * Supports both standard file transfers and direct zero-temp-storage chunked streaming.
 */
class UsbSsdClientImpl(
    private val entity: CloudEntity,
    private val extra: UsbSsdExtra,
) : StreamingCloudClient {

    private val mutex = Mutex()
    private var socket: Socket? = null
    private var dataIn: DataInputStream? = null
    private var dataOut: DataOutputStream? = null

    private inline fun <T> withLockBlocking(crossinline block: () -> T): T = runBlocking {
        mutex.withLock { block() }
    }

    private fun log(msg: () -> String): String = run {
        LogUtil.log { "UsbSsdClientImpl" to msg() }
        msg()
    }

    private fun ensureConnected() {
        val s = socket
        if (s == null || s.isClosed || !s.isConnected) {
            throw IOException("USB SSD daemon is not connected.")
        }
    }

    private fun readLineUtf8(input: DataInputStream): String {
        val buf = ArrayList<Byte>(128)
        while (true) {
            val b = input.read()
            if (b == -1) throw EOFException("Unexpected EOF from USB SSD daemon.")
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.add(b.toByte())
        }
        return String(buf.toByteArray(), StandardCharsets.UTF_8)
    }

    private fun sendJson(obj: JsonObject): JsonObject {
        ensureConnected()
        val out = dataOut!!
        val inp = dataIn!!
        val line = (obj.toString() + "\n").toByteArray(StandardCharsets.UTF_8)
        out.write(line)
        out.flush()
        val respLine = readLineUtf8(inp)
        val resp = JsonParser.parseString(respLine).asJsonObject
        if (!resp.get("ok").asBoolean) {
            val err = if (resp.has("error") && !resp.get("error").isJsonNull) resp.get("error").asString else "Unknown USB SSD daemon error"
            throw IOException(err)
        }
        return resp
    }

    override fun connect(): Unit = withLockBlocking {
        disconnectInternal()
        val host = entity.host.ifBlank { "127.0.0.1" }
        val port = extra.port
        log { "Connecting to USB SSD daemon at $host:$port..." }
        val s = Socket()
        s.tcpNoDelay = true
        s.keepAlive = true
        s.soTimeout = 0
        s.connect(InetSocketAddress(host, port), 10_000)
        socket = s
        dataIn = DataInputStream(BufferedInputStream(s.getInputStream(), 64 * 1024))
        dataOut = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 64 * 1024))

        val auth = JsonObject().apply {
            addProperty("op", "AUTH")
            addProperty("token", entity.pass)
        }
        sendJson(auth)
        log { "Connected to USB SSD daemon." }
    }

    private fun disconnectInternal() {
        runCatching { dataOut?.close() }
        runCatching { dataIn?.close() }
        runCatching { socket?.close() }
        dataOut = null
        dataIn = null
        socket = null
    }

    override fun disconnect(): Unit = withLockBlocking {
        disconnectInternal()
    }

    override fun mkdir(dst: String) {
        withLockBlocking {
            log { "mkdir: $dst" }
            sendJson(JsonObject().apply {
                addProperty("op", "MKDIR")
                addProperty("path", dst)
                addProperty("recursive", false)
            })
        }
    }

    override fun mkdirRecursively(dst: String) {
        withLockBlocking {
            log { "mkdirRecursively: $dst" }
            sendJson(JsonObject().apply {
                addProperty("op", "MKDIR")
                addProperty("path", dst)
                addProperty("recursive", true)
            })
        }
    }

    override fun renameTo(src: String, dst: String) {
        withLockBlocking {
            log { "renameTo: $src -> $dst" }
            sendJson(JsonObject().apply {
                addProperty("op", "RENAME")
                addProperty("src", src)
                addProperty("dst", dst)
            })
        }
    }

    override fun upload(src: String, dst: String, onUploading: (read: Long, total: Long) -> Unit) {
        val name = PathUtil.getFileName(src)
        val dstPath = "$dst/$name"
        val srcFile = File(src)
        val srcFileSize = srcFile.length()
        log { "upload: $src -> $dstPath ($srcFileSize bytes)" }
        runBlocking {
            uploadStream(
                dstFilePath = dstPath,
                verify = false,
                compression = "",
                totalBytes = srcFileSize,
                onUploading = onUploading,
            ) { outStream ->
                FileInputStream(srcFile).use { fis ->
                    CountingInputStreamImpl(fis, srcFileSize, onUploading).use { counting ->
                        counting.copyTo(outStream, 64 * 1024)
                        if (counting.byteCount == 0L && srcFileSize > 0L) {
                            throw IOException("Failed to read source file: 0 bytes read.")
                        }
                    }
                }
                true
            }
        }
    }

    override suspend fun uploadStream(
        dstFilePath: String,
        verify: Boolean,
        compression: String,
        totalBytes: Long,
        onUploading: (read: Long, total: Long) -> Unit,
        producer: suspend (OutputStream) -> Boolean,
    ): Unit = mutex.withLock {
        ensureConnected()
        log { "uploadStream: -> $dstFilePath (verify=$verify, compression=$compression)" }
        sendJson(JsonObject().apply {
            addProperty("op", "PUT")
            addProperty("path", dstFilePath)
            addProperty("verify", verify)
            addProperty("compression", compression)
        })

        val out = dataOut!!
        val inp = dataIn!!
        var bytesSent = 0L

        val chunkedOut = object : OutputStream() {
            private val singleByte = ByteArray(1)

            override fun write(b: Int) {
                singleByte[0] = b.toByte()
                write(singleByte, 0, 1)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len <= 0) return
                out.writeInt(len)
                out.write(b, off, len)
                bytesSent += len
                onUploading(bytesSent, if (totalBytes > 0) totalBytes else bytesSent)
            }

            override fun flush() {
                out.flush()
            }
        }

        val commit = try {
            val ok = producer(chunkedOut)
            chunkedOut.flush()
            ok
        } catch (t: Throwable) {
            runCatching {
                out.writeInt(0)
                out.writeByte(0)
                out.flush()
                readLineUtf8(inp)
            }
            throw t
        }

        // Write EOF marker (len=0) + commit flag (1=commit, 0=abort)
        out.writeInt(0)
        out.writeByte(if (commit) 1 else 0)
        out.flush()

        val respLine = readLineUtf8(inp)
        val resp = JsonParser.parseString(respLine).asJsonObject
        if (!resp.get("ok").asBoolean) {
            val err = if (resp.has("error") && !resp.get("error").isJsonNull) resp.get("error").asString else "Upload failed on USB SSD daemon"
            throw IOException(err)
        }
        if (!commit) {
            throw IOException("Stream aborted before commit.")
        }
        onUploading(bytesSent, if (totalBytes > 0) totalBytes else bytesSent)
    }

    override fun download(src: String, dst: String, onDownloading: (written: Long, total: Long) -> Unit) {
        val name = PathUtil.getFileName(src)
        val dstPath = "$dst/$name"
        log { "download: $src -> $dstPath" }
        runBlocking {
            downloadStream(srcFilePath = src, onDownloading = onDownloading) { stream ->
                FileOutputStream(File(dstPath)).use { fos ->
                    stream.copyTo(fos, 64 * 1024)
                }
                true
            }
        }
    }

    override suspend fun downloadStream(
        srcFilePath: String,
        onDownloading: (written: Long, total: Long) -> Unit,
        consumer: suspend (InputStream) -> Boolean,
    ): Unit = mutex.withLock {
        ensureConnected()
        log { "downloadStream: $srcFilePath" }
        val resp = sendJson(JsonObject().apply {
            addProperty("op", "GET")
            addProperty("path", srcFilePath)
        })
        val totalSize = if (resp.has("size")) resp.get("size").asLong else -1L
        val inp = dataIn!!

        val chunkedIn = object : InputStream() {
            private var remaining = 0
            private var eof = false
            private val singleByte = ByteArray(1)

            private fun ensureChunk(): Boolean {
                if (eof) return false
                if (remaining > 0) return true
                val nextLen = inp.readInt()
                if (nextLen <= 0) {
                    eof = true
                    return false
                }
                remaining = nextLen
                return true
            }

            override fun read(): Int {
                val n = read(singleByte, 0, 1)
                return if (n == -1) -1 else (singleByte[0].toInt() and 0xFF)
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (!ensureChunk()) return -1
                val toRead = minOf(len, remaining)
                inp.readFully(b, off, toRead)
                remaining -= toRead
                return toRead
            }
        }

        val counting = CountingInputStreamImpl(chunkedIn, totalSize) { read, total ->
            onDownloading(read, total)
        }
        val ok = try {
            consumer(counting)
        } finally {
            // Drain any remaining unread chunk frames so the persistent socket stays aligned.
            runCatching {
                val drain = ByteArray(16 * 1024)
                while (chunkedIn.read(drain) != -1) {
                    // discard
                }
            }
            runCatching { counting.close() }
        }
        if (!ok) {
            throw IOException("Stream consumer failed for $srcFilePath")
        }
        onDownloading(counting.byteCount, if (totalSize > 0) totalSize else counting.byteCount)
    }

    override fun deleteFile(src: String) {
        withLockBlocking {
            log { "deleteFile: $src" }
            sendJson(JsonObject().apply {
                addProperty("op", "DELETE")
                addProperty("path", src)
                addProperty("recursive", false)
            })
        }
    }

    override fun removeDirectory(src: String) {
        withLockBlocking {
            log { "removeDirectory: $src" }
            sendJson(JsonObject().apply {
                addProperty("op", "DELETE")
                addProperty("path", src)
                addProperty("recursive", false)
            })
        }
    }

    override fun clearEmptyDirectoriesRecursively(src: String) {
        withLockBlocking {
            sendJson(JsonObject().apply {
                addProperty("op", "CLEAR_EMPTY")
                addProperty("path", src)
            })
        }
    }

    override fun deleteRecursively(src: String) {
        withLockBlocking {
            log { "deleteRecursively: $src" }
            sendJson(JsonObject().apply {
                addProperty("op", "DELETE")
                addProperty("path", src)
                addProperty("recursive", true)
            })
        }
    }

    override fun listFiles(src: String): DirChildrenParcelable = withLockBlocking {
        log { "listFiles: $src" }
        val resp = sendJson(JsonObject().apply {
            addProperty("op", "LIST")
            addProperty("path", src)
        })
        val files = ArrayList<FileParcelable>()
        val dirs = ArrayList<FileParcelable>()
        resp.getAsJsonArray("files")?.forEach { el ->
            val obj = el.asJsonObject
            files.add(FileParcelable(obj.get("name").asString, obj.get("time").asLong))
        }
        resp.getAsJsonArray("dirs")?.forEach { el ->
            val obj = el.asJsonObject
            dirs.add(FileParcelable(obj.get("name").asString, obj.get("time").asLong))
        }
        files.sortBy { it.name }
        dirs.sortBy { it.name }
        DirChildrenParcelable(files = files, directories = dirs)
    }

    override fun walkFileTree(src: String): List<PathParcelable> = withLockBlocking {
        val resp = sendJson(JsonObject().apply {
            addProperty("op", "WALK")
            addProperty("path", src)
        })
        val list = mutableListOf<PathParcelable>()
        resp.getAsJsonArray("paths")?.forEach { el ->
            list.add(PathParcelable(el.asString))
        }
        list
    }

    override fun exists(src: String): Boolean = runCatching {
        withLockBlocking {
            val resp = sendJson(JsonObject().apply {
                addProperty("op", "EXISTS")
                addProperty("path", src)
            })
            resp.get("exists").asBoolean
        }
    }.getOrElse { false }

    override fun size(src: String): Long = runCatching {
        withLockBlocking {
            val resp = sendJson(JsonObject().apply {
                addProperty("op", "SIZE")
                addProperty("path", src)
            })
            resp.get("size").asLong
        }
    }.getOrElse { 0L }

    override suspend fun testConnection() {
        connect()
        disconnect()
    }

    private fun handleOriginalPath(path: String): String = run {
        val pathSplit = path.toPathList().toMutableList()
        // Remove "$Cloud:"
        pathSplit.removeFirstOrNull()
        // Add "."
        pathSplit.add(0, ".")
        pathSplit.toPathString()
    }

    override suspend fun setRemote(context: Context, onSet: suspend (remote: String, extra: String) -> Unit) {
        connect()
        val prefix = "${context.getString(R.string.cloud)}:"
        val pickYou = PickYouLauncher(
            checkPermission = false,
            traverseBackend = { listFiles(it.replaceFirst(prefix, ".")) },
            mkdirsBackend = { parent, child ->
                runCatching { mkdirRecursively(handleOriginalPath("$parent/$child")) }.isSuccess
            },
            title = context.getString(R.string.select_target_directory),
            pickerType = PickerType.DIRECTORY,
            rootPathList = listOf(prefix),
            defaultPathList = listOf(prefix),
        )
        withMainContext {
            val pathString = pickYou.awaitLaunch(context)
            onSet(handleOriginalPath(pathString), GsonUtil().toJson(extra))
        }
        disconnect()
    }
}
