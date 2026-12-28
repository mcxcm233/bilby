package dev.bilby.agent

import dev.bilby.data.LlmConfig
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodedPath
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiResponsesClientTest {
    private val json = Json
    private val account = ChatGptAccount("local-test-client", "Test", true, "test-model")
    private val connection = object : ChatGptConnection {
        override val state = MutableStateFlow(ChatGptConnectionState(listOf(account), account.clientId, true))
        override suspend fun signIn(clientId: String?, requestConsent: Boolean) = error("unused")
        override suspend fun selectAccount(clientId: String) = error("unused")
        override suspend fun signOut(clientId: String) = error("unused")
        override suspend fun setEnabled(enabled: Boolean) = error("unused")
        override suspend fun selectModel(clientId: String, model: String) = error("unused")
        override suspend fun saveInferenceOptions(clientId: String, model: String, options: ChatGptInferenceOptions) = error("unused")
        override suspend fun accessToken(clientId: String) = "test-access-token"
    }

    @Test
    fun `the echo test submits the original call id and stateless output history`() = runTest {
        var requests = 0
        val http = HttpClient(MockEngine { request ->
            assertEquals("https://api.openai.com/v1/responses", request.url.toString())
            assertEquals("Bearer test-access-token", request.headers[HttpHeaders.Authorization])
            val body = json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            assertEquals(JsonPrimitive(false), body["store"])
            assertEquals(JsonPrimitive(true), body["stream"])
            assertFalse("temperature" in body)
            assertFalse("previous_response_id" in body)
            assertFalse("reasoning" in body)
            assertFalse("service_tier" in body)
            assertEquals("namespace", body.getValue("tools").jsonArray.single().jsonObject.text("type"))

            val output = when (++requests) {
                1 -> """[{"type":"reasoning","id":"rs_1","encrypted_content":"opaque"},
                    {"type":"function_call","namespace":"bilby","id":"fc_1","call_id":"call_1","name":"echo_ping","arguments":"{}"}]"""
                else -> {
                    val input = body.getValue("input").jsonArray.map { it.jsonObject }
                    assertEquals("opaque", input[1].text("encrypted_content"))
                    assertEquals("fc_1", input[2].text("id"))
                    assertEquals("function_call_output", input[3].text("type"))
                    assertEquals("call_1", input[3].text("call_id"))
                    assertEquals("pong", input[3].text("output"))
                    """[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"ok"}]}]"""
                }
            }.replace("\n", "")
            val event = """{"type":"response.completed","response":{"output":$output}}"""
            respond(ByteReadChannel("data: $event\n\n"), headers = headersOf(HttpHeaders.ContentType, "text/event-stream"))
        }) { install(HttpTimeout) }
        try {
            val client = OpenAiResponsesClient(http, json, connection)
            val smoke = LlmClient(http, json) { LlmConfig("", "", "") }
            smoke.smokeTest(client.streamer(account)).getOrThrow()
            assertEquals(2, requests)
        } finally {
            http.close()
        }
    }

    @Test
    fun `fast mode requests priority and the smoke test reports the actual tiers`() = runTest {
        val configured = account.copy(inferenceOptions = ChatGptInferenceOptions(ChatGptReasoningEffort.High, fast = true))
        var requests = 0
        val http = HttpClient(MockEngine { request ->
            val body = json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            assertEquals("high", body.getValue("reasoning").jsonObject.text("effort"))
            assertEquals("priority", body.text("service_tier"))
            val response = if (++requests == 1) {
                """{"service_tier":"priority","output":[{"type":"function_call","call_id":"call_1","name":"echo_ping","arguments":"{}"}]}"""
            } else {
                """{"service_tier":"default","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"ok"}]}]}"""
            }
            val event = """{"type":"response.completed","response":$response}"""
            respond(ByteReadChannel("data: $event\n\n"), headers = headersOf(HttpHeaders.ContentType, "text/event-stream"))
        }) { install(HttpTimeout) }
        try {
            val client = OpenAiResponsesClient(http, json, connection)
            val test = LlmClient(http, json) { LlmConfig("", "", "") }
                .smokeTestDetails(client.streamer(configured)).getOrThrow()
            assertEquals(2, requests)
            assertEquals(listOf("priority", "default"), test.serviceTiers)
        } finally {
            http.close()
        }
    }

    @Test
    fun `a direct route service tier rejection without an error param gives a speed hint`() = runTest {
        val configured = account.copy(inferenceOptions = ChatGptInferenceOptions(fast = true))
        var requests = 0
        val http = HttpClient(MockEngine {
            requests++
            respond("""{"detail":"Unsupported service_tier: priority"}""", status = HttpStatusCode.BadRequest)
        }) { install(HttpTimeout) }
        try {
            val client = OpenAiResponsesClient(http, json, connection)
            val result = runCatching { client.streamer(configured).stream(emptyList(), emptyList()).toList() }
            val error = result.exceptionOrNull()
            assertTrue(error is ChatGptException)
            assertEquals("OpenAI 请求失败 (400)：Unsupported service_tier: priority\n请关闭快速模式后重试", error?.message)
            assertEquals(1, requests)
        } finally {
            http.close()
        }
    }

    @Test
    fun `the model catalog uses visible slugs and a usage limit stays on the official route`() = runTest {
        var responses = 0
        val http = HttpClient(MockEngine { request ->
            val modelList = request.url.encodedPath == "/v1/models"
            if (!modelList) responses++
            val body = if (modelList) {
                """{"models":[{"slug":"test-model","display_name":"Test model","visibility":"list"},
                  {"slug":"hidden-model","visibility":"hidden"}]}"""
            } else """{"error":{"code":"subscription_sharing_usage_limit_exceeded"}}"""
            respond(body, status = if (modelList) HttpStatusCode.OK else HttpStatusCode.TooManyRequests)
        }) { install(HttpTimeout) }
        try {
            val client = OpenAiResponsesClient(http, json, connection)
            assertEquals(listOf(LlmModelInfo("test-model", "Test model")), client.listModels(account.clientId))
            val result = runCatching { client.streamer(account).stream(emptyList(), emptyList()).toList() }
            assertTrue(result.exceptionOrNull() is ChatGptException)
            assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("用量上限"))
            assertEquals(1, responses)
        } finally {
            http.close()
        }
    }
}
