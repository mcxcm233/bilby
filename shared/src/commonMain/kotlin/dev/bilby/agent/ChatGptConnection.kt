package dev.bilby.agent

import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

const val CHATGPT_USAGE_URL = "https://chatgpt.com/settings/usage"

@Serializable
enum class ChatGptReasoningEffort(val apiValue: String?) {
    Default(null),
    None("none"),
    Minimal("minimal"),
    Low("low"),
    Medium("medium"),
    High("high"),
    ExtraHigh("xhigh"),
    Max("max"),
}

@Serializable
data class ChatGptInferenceOptions(
    val reasoningEffort: ChatGptReasoningEffort = ChatGptReasoningEffort.Default,
    val fast: Boolean = false,
)

data class ChatGptAccount(
    val clientId: String,
    val label: String,
    val hasPlanPermission: Boolean,
    val model: String,
    val signedIn: Boolean = hasPlanPermission,
    val inferenceOptions: ChatGptInferenceOptions = ChatGptInferenceOptions(),
)

data class ChatGptConnectionState(
    val accounts: List<ChatGptAccount> = emptyList(),
    val activeClientId: String? = null,
    val enabled: Boolean = false,
) {
    val activeAccount: ChatGptAccount? get() = accounts.firstOrNull { it.clientId == activeClientId }
    val isConfigured: Boolean get() = activeAccount?.let { it.hasPlanPermission && it.model.isNotBlank() } == true
}

/** 认证由平台负责。公共搜索流程只能取经授权的短期令牌。 */
interface ChatGptConnection {
    val state: StateFlow<ChatGptConnectionState>
    suspend fun signIn(clientId: String?, requestConsent: Boolean = false)
    suspend fun selectAccount(clientId: String)
    suspend fun signOut(clientId: String)
    suspend fun setEnabled(enabled: Boolean)
    suspend fun selectModel(clientId: String, model: String)
    suspend fun saveInferenceOptions(clientId: String, model: String, options: ChatGptInferenceOptions)
    suspend fun accessToken(clientId: String): String
}

/** 可安全显示在助理界面上的官方接入错误。 */
internal open class ChatGptException(message: String) : IllegalStateException(message)
