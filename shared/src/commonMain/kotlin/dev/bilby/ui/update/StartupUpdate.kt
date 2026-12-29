package dev.bilby.ui.update

import androidx.compose.foundation.text.selection.SelectionContainer
import dev.bilby.ui.components.LocalPointerSource

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.bilby.AppBuild
import dev.bilby.data.SettingsStore
import dev.bilby.resources.*
import dev.bilby.stringResource
import dev.bilby.ui.components.MarkdownText
import dev.bilby.ui.theme.Spacing
import dev.bilby.ui.theme.tabular
import dev.bilby.update.AppUpdateService
import dev.bilby.update.AvailableUpdate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * 开屏那一次更新检查。挂在应用根部、登录之后,一次进程一次(见
 * [AppUpdateService.checkOnStartup])。
 *
 * **失败什么都不弹。** 主动去设置页点「检查更新」的人在等一个答复,开屏这一次没人在等 ——
 * 弹一句「检查更新失败」只是在通知用户一件他没问过的事情失败了。日志照记。
 */
@Composable
fun StartupUpdatePrompt(updater: AppUpdateService, settings: SettingsStore, persistScope: CoroutineScope) {
    LaunchedEffect(updater) {
        // 压过的那一版不再提。判据是版本号相等,不是「压过没有」,见 SettingsStore。
        updater.checkOnStartup { version -> settings.ignoredUpdateVersion.first() == version }
    }
    val update = updater.startupUpdate ?: return
    UpdateDialog(
        update = update,
        onDismiss = updater::dismissStartupUpdate,
        // 落盘走 persistScope:弹窗一关,这个函数就提前返回、离开组合,它的 scope 随之取消。
        onIgnore = {
            updater.dismissStartupUpdate()
            persistScope.launch { settings.saveIgnoredUpdateVersion(update.version) }
        },
    )
}

/** 上游新版本说明，开屏与设置页共用。 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun UpdateDialog(
    update: AvailableUpdate,
    onDismiss: () -> Unit,
    onIgnore: (() -> Unit)? = null,
) {
    val compactHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() } < 480.dp
    val notesMaxHeight = if (compactHeight) NotesMaxHeightCompact else NotesMaxHeight
    val notesScroll = rememberScrollState()
    val notesSurfaceColor = MaterialTheme.colorScheme.surfaceContainerHighest

    AlertDialog(
        onDismissRequest = onDismiss,
        // **撑开到接近整屏宽。** 平台默认宽度是给「一句话加两个按钮」定的,而这里装的是一整篇
        // 更新说明:按默认宽度排,每行只剩十来个字。宽窗口里封顶,一行太长同样难读。
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.fillMaxWidth(DialogWidthFraction).widthIn(max = DialogMaxWidth),
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.Hair)) {
                Text(stringResource(Res.string.update_dialog_title, update.version))
                Text(
                    text = stringResource(Res.string.update_dialog_current, AppBuild.versionName),
                    style = MaterialTheme.typography.bodyMedium.tabular,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        text = {
            Surface(
                color = notesSurfaceColor,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .heightIn(max = notesMaxHeight)
                        .drawWithContent {
                            drawContent()
                            val fadePx = 20.dp.toPx()
                            if (notesScroll.canScrollBackward) {
                                drawRect(
                                    brush = Brush.verticalGradient(
                                        colors = listOf(notesSurfaceColor, Color.Transparent),
                                        startY = 0f,
                                        endY = fadePx,
                                    ),
                                    topLeft = Offset.Zero,
                                    size = Size(size.width, fadePx),
                                )
                            }
                            if (notesScroll.canScrollForward) {
                                drawRect(
                                    brush = Brush.verticalGradient(
                                        colors = listOf(Color.Transparent, notesSurfaceColor),
                                        startY = size.height - fadePx,
                                        endY = size.height,
                                    ),
                                    topLeft = Offset(0f, size.height - fadePx),
                                    size = Size(size.width, fadePx),
                                )
                            }
                        }
                        .verticalScroll(notesScroll)
                        .padding(Spacing.Cozy),
                ) {
                    val pointerSelectsNotes = !LocalPointerSource.current.isTouchLike
                    val notesBody: @Composable () -> Unit = {
                        MarkdownText(
                            text = update.notes.ifBlank { stringResource(Res.string.update_dialog_no_notes) },
                            stopAtHeadings = DownloadPageSections,
                        )
                    }
                    if (pointerSelectsNotes) SelectionContainer(content = notesBody) else notesBody()
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(Res.string.action_close)) }
        },
        dismissButton = if (onIgnore != null) {
            { TextButton(onClick = onIgnore) { Text(stringResource(Res.string.update_ignore_version)) } }
        } else null,
    )
}

/** 更新说明最多占这么高,再长就在里面滚。再高按钮会被顶出屏幕。 */
private val NotesMaxHeight = 380.dp
private val NotesMaxHeightCompact = 180.dp

/** 宽窗口里对话框的上限,同 Piko:再宽一行字就太长。 */
private val DialogMaxWidth = 560.dp

/**
 * release 正文里属于下载页的几节,应用内不画(见 [MarkdownText] 的 stopAtHeadings)。
 *
 * 与 `.github/workflows/release.yml` 里模板拼上去的标题逐字对应。**改那边要改这里** ——
 * 对不上的后果是这两节又出现在更新对话框里,不会有任何报错。
 */
private val DownloadPageSections = setOf("安装", "校验")

/** 弹窗占屏宽的比例。两侧各留一点,让人看得出底下还有东西。 */
private const val DialogWidthFraction = 0.92f
