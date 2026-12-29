package dev.bilby.agent

import dev.bilby.BiliLog
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI

/** One authorization attempt. The listener is reachable only from the device itself. */
internal class ChatGptLoopback(private val path: String) : Closeable {
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 250 }
    val redirectUri = "http://127.0.0.1:${server.localPort}$path"

    data class Reply<T>(val status: Int, val text: String, val result: Result<T>? = null)

    suspend fun <T> await(handle: (URI) -> Reply<T>): T {
        while (true) {
            currentCoroutineContext().ensureActive()
            val socket = try {
                server.accept()
            } catch (_: SocketTimeoutException) {
                continue
            }
            socket.use {
                socket.soTimeout = 750
                val uri = readRequest(socket)
                currentCoroutineContext().ensureActive()
                val reply = if (uri != null && uri.rawPath == path && uri.rawAuthority == null && uri.rawFragment == null) {
                    handle(uri)
                } else Reply(404, "Not found")
                try {
                    val body = reply.text.encodeToByteArray()
                    val reason = when (reply.status) {
                        200 -> "OK"
                        400 -> "Bad Request"
                        else -> "Not Found"
                    }
                    val header = "HTTP/1.1 ${reply.status} $reason\r\n" +
                        "Content-Type: text/plain; charset=UTF-8\r\n" +
                        "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\n" +
                        "Connection: close\r\nContent-Length: ${body.size}\r\n\r\n"
                    socket.getOutputStream().apply {
                        write(header.encodeToByteArray())
                        write(body)
                        flush()
                    }
                } catch (_: IOException) {
                    BiliLog.d("ChatGPT 登录浏览器已关闭回调连接")
                }
                reply.result?.let { return it.getOrThrow() }
            }
        }
    }

    private fun readRequest(socket: Socket): URI? {
        // Cap both the total header bytes and time spent on an individual connection.
        val start = System.nanoTime()
        val input = socket.getInputStream().buffered()
        val requestLine = StringBuilder()
        var firstLine = true
        var lineLength = 0
        try {
            repeat(16_384) {
                if (System.nanoTime() - start > 1_000_000_000) return null
                when (val next = input.read()) {
                    -1 -> return null
                    '\r'.code -> Unit
                    '\n'.code -> {
                        if (lineLength == 0) {
                            val parts = requestLine.split(' ')
                            if (parts.size != 3 || parts[0] != "GET" || !parts[1].startsWith('/')) return null
                            return URI.create(parts[1])
                        }
                        firstLine = false
                        lineLength = 0
                    }
                    else -> {
                        if (firstLine) requestLine.append(next.toChar())
                        lineLength++
                    }
                }
            }
        } catch (_: IOException) {
            BiliLog.d("ChatGPT 登录回调请求未完成")
        } catch (_: IllegalArgumentException) {
            BiliLog.d("ChatGPT 登录回调请求格式无效")
        }
        return null
    }

    override fun close() = server.close()
}
