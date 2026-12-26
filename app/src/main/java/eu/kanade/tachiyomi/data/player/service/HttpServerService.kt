package eu.kanade.tachiyomi.data.player.service

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.animesource.model.HttpServer
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.notificationBuilder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import uy.kohesive.injekt.injectLazy

class HttpServerService : Service() {
    private var httpServer: HttpServer? = null
    private var currentSourceId: Long = -1L
    private val sourceManager: SourceManager by injectLazy()

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("ReturnCount")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            completeWaiter(null)
            stopSelf()
            return START_NOT_STICKY
        }

        val sourceId = intent?.getLongExtra(EXTRA_SOURCE_ID, -1L) ?: -1L
        if (sourceId == -1L) {
            completeWaiter(null)
            stopSelf()
            return START_NOT_STICKY
        }

        // Reuse the already-running server if it belongs to the same source.
        val existing = httpServer
        if (existing != null && existing.isRunning() && currentSourceId == sourceId && existing.listeningPort > 1) {
            port = existing.listeningPort
            _isRunning.value = true
            completeWaiter(port)
            return START_STICKY
        }

        stopCurrentServer()

        val server = (sourceManager.get(sourceId) as? AnimeHttpSource)?.createHttpServer()
        if (server == null) {
            logcat(LogPriority.WARN) { "Source $sourceId did not provide an HttpServer instance" }
            completeWaiter(null)
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            server.start()
            val listeningPort = server.listeningPort
            if (listeningPort <= 1) {
                server.stop()
                completeWaiter(null)
                stopSelf()
                return START_NOT_STICKY
            }
            httpServer = server
            currentSourceId = sourceId
            port = listeningPort
            _isRunning.value = true
            completeWaiter(listeningPort)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to start extension HTTP server" }
            runCatching { server.stop() }
            completeWaiter(null)
            stopSelf()
            return START_NOT_STICKY
        }

        val stopIntent = Intent(this, HttpServerService::class.java).apply {
            action = ACTION_STOP
        }
        val pendingStopIntent = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = notificationBuilder(Notifications.CHANNEL_HTTP_SERVER) {
            setLargeIcon(BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher))
            setSmallIcon(R.drawable.ic_dns_24dp)
            addAction(
                R.drawable.ic_close_24dp,
                stringResource(MR.strings.action_close),
                pendingStopIntent,
            )
            setContentText("Extension HTTP server is running")
            setAutoCancel(false)
            setOngoing(true)
            setUsesChronometer(true)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                Notifications.ID_HTTP_SERVER,
                builder.build(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(Notifications.ID_HTTP_SERVER, builder.build())
        }

        return START_STICKY
    }

    override fun onDestroy() {
        stopCurrentServer()
        synchronized(lock) { activeOwners.clear() }
        completeWaiter(null)
        super.onDestroy()
    }

    private fun stopCurrentServer() {
        _isRunning.value = false
        port = 0
        currentSourceId = -1L
        runCatching { httpServer?.stop() }
        httpServer = null
    }

    companion object {
        private const val NAME = "HttpServerService"
        private const val START_TIMEOUT_MS = 10_000L
        private val ACTION_STOP = "${BuildConfig.APPLICATION_ID}.$NAME.ACTION_STOP"
        const val EXTRA_SOURCE_ID = "$NAME.EXTRA.SOURCE.ID"

        private val lock = Any()
        private var startWaiter: CompletableDeferred<Int?>? = null
        private val activeOwners = HashSet<String>()

        private val _isRunning = MutableStateFlow(false)
        val isRunning = _isRunning.asStateFlow()

        @Volatile
        var port: Int = 0

        private fun completeWaiter(boundPort: Int?) {
            synchronized(lock) {
                startWaiter?.complete(boundPort)
                startWaiter = null
            }
        }

        suspend fun startAndWait(
            context: Context,
            sourceId: Long,
            owner: String = "default",
        ): Int? {
            val waiter = CompletableDeferred<Int?>()
            synchronized(lock) {
                startWaiter?.cancel()
                startWaiter = waiter
                activeOwners.add(owner)
            }
            val intent = Intent(context.applicationContext, HttpServerService::class.java).apply {
                putExtra(EXTRA_SOURCE_ID, sourceId)
            }
            return try {
                ContextCompat.startForegroundService(context.applicationContext, intent)
                val boundPort = withTimeoutOrNull(START_TIMEOUT_MS) { waiter.await() }
                if (boundPort == null || boundPort <= 1) {
                    synchronized(lock) {
                        activeOwners.remove(owner)
                        if (startWaiter === waiter) startWaiter = null
                    }
                    null
                } else {
                    boundPort
                }
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Could not start HttpServerService" }
                synchronized(lock) {
                    activeOwners.remove(owner)
                    if (startWaiter === waiter) startWaiter = null
                }
                null
            }
        }

        fun stop(context: Context, owner: String = "default") {
            val shouldStop = synchronized(lock) {
                activeOwners.remove(owner)
                activeOwners.isEmpty()
            }
            if (!shouldStop) return
            val stopIntent = Intent(context.applicationContext, HttpServerService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.applicationContext.startService(stopIntent) }
        }
    }
}
