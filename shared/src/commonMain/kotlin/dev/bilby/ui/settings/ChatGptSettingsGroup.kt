package dev.bilby.ui.settings

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.bilby.agent.CHATGPT_USAGE_URL
import dev.bilby.agent.ChatGptInferenceOptions
import dev.bilby.agent.ChatGptReasoningEffort
import dev.bilby.resources.*
import dev.bilby.stringResource
import dev.bilby.ui.LocalSystemActions

sealed interface ChatGptSettingsAction {
    data class SignIn(val clientId: String? = null, val requestConsent: Boolean = false) : ChatGptSettingsAction
    data object CancelLogin : ChatGptSettingsAction
    data class SelectAccount(val clientId: String) : ChatGptSettingsAction
    data class SignOut(val clientId: String) : ChatGptSettingsAction
    data class SetEnabled(val enabled: Boolean) : ChatGptSettingsAction
    data class LoadModels(val clientId: String) : ChatGptSettingsAction
    data class SelectModel(val clientId: String, val model: String) : ChatGptSettingsAction
    data class SaveInferenceOptions(
        val clientId: String,
        val model: String,
        val options: ChatGptInferenceOptions,
    ) : ChatGptSettingsAction
}

@Composable
internal fun ChatGptSettingsGroup(state: SettingsUiState, onAction: (ChatGptSettingsAction) -> Unit) {
    val connection = state.chatGpt ?: return
    val active = connection.activeAccount
    val system = LocalSystemActions.current
    var showModels by remember(active?.clientId) { mutableStateOf(false) }
    SettingsGroup(title = stringResource(Res.string.settings_chatgpt)) {
        row { position ->
            ToggleSettingRow(
                position = position,
                icon = Icons.Outlined.AutoAwesome,
                title = stringResource(Res.string.settings_chatgpt_enable),
                subtitle = stringResource(Res.string.settings_chatgpt_enable_hint),
                checked = connection.enabled,
                onCheckedChange = { onAction(ChatGptSettingsAction.SetEnabled(it)) },
                loading = state.chatGptBusy,
            )
        }
        for (account in connection.accounts) row { position ->
            SettingRow(
                position = position,
                icon = Icons.Outlined.AccountCircle,
                title = account.label,
                selected = account == active,
                subtitle = if (account.hasPlanPermission) {
                    stringResource(Res.string.settings_chatgpt_authorized)
                } else stringResource(Res.string.settings_chatgpt_grant),
                onClick = if (state.chatGptBusy) null else {
                    {
                        onAction(if (account.hasPlanPermission) ChatGptSettingsAction.SelectAccount(account.clientId)
                        else ChatGptSettingsAction.SignIn(account.clientId, requestConsent = true))
                    }
                },
            )
        }
        row { position ->
            val title = when {
                state.chatGptSigningIn -> Res.string.settings_chatgpt_cancel
                connection.accounts.isEmpty() -> Res.string.settings_chatgpt_sign_in
                else -> Res.string.settings_chatgpt_add
            }
            SettingRow(
                position = position,
                icon = Icons.Outlined.Add,
                title = stringResource(title),
                subtitle = if (state.chatGptSigningIn) stringResource(Res.string.settings_chatgpt_browser) else null,
                onClick = when {
                    state.chatGptSigningIn -> ({ onAction(ChatGptSettingsAction.CancelLogin) })
                    state.chatGptBusy -> null
                    else -> ({ onAction(ChatGptSettingsAction.SignIn()) })
                },
            )
        }
        if (active != null && active.hasPlanPermission) {
            row { position ->
                SettingRow(
                    position = position,
                    icon = Icons.Outlined.AutoAwesome,
                    title = stringResource(Res.string.settings_chatgpt_model),
                    value = active.model.ifBlank { stringResource(Res.string.settings_not_configured) },
                    onClick = if (state.chatGptBusy) null else {
                        {
                            showModels = true
                            onAction(ChatGptSettingsAction.LoadModels(active.clientId))
                        }
                    },
                )
            }
            if (active.model.isNotBlank()) {
                val options = active.inferenceOptions
                row { position ->
                    ChoiceRow(
                        position = position,
                        icon = Icons.Outlined.AutoAwesome,
                        title = stringResource(Res.string.settings_chatgpt_reasoning),
                        options = ChatGptReasoningEffort.entries,
                        selected = options.reasoningEffort,
                        label = { effort -> effort.apiValue ?: stringResource(Res.string.settings_chatgpt_reasoning_default) },
                        onChange = { effort ->
                            onAction(ChatGptSettingsAction.SaveInferenceOptions(
                                active.clientId, active.model, options.copy(reasoningEffort = effort),
                            ))
                        },
                        enabled = !state.chatGptBusy,
                    )
                }
                row { position ->
                    ToggleSettingRow(
                        position = position,
                        icon = Icons.Outlined.Speed,
                        title = stringResource(Res.string.settings_chatgpt_fast),
                        subtitle = stringResource(Res.string.settings_chatgpt_fast_hint),
                        checked = options.fast,
                        onCheckedChange = { fast ->
                            onAction(ChatGptSettingsAction.SaveInferenceOptions(
                                active.clientId, active.model, options.copy(fast = fast),
                            ))
                        },
                        loading = state.chatGptBusy,
                    )
                }
            }
        }
        if (active != null && active.signedIn) {
            row { position ->
                SettingRow(
                    position = position,
                    icon = Icons.AutoMirrored.Outlined.Logout,
                    title = stringResource(Res.string.settings_chatgpt_sign_out),
                    onClick = if (state.chatGptBusy) null else ({ onAction(ChatGptSettingsAction.SignOut(active.clientId)) }),
                )
            }
        }
        row { position ->
            SettingRow(
                position = position,
                icon = Icons.Outlined.NetworkCheck,
                title = stringResource(Res.string.settings_chatgpt_usage),
                target = RowTarget.External,
                onClick = { system.openInBrowser(CHATGPT_USAGE_URL) },
            )
        }
        state.chatGptError?.let { error ->
            row { position ->
                SettingRow(position, Icons.Outlined.ErrorOutline, error)
            }
        }
    }

    if (showModels && active != null) {
        AlertDialog(
            onDismissRequest = { showModels = false },
            title = { Text(stringResource(Res.string.settings_chatgpt_model)) },
            text = {
                when (val models = state.chatGptModels) {
                    LlmModelsState.Idle, LlmModelsState.Loading -> CircularProgressIndicator()
                    is LlmModelsState.Failed -> Text(models.message)
                    is LlmModelsState.Loaded -> if (models.models.isEmpty()) {
                        Text(stringResource(Res.string.settings_chatgpt_models_empty))
                    } else LazyColumn(Modifier.heightIn(max = 340.dp)) {
                        items(models.models, key = { it.id }) { model ->
                            DropdownMenuItem(
                                text = { Text(model.displayName ?: model.id) },
                                onClick = {
                                    showModels = false
                                    onAction(ChatGptSettingsAction.SelectModel(active.clientId, model.id))
                                },
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showModels = false }) { Text(stringResource(Res.string.action_close)) }
            },
            dismissButton = if (state.chatGptModels is LlmModelsState.Failed) {
                { TextButton(onClick = { onAction(ChatGptSettingsAction.LoadModels(active.clientId)) }) {
                    Text(stringResource(Res.string.action_retry))
                } }
            } else null,
        )
    }
}
