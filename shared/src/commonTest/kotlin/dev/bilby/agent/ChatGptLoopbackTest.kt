package dev.bilby.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URI

class ChatGptLoopbackTest {
    @Test(timeout = 5_000)
    fun ignoresUnrelatedRequestsUntilTheExpectedCallbackArrives() = runBlocking {
        ChatGptLoopback("/auth/callback").use { listener ->
            val callback = async(Dispatchers.IO) {
                listener.await { uri ->
                    if (uri.rawQuery == "state=expected&code=sample") {
                        ChatGptLoopback.Reply(200, "Sign-in complete", Result.success("sample"))
                    } else ChatGptLoopback.Reply(400, "Invalid callback")
                }
            }
            val redirect = URI.create(listener.redirectUri)
            assertEquals(404, request(redirect.resolve("/favicon.ico")))
            assertEquals(404, request(redirect, method = "POST"))
            assertEquals(400, request(URI.create("$redirect?state=unrelated")))
            assertEquals(200, request(URI.create("$redirect?state=expected&code=sample")))
            assertEquals("sample", callback.await())
        }
    }

    private fun request(uri: URI, method: String = "GET"): Int {
        val connection = uri.toURL().openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = 1_000
            connection.readTimeout = 1_000
            return connection.responseCode
        } finally {
            connection.disconnect()
        }
    }
}
