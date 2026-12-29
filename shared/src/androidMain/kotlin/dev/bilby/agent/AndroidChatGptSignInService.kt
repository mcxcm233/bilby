package dev.bilby.agent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.bilby.BiliLog
import dev.bilby.getStringBlocking
import dev.bilby.resources.Res
import dev.bilby.resources.chatgpt_authorization_notification
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The browser returns over loopback while the Bilby activity is in the background. */
class AndroidChatGptSignInService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val attempt = active?.takeIf { it.id == intent?.getIntExtra(EXTRA_ATTEMPT, 0) }
        if (attempt == null) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        try {
            val title = getStringBlocking(Res.string.chatgpt_authorization_notification)
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_LOW),
            )
            val notification = NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setContentTitle(title)
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            attempt.ready.complete(Unit)
        } catch (e: RuntimeException) {
            BiliLog.w("ChatGPT 登录前台服务启动失败", e)
            attempt.ready.completeExceptionally(ChatGptException(START_FAILURE))
            stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    internal companion object {
        private const val CHANNEL = "chatgpt-sign-in"
        private const val NOTIFICATION_ID = 41_057
        private const val EXTRA_ATTEMPT = "dev.bilby.chatgpt.ATTEMPT"
        private const val START_FAILURE = "无法启动 ChatGPT 登录，请返回 Bilby 后重试"

        // Only accessed on the main thread. The service never receives credentials or an OAuth URL.
        private var active: Attempt? = null
        private var nextId = 0

        suspend fun keepCallbackAvailable(context: Context, signIn: suspend () -> Unit) =
            withContext(Dispatchers.Main.immediate) {
                if (active != null) throw ChatGptException("已有 ChatGPT 登录正在进行")
                val attempt = Attempt(++nextId)
                val service = Intent(context, AndroidChatGptSignInService::class.java).putExtra(EXTRA_ATTEMPT, attempt.id)
                active = attempt
                try {
                    try {
                        ContextCompat.startForegroundService(context, service)
                    } catch (e: RuntimeException) {
                        BiliLog.w("无法启动 ChatGPT 登录前台服务", e)
                        throw ChatGptException(START_FAILURE)
                    }
                    withTimeoutOrNull(5_000) { attempt.ready.await() } ?: throw ChatGptException(START_FAILURE)
                    signIn()
                } finally {
                    active = null
                    context.stopService(service)
                }
            }

        private class Attempt(val id: Int, val ready: CompletableDeferred<Unit> = CompletableDeferred())
    }
}
