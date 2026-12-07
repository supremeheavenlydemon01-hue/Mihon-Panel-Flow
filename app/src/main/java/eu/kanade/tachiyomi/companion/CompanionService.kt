package eu.kanade.tachiyomi.companion

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.companion.api.CompanionApiServer
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.util.system.notificationBuilder
import logcat.LogPriority
import mihon.app.di.appGraph
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR

class CompanionService : Service() {

    @Inject
    lateinit var apiServer: CompanionApiServer

    @Inject
    lateinit var companionPreferences: CompanionPreferences

    override fun onCreate() {
        super.onCreate()
        applicationContext.appGraph.inject(this)
        promoteToForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                apiServer.stopServer()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                startServerSafe(restart = true)
                promoteToForeground()
                return START_NOT_STICKY
            }
            else -> {
                startServerSafe(restart = false)
                promoteToForeground()
                return START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        if (::apiServer.isInitialized) {
            apiServer.stopServer()
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startServerSafe(restart: Boolean) {
        try {
            if (restart) {
                apiServer.restartServer()
            } else {
                apiServer.startServer()
            }
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "Failed to start PanelFlow Companion API server" }
            stopSelf()
        }
    }

    private fun promoteToForeground() {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CompanionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val bindHost = apiServer.currentBindHost()
        val port = companionPreferences.portNumber()
        val notification = notificationBuilder(Notifications.CHANNEL_COMPANION_SERVER) {
            setSmallIcon(R.drawable.ic_mihon)
            setOngoing(true)
            setOnlyAlertOnce(true)
            setContentTitle(stringResource(MR.strings.companion_service_title))
            setContentText(stringResource(MR.strings.companion_service_text, bindHost, port))
            setContentIntent(openAppIntent)
            addAction(
                0,
                stringResource(MR.strings.companion_service_action_stop),
                stopPendingIntent,
            )
        }.build()

        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, Notifications.ID_COMPANION_SERVER, notification, serviceType)
    }

    companion object {
        private const val ACTION_START = "eu.kanade.tachiyomi.companion.START"
        private const val ACTION_STOP = "eu.kanade.tachiyomi.companion.STOP"
        private const val ACTION_RESTART = "eu.kanade.tachiyomi.companion.RESTART"

        fun start(context: Context) {
            val intent = Intent(context, CompanionService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun restart(context: Context) {
            val intent = Intent(context, CompanionService::class.java).setAction(ACTION_RESTART)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val _ = context.stopService(Intent(context, CompanionService::class.java))
        }
    }
}
