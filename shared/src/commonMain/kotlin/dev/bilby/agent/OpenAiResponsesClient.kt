package dev.bilby.agent

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.readLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** 官方 ChatGPT 套餐接入，固定使用 OpenAI 的公开 Models 和 Responses 路由。 */
internal class OpenAiResponsesClient(
    private val http: HttpClient,
    private val json: Json,
    private val connection: ChatGptConnection,
) {
    fun streamer(account: ChatGptAccount?): LlmStreamer = object : LlmStreamer {
        override fun stream(messages: List<ChatMessage>, tools: List<ToolSpec>): Flow<LlmDelta> = flow {
            if (account == null || !account.hasPlanPermission || account.model.isBlank()) {
                throw ChatGptException("请先授权使用 ChatGPT 套餐并选择模型")
            }
            val token = connection.accessToken(account.clientId)
            val request = responsesRequest(account, messages, tools)
            http.preparePost("$API_URL/responses") {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                timeout {
                    connectTimeoutMillis = 15_000
                    socketTimeoutMillis = 120_000
                    requestTimeoutMillis = 180_000
                }
                setBody(request.toString())
            }.execute { response ->
                if (!response.status.isSuccess()) {
                    throw apiError(response.status.value, response.bodyAsText(), token)
                }
                val channel = response.bodyAsChannel()
                val data = StringBuilder()
                while (true) {
                    val line = channel.readLine() ?: break
                    if (line.startsWith("data:")) {
                        if (data.isNotEmpty()) data.append('\n')
                        data.append(line.removePrefix("data:").removePrefix(" "))
                    } else if (line.isBlank() && data.isNotEmpty()) {
                        if (consumeEvent(data.toString(), account.clientId, token)) return@execute
                        data.clear()
                    }
                }
                if (data.isNotEmpty() && consumeEvent(data.toString(), account.clientId, token)) return@execute
                throw ChatGptException("OpenAI 响应在完成前断开，请重试")
            }
        }.flowOn(Dispatchers.Default)
    }

    suspend fun listModels(clientId: String): List<LlmModelInfo> {
        val token = connection.accessToken(clientId)
        val response = http.get("$API_URL/models") {
            bearerAuth(token)
            timeout { requestTimeoutMillis = 30_000 }
        }
        val body = response.bodyAsText()
        if (!response.status.isSuccess()) throw apiError(response.status.value, body, token)
        val models = (json.parseToJsonElement(body) as? JsonObject)?.get("models") as? JsonArray
            ?: throw ChatGptException("OpenAI 未返回账号的模型列表")
        return models.filterIsInstance<JsonObject>().mapNotNull { model ->
            val slug = model.text("slug")?.takeIf(::isChatModelId) ?: return@mapNotNull null
            if (model.text("visibility") != "list") return@mapNotNull null
            LlmModelInfo(slug, model.text("display_name"))
        }.distinctBy { it.id }
    }

    private suspend fun FlowCollector<LlmDelta>.consumeEvent(data: String, clientId: String, token: String): Boolean {
        if (data == "[DONE]") return false
        val event = json.parseToJsonElement(data) as? JsonObject ?: return false
        when (event.text("type")) {
            "response.completed" -> {
                val response = event["response"] as? JsonObject
                    ?: throw ChatGptException("OpenAI 响应缺少结果")
                val output = response["output"] as? JsonArray
                    ?: throw ChatGptException("OpenAI 响应缺少结果")
                emit(LlmDelta.ExtraContent(buildJsonObject {
                    put(RESPONSES_HISTORY, buildJsonObject {
                        put("client_id", clientId)
                        put("output", output)
                    })
                }))
                val calls = output.filterIsInstance<JsonObject>().filter { it.text("type") == "function_call" }
                    .map { item ->
                        val id = item.text("call_id") ?: throw ChatGptException("OpenAI 工具调用缺少编号")
                        val name = item.text("name") ?: throw ChatGptException("OpenAI 工具调用缺少名称")
                        ToolCall(id, function = FunctionCall(name, item.text("arguments") ?: "{}"))
                    }
                val answer = output.filterIsInstance<JsonObject>().flatMap { item ->
                    (item["content"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
                }.mapNotNull { it.text("text") ?: it.text("refusal") }.joinToString("")
                if (answer.isNotEmpty()) emit(LlmDelta.Text(answer))
                if (calls.isNotEmpty()) emit(LlmDelta.ToolCalls(calls))
                emit(LlmDelta.Done(if (calls.isEmpty()) "stop" else "tool_calls", response.text("service_tier")))
                return true
            }
            "response.failed", "error" -> {
                val error = (event["response"] as? JsonObject)?.get("error") as? JsonObject ?: event
                throw responseError(error.text("code"), error.text("message"), token, param = error.text("param"))
            }
            "response.incomplete" -> throw ChatGptException("OpenAI 未能生成完整回复，请缩短查询后重试")
        }
        return false
    }

    private fun apiError(status: Int, body: String, token: String): ChatGptException {
        val root = try {
            json.parseToJsonElement(body) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        }
        val error = root?.get("error") as? JsonObject
        return responseError(
            error?.text("code"),
            error?.text("message") ?: root?.text("detail"),
            token,
            status,
            error?.text("param"),
        )
    }

    private fun responseError(
        code: String?,
        detail: String?,
        token: String,
        status: Int? = null,
        param: String? = null,
    ): ChatGptException {
        val unsupportedTier = status == 400 && detail?.startsWith("Unsupported service_tier:") == true
        val hint = when {
            param == "service_tier" || unsupportedTier -> "请关闭快速模式后重试"
            param == "reasoning" || param == "reasoning.effort" -> "请更换思考强度，或选用模型默认值"
            else -> null
        }
        val message = when (code) {
            "subscription_sharing_usage_limit_exceeded" -> "已达到 ChatGPT 套餐或应用用量上限，请在设置中查看用量"
            "subscription_sharing_user_not_eligible" -> "这个 ChatGPT 账户或工作区暂不能授权使用套餐"
            "subscription_sharing_invalid_user" -> "ChatGPT 授权已失效，请重新登录"
            else -> buildString {
                append("OpenAI 请求失败")
                if (status != null) append(" ($status)")
                val description = detail?.replace(token, "***")?.take(300)
                if (!description.isNullOrBlank()) append("：$description")
                if (hint != null) append("\n$hint")
            }
        }
        return ChatGptException(message)
    }

    companion object {
        private const val API_URL = "https://api.openai.com/v1"
    }
}

internal const val RESPONSES_HISTORY = "openai_responses"
private const val TOOL_NAMESPACE = "bilby"

private fun responsesRequest(
    account: ChatGptAccount,
    messages: List<ChatMessage>,
    tools: List<ToolSpec>,
): JsonObject = buildJsonObject {
    put("model", account.model)
    put("store", false)
    put("stream", true)
    account.inferenceOptions.reasoningEffort.apiValue?.let { effort ->
        put("reasoning", buildJsonObject { put("effort", effort) })
    }
    if (account.inferenceOptions.fast) put("service_tier", "priority")
    val instructions = messages.filter { it.role == ChatMessage.ROLE_SYSTEM }.mapNotNull { it.content }
    if (instructions.isNotEmpty()) put("instructions", instructions.joinToString("\n\n"))
    put("input", buildJsonArray {
        for (message in messages) {
            if (message.role == ChatMessage.ROLE_SYSTEM) continue
            val history = message.extraContent?.get(RESPONSES_HISTORY) as? JsonObject
            val output = history?.get("output") as? JsonArray
            if (output != null && history.text("client_id") == account.clientId) {
                output.forEach { add(it) }
            } else if (message.role == ChatMessage.ROLE_TOOL) {
                add(buildJsonObject {
                    put("type", "function_call_output")
                    put("call_id", requireNotNull(message.toolCallId))
                    put("output", message.content.orEmpty())
                })
            } else {
                message.content?.let { content ->
                    add(buildJsonObject {
                        put("role", message.role)
                        put("content", content)
                    })
                }
                message.toolCalls.orEmpty().forEach { call ->
                    add(buildJsonObject {
                        put("type", "function_call")
                        put("namespace", TOOL_NAMESPACE)
                        put("call_id", call.id)
                        put("name", call.function.name)
                        put("arguments", call.function.arguments)
                    })
                }
            }
        }
    })
    if (tools.isNotEmpty()) put("tools", buildJsonArray {
        add(buildJsonObject {
            put("type", "namespace")
            put("name", TOOL_NAMESPACE)
            put("description", "Bilby 的 B 站视频搜索与资料查询工具")
            put("tools", buildJsonArray {
                for (tool in tools) add(buildJsonObject {
                    put("type", "function")
                    put("name", tool.function.name)
                    put("description", tool.function.description)
                    put("parameters", tool.function.parameters)
                    put("strict", false)
                })
            })
        })
    })
}

internal fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
