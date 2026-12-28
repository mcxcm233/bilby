package dev.bilby.agent

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.sun.jna.platform.win32.Crypt32Util
import dev.bilby.BiliLog
import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.URLBuilder
import io.ktor.http.isSuccess
import io.ktor.http.parameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.awt.Desktop
import java.io.File
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.time.Instant
import java.util.Base64
import java.util.UUID

/** OpenAI 的本地开源客户端授权。凭据由 Windows DPAPI 按当前用户保护。 */
internal class WindowsChatGptConnection(
    private val file: File,
    private val http: HttpClient,
    private val json: Json,
) : ChatGptConnection {
    private val mutex = Mutex()
    private val loginMutex = Mutex()
    private val random = SecureRandom()
    private var loadFailed = false
    private var saved = if (file.isFile) {
        runCatching { json.decodeFromString<Connections>(Crypt32Util.cryptUnprotectData(file.readBytes()).decodeToString()) }
            .getOrElse {
                BiliLog.w("无法读取 Windows 保护的 ChatGPT 凭据")
                loadFailed = true
                Connections()
            }
    } else Connections()
    private val current = MutableStateFlow(saved.toState())
    override val state = current.asStateFlow()

    override suspend fun signIn(clientId: String?, requestConsent: Boolean) = withContext(Dispatchers.IO) {
        loginMutex.withLock {
            val (hostId, account) = mutex.withLock {
                if (saved.hostId.isEmpty()) save(saved.copy(hostId = "urn:uuid:${UUID.randomUUID()}"))
                saved.hostId to clientId?.let(::findAccount)
            }
            val nonce = randomValue()
            val verifier = randomValue()
            val grant = authorize(hostId, account, requestConsent, nonce, verifier)
            val tokens = tokenRequest(
                mapOf(
                    "grant_type" to "authorization_code",
                    "code" to grant.code,
                    "code_verifier" to verifier,
                    "redirect_uri" to grant.redirectUri,
                ),
                grant.clientId,
            )
            val idToken = tokens.text("id_token") ?: throw ChatGptException("OpenAI 未返回账户身份凭据")
            val identity = verifyIdentity(idToken, grant.clientId, nonce)
            mutex.withLock {
                val registered = saved.accounts.firstOrNull { it.clientId == grant.clientId }
                if (registered != null && registered.subject != identity.subject) {
                    throw ChatGptException("登录的 ChatGPT 账号与已保存的连接不符")
                }
                val updated = Account(
                    clientId = grant.clientId,
                    subject = identity.subject,
                    email = identity.email,
                    model = registered?.model.orEmpty(),
                    modelOptions = registered?.modelOptions.orEmpty(),
                ).withTokens(tokens, idToken)
                save(saved.withAccount(updated).copy(activeClientId = updated.clientId, enabled = true))
            }
        }
    }

    override suspend fun selectAccount(clientId: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            findAccount(clientId)
            save(saved.copy(activeClientId = clientId, enabled = true))
        }
    }

    override suspend fun setEnabled(enabled: Boolean) = withContext(Dispatchers.IO) {
        mutex.withLock { save(saved.copy(enabled = enabled)) }
    }

    override suspend fun selectModel(clientId: String, model: String) = withContext(Dispatchers.IO) {
        mutex.withLock { save(saved.withAccount(findAccount(clientId).copy(model = model))) }
    }

    override suspend fun saveInferenceOptions(clientId: String, model: String, options: ChatGptInferenceOptions) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val account = findAccount(clientId)
                if (model.isBlank() || account.model != model) return@withLock
                save(saved.withAccount(account.copy(modelOptions = account.modelOptions + (model to options))))
            }
        }

    override suspend fun signOut(clientId: String) = withContext(Dispatchers.IO) {
        loginMutex.withLock {
            mutex.withLock {
                val account = findAccount(clientId)
                val revoked = account.refreshToken.isEmpty() || revoke(account)
                save(saved.withAccount(account.withoutTokens()))
                if (!revoked) throw ChatGptException("已退出本机登录，远程授权未确认撤销，可在 ChatGPT 设置中断开连接")
            }
        }
    }

    override suspend fun accessToken(clientId: String): String = withContext(Dispatchers.IO) {
        mutex.withLock {
            val account = findAccount(clientId)
            if (!account.hasPlanPermission) throw ChatGptException("请先登录并授权使用 ChatGPT 套餐")
            val now = Instant.now().epochSecond
            if (account.accessToken.isNotBlank() && account.expiresAt > now + 60) return@withLock account.accessToken
            if (account.refreshToken.isBlank()) throw ChatGptException("ChatGPT 授权已过期，请重新登录")
            val response = try {
                tokenRequest(mapOf("grant_type" to "refresh_token", "refresh_token" to account.refreshToken), clientId)
            } catch (failure: TokenFailure) {
                if (failure.code in unusableRefreshCodes) {
                    save(saved.withAccount(account.withoutTokens()))
                    throw ChatGptException("ChatGPT 授权已过期，请重新登录")
                }
                throw ChatGptException(failure.message.orEmpty())
            }
            val updated = account.withTokens(response, account.idToken)
            save(saved.withAccount(updated))
            if (!updated.hasPlanPermission) throw ChatGptException("请重新授权使用 ChatGPT 套餐")
            updated.accessToken
        }
    }

    private suspend fun authorize(
        hostId: String,
        account: Account?,
        requestConsent: Boolean,
        nonce: String,
        verifier: String,
    ): Grant {
        val state = randomValue()
        val listener = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val redirect = "http://127.0.0.1:${listener.address.port}$CALLBACK_PATH"
        val pending = CompletableDeferred<Grant>()
        try {
            listener.createContext(CALLBACK_PATH) { exchange ->
                handleCallback(exchange, redirect, state, account?.clientId, pending)
            }
            listener.start()
            val url = URLBuilder("$ISSUER/api/accounts/authorize").apply {
                parameters.append("client_id", account?.clientId ?: DYNAMIC_CLIENT)
                parameters.append("ext_agent_host_id", hostId)
                if (account == null) parameters.append("agent_name_hint", "Bilby")
                account?.email?.takeIf { it.isNotBlank() }?.let { parameters.append("login_hint", it) }
                if (requestConsent) parameters.append("prompt", "consent")
                parameters.append("scope", SCOPES)
                parameters.append("response_type", "code")
                parameters.append("redirect_uri", redirect)
                parameters.append("resource", RESOURCE)
                parameters.append("state", state)
                parameters.append("nonce", nonce)
                parameters.append("code_challenge_method", "S256")
                parameters.append("code_challenge", encode(MessageDigest.getInstance("SHA-256").digest(verifier.encodeToByteArray())))
            }.buildString()
            try {
                Desktop.getDesktop().browse(URI(url))
            } catch (_: Exception) {
                throw ChatGptException("无法打开默认浏览器，请检查 Windows 的默认浏览器设置")
            }
            return withTimeoutOrNull(180_000) { pending.await() }
                ?: throw ChatGptException("ChatGPT 登录等待超时，请重试")
        } finally {
            listener.stop(0)
        }
    }

    private fun handleCallback(
        exchange: HttpExchange,
        redirect: String,
        state: String,
        existingClientId: String?,
        pending: CompletableDeferred<Grant>,
    ) {
        exchange.use {
            if (exchange.requestMethod != "GET" || exchange.requestURI.path != CALLBACK_PATH) {
                exchange.reply(404, "Not found")
                return
            }
            val query = try {
                exchange.requestURI.rawQuery.orEmpty().split('&').filter { '=' in it }.groupBy(
                    { URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) },
                    { URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8) },
                )
            } catch (_: IllegalArgumentException) {
                exchange.reply(400, "Invalid sign-in response")
                return
            }
            val returnedState = query["state"]?.singleOrNull().orEmpty()
            val issuer = query["iss"]?.singleOrNull()
            if (!MessageDigest.isEqual(state.encodeToByteArray(), returnedState.encodeToByteArray()) ||
                ("iss" in query && issuer != ISSUER)
            ) {
                exchange.reply(400, "Invalid sign-in response")
                return
            }
            val cancellation = query["error"]?.singleOrNull()
            val code = query["code"]?.singleOrNull()
            val issuedClientId = query["client_id"]?.singleOrNull()
            val clientId = issuedClientId ?: existingClientId
            if (cancellation != null || code.isNullOrBlank() || clientId.isNullOrBlank() || clientId == DYNAMIC_CLIENT ||
                ("client_id" in query && issuedClientId == null) ||
                (existingClientId != null && existingClientId != clientId)
            ) {
                try {
                    exchange.reply(400, "Sign-in was not completed. Return to Bilby and try again.")
                } finally {
                    pending.completeExceptionally(ChatGptException("ChatGPT 登录未完成或授权已取消"))
                }
                return
            }
            try {
                exchange.reply(200, "Return to Bilby to finish signing in. You can close this tab.")
            } finally {
                pending.complete(Grant(code, clientId, redirect))
            }
        }
    }

    private suspend fun tokenRequest(fields: Map<String, String>, clientId: String): JsonObject {
        val response = http.submitForm("$ISSUER/api/accounts/oauth/token", parameters {
            append("client_id", clientId)
            append("resource", RESOURCE)
            fields.forEach { (name, value) -> append(name, value) }
        })
        val body = try {
            json.parseToJsonElement(response.bodyAsText()) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        }
        if (!response.status.isSuccess()) {
            throw TokenFailure(response.status.value, body?.text("error") ?: (body?.get("error") as? JsonObject)?.text("code"))
        }
        return body ?: throw ChatGptException("OpenAI 未返回有效的授权响应")
    }

    private suspend fun revoke(account: Account): Boolean {
        repeat(2) { attempt ->
            try {
                val response = http.submitForm("$ISSUER/api/accounts/oauth/revoke", parameters {
                    append("token", account.refreshToken)
                    append("token_type_hint", "refresh_token")
                    append("client_id", account.clientId)
                })
                if (response.status.isSuccess()) return true
                if (response.status.value < 500) return false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                BiliLog.w("ChatGPT 远程退出请求未完成")
            }
            if (attempt == 0) delay(500)
        }
        return false
    }

    private suspend fun verifyIdentity(token: String, clientId: String, nonce: String): Identity {
        val parts = token.split('.')
        if (parts.size != 3) throw invalidIdentity()
        try {
            val header = json.parseToJsonElement(decode(parts[0]).decodeToString()) as? JsonObject ?: throw invalidIdentity()
            val kid = header.text("kid") ?: throw invalidIdentity()
            if (header.text("alg") != "RS256") throw invalidIdentity()
            val result = http.get("$ISSUER/.well-known/jwks.json")
            if (!result.status.isSuccess()) throw ChatGptException("未能获取 OpenAI 身份验证公钥")
            val keySet = json.parseToJsonElement(result.bodyAsText()) as? JsonObject
            val key = (keySet?.get("keys") as? JsonArray).orEmpty().filterIsInstance<JsonObject>().firstOrNull {
                it.text("kid") == kid && it.text("kty") == "RSA" && it.text("use") in listOf(null, "sig")
            } ?: throw invalidIdentity()
            val n = BigInteger(1, decode(key.text("n") ?: throw invalidIdentity()))
            val e = BigInteger(1, decode(key.text("e") ?: throw invalidIdentity()))
            val signature = Signature.getInstance("SHA256withRSA")
            signature.initVerify(KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(n, e)))
            signature.update("${parts[0]}.${parts[1]}".encodeToByteArray())
            if (!signature.verify(decode(parts[2]))) throw invalidIdentity()

            val claims = json.parseToJsonElement(decode(parts[1]).decodeToString()) as? JsonObject ?: throw invalidIdentity()
            val audiences = when (val aud = claims["aud"]) {
                is JsonPrimitive -> listOfNotNull(aud.contentOrNull)
                is JsonArray -> aud.filterIsInstance<JsonPrimitive>().mapNotNull { it.contentOrNull }
                else -> emptyList()
            }
            val authorizedParty = claims.text("azp")
            val expiry = claims.text("exp")?.toLongOrNull() ?: throw invalidIdentity()
            val now = Instant.now().epochSecond
            if (claims.text("iss") != ISSUER || clientId !in audiences ||
                ((audiences.size > 1 || authorizedParty != null) && authorizedParty != clientId) ||
                expiry <= now || claims.text("nonce") != nonce
            ) throw invalidIdentity()
            return Identity(claims.text("sub")?.takeIf { it.isNotBlank() } ?: throw invalidIdentity(), claims.text("email").orEmpty())
        } catch (_: IllegalArgumentException) {
            throw invalidIdentity()
        } catch (_: java.security.GeneralSecurityException) {
            throw invalidIdentity()
        }
    }

    private fun invalidIdentity() = ChatGptException("未能验证 OpenAI 返回的账户身份，请重新登录")

    private fun findAccount(clientId: String): Account = saved.accounts.firstOrNull { it.clientId == clientId }
        ?: throw ChatGptException("没有这个 ChatGPT 连接，请重新登录")

    private fun save(next: Connections) {
        if (loadFailed) throw ChatGptException("无法解锁本机 ChatGPT 凭据，请使用原 Windows 账户")
        val directory = Files.createDirectories(file.toPath().parent)
        val temp = Files.createTempFile(directory, "chatgpt-", ".tmp")
        try {
            Files.write(temp, Crypt32Util.cryptProtectData(json.encodeToString(next).encodeToByteArray()))
            Files.move(temp, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
        saved = next
        current.value = next.toState()
    }

    private fun randomValue() = encode(ByteArray(32).also(random::nextBytes))
    private fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun decode(value: String): ByteArray = Base64.getUrlDecoder().decode(value)

    private class Grant(val code: String, val clientId: String, val redirectUri: String)
    private class Identity(val subject: String, val email: String)
    private class TokenFailure(status: Int, val code: String?) : ChatGptException("OpenAI 授权请求失败 ($status)")

    @Serializable
    private data class Connections(
        val hostId: String = "",
        val accounts: List<Account> = emptyList(),
        val activeClientId: String? = null,
        val enabled: Boolean = false,
    ) {
        fun withAccount(account: Account): Connections = copy(
            accounts = if (accounts.any { it.clientId == account.clientId }) {
                accounts.map { if (it.clientId == account.clientId) account else it }
            } else accounts + account,
        )

        fun toState() = ChatGptConnectionState(
            accounts = accounts.mapIndexed { index, account ->
                val label = "${account.email.ifBlank { "ChatGPT" }} (${index + 1})"
                ChatGptAccount(
                    clientId = account.clientId,
                    label = label,
                    hasPlanPermission = account.hasPlanPermission,
                    model = account.model,
                    signedIn = account.accessToken.isNotBlank(),
                    inferenceOptions = account.modelOptions[account.model] ?: ChatGptInferenceOptions(),
                )
            },
            activeClientId = activeClientId,
            enabled = enabled,
        )
    }

    @Serializable
    private data class Account(
        val clientId: String,
        val subject: String,
        val email: String,
        val model: String = "",
        val modelOptions: Map<String, ChatGptInferenceOptions> = emptyMap(),
        val accessToken: String = "",
        val refreshToken: String = "",
        val idToken: String = "",
        val expiresAt: Long = 0,
        val scopes: List<String> = emptyList(),
    ) {
        val hasPlanPermission: Boolean get() = accessToken.isNotBlank() && PLAN_SCOPE in scopes && "resource.invoke" in scopes

        fun withTokens(tokens: JsonObject, validatedIdToken: String): Account {
            val access = tokens.text("access_token")?.takeIf { it.isNotBlank() }
            val ttl = tokens.text("expires_in")?.toLongOrNull()
            if (access == null || ttl == null || ttl <= 0 || !tokens.text("token_type").equals("Bearer", ignoreCase = true)) {
                throw ChatGptException("OpenAI 未返回有效的访问凭据")
            }
            return copy(
                accessToken = access,
                refreshToken = tokens.text("refresh_token") ?: refreshToken,
                idToken = validatedIdToken,
                expiresAt = Instant.now().epochSecond + ttl,
                scopes = tokens.text("scope")?.split(' ')?.filter { it.isNotBlank() } ?: scopes,
            )
        }

        fun withoutTokens() = copy(accessToken = "", refreshToken = "", idToken = "", expiresAt = 0, scopes = emptyList())

        override fun toString(): String = "ChatGPT account credentials"
    }

    private companion object {
        const val ISSUER = "https://auth.openai.com"
        const val RESOURCE = "https://api.openai.com/v1"
        const val DYNAMIC_CLIENT = "dynamic_agent_client"
        const val CALLBACK_PATH = "/auth/callback"
        const val PLAN_SCOPE = "chatgpt.tokens.use.direct"
        const val SCOPES = "openid profile email offline_access resource.invoke $PLAN_SCOPE"
        val unusableRefreshCodes = setOf(
            "invalid_grant", "invalid_refresh_token", "token_expired", "refresh_token_expired",
            "refresh_token_invalidated", "refresh_token_reused",
        )
    }
}

private fun HttpExchange.reply(status: Int, message: String) {
    responseHeaders.set("Content-Type", "text/plain; charset=UTF-8")
    responseHeaders.set("Cache-Control", "no-store")
    responseHeaders.set("Referrer-Policy", "no-referrer")
    val body = message.encodeToByteArray()
    sendResponseHeaders(status, body.size.toLong())
    responseBody.use { it.write(body) }
}
