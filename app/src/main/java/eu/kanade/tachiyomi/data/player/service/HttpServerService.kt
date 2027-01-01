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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import uy.kohesive.injekt.injectLazy
import java.util.concurrent.atomic.AtomicLong

class HttpServerService : Service() {

    private val sourceManager: SourceManager by injectLazy()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val instanceServers = java.util.concurrent.ConcurrentHashMap<Long, ServerEntry>()
    private var isInForeground = false
    @Volatile
    private var lastStartId: Int = -1

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("ReturnCount")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_USER_STOP -> {
                stopAllServers()
                stopForegroundIfNeeded()
                stopSelf(startId)
                return START_NOT_STICKY
            }
            ACTION_STOP_IF_EMPTY -> {
                val shouldStop = synchronized(lock) {
                    servers.isEmpty() && pendingStarts.isEmpty()
                }
                if (shouldStop) {
                    stopForegroundIfNeeded()
                    stopSelf(startId)
                }
                return if (shouldStop) START_NOT_STICKY else START_STICKY
            }
        }

        // Always promote immediately so Android's foreground-service deadline is met
        // even if source creation fails or server startup is slow.
        promoteToForeground()

        val sourceId = intent?.getLongExtra(EXTRA_SOURCE_ID, -1L) ?: -1L
        val requestId = intent?.getLongExtra(EXTRA_REQUEST_ID, -1L) ?: -1L
        if (sourceId == -1L || requestId == -1L) {
            if (requestId != -1L) {
                failPendingRequest(requestId)
            }
            maybeStopIfIdle(startId)
            return START_NOT_STICKY
        }

        var reusePort: Int? = null
        var pendingToStart: PendingStart? = null
        var startNewServer = false
        synchronized(lock) {
            val pending = pendingStarts[requestId]
            if (pending == null || pending.cancelled || pending.sourceId != sourceId) {
                pendingStarts.remove(requestId)
            } else {
                val existing = servers[sourceId]
                if (existing != null && existing.server.isRunning() && existing.server.listeningPort > 1) {
                    existing.leases.add(pending.token)
                    pendingStarts.remove(requestId)
                    reusePort = existing.server.listeningPort
                    pending.waiter.complete(reusePort)
                } else {
                    if (existing != null) {
                        servers.remove(sourceId)
                        instanceServers.remove(sourceId)
                        runCatching { existing.server.stop() }
                    }
                    val waitingList = startingSources.getOrPut(sourceId) { ArrayList() }
                    if (waitingList.isEmpty()) {
                        startNewServer = true
                    }
                    waitingList.add(pending)
                    pendingToStart = pending
                }
            }
        }

        if (reusePort != null) {
            updatePublishedState()
            return START_STICKY
        }

        if (pendingToStart == null) {
            maybeStopIfIdle(startId)
            return START_STICKY
        }

        if (startNewServer) {
            serviceScope.launch {
                startSourceServer(sourceId)
            }
        }

        return START_STICKY
    }

    private fun startSourceServer(sourceId: Long) {
        val server = try {
            (sourceManager.get(sourceId) as? AnimeHttpSource)?.createHttpServer()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "createHttpServer() threw for source $sourceId" }
            null
        }

        if (server == null) {
            logcat(LogPriority.WARN) { "Source $sourceId did not provide an HttpServer instance" }
            completeStartingSource(sourceId, null, null)
            return
        }

        val listeningPort = try {
            server.start()
            val boundPort = server.listeningPort
            if (!server.isRunning() || boundPort <= 1) {
                runCatching { server.stop() }
                null
            } else {
                boundPort
            }
        } catch (e: CancellationException) {
            runCatching { server.stop() }
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to start extension HTTP server for source $sourceId" }
            runCatching { server.stop() }
            null
        }

        if (listeningPort == null) {
            completeStartingSource(sourceId, null, null)
        } else {
            completeStartingSource(sourceId, server, listeningPort)
        }
    }

    private fun completeStartingSource(sourceId: Long, server: HttpServer?, boundPort: Int?) {
        val toComplete: List<PendingStart>
        val activeLeases = HashSet<Long>()
        var stopNewServer = false
        synchronized(lock) {
            toComplete = startingSources.remove(sourceId).orEmpty()
            toComplete.forEach { pending ->
                pendingStarts.remove(pending.requestId)
                if (!pending.cancelled) {
                    activeLeases.add(pending.token)
                }
            }
            if (serviceScope.isActive && server != null && boundPort != null && boundPort > 1 && activeLeases.isNotEmpty()) {
                val entry = ServerEntry(server = server, leases = activeLeases, ownerService = this)
                servers[sourceId] = entry
                instanceServers[sourceId] = entry
            } else if (server != null) {
                stopNewServer = true
            }
        }

        if (stopNewServer && server != null) {
            runCatching { server.stop() }
        }

        val resultPort = if (!stopNewServer && serviceScope.isActive && server != null && boundPort != null && activeLeases.isNotEmpty()) {
            boundPort
        } else {
            null
        }
        toComplete.forEach { pending ->
            pending.waiter.complete(if (pending.cancelled) null else resultPort)
        }

        updatePublishedState()
        synchronized(lock) {
            if (servers.isEmpty() && pendingStarts.isEmpty()) {
                stopForegroundIfNeeded()
                val stopId = lastStartId
                if (stopId > 0) {
                    stopSelf(stopId)
                } else {
                    stopSelf()
                }
            }
        }
    }

    private fun failPendingRequest(requestId: Long) {
        val pending = synchronized(lock) {
            val removed = pendingStarts.remove(requestId)
            if (removed != null) {
                startingSources[removed.sourceId]?.remove(removed)
                if (startingSources[removed.sourceId]?.isEmpty() == true) {
                    startingSources.remove(removed.sourceId)
                }
            }
            removed
        }
        pending?.waiter?.complete(null)
    }

    private fun promoteToForeground() {
        if (isInForeground) return
        val stopIntent = Intent(this, HttpServerService::class.java).apply {
            action = ACTION_USER_STOP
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
        isInForeground = true
    }

    private fun stopForegroundIfNeeded() {
        if (isInForeground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            isInForeground = false
        }
    }

    private fun maybeStopIfIdle(startId: Int) {
        val shouldStop = synchronized(lock) {
            servers.isEmpty() && pendingStarts.isEmpty()
        }
        if (shouldStop) {
            stopForegroundIfNeeded()
            stopSelf(startId)
        }
    }

    private fun stopAllServers() {
        val toStop: List<HttpServer>
        val waitersToFail: List<PendingStart>
        synchronized(lock) {
            toStop = instanceServers.values.map { it.server }
            instanceServers.forEach { (sourceId, entry) ->
                entry.ownerService = null
                if (servers[sourceId] === entry) {
                    servers.remove(sourceId)
                }
            }
            instanceServers.clear()
            waitersToFail = pendingStarts.values.toList()
            pendingStarts.clear()
            startingSources.clear()
        }
        toStop.forEach { runCatching { it.stop() } }
        waitersToFail.forEach {
            it.cancelled = true
            it.waiter.complete(null)
        }
        updatePublishedState()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        logcat(LogPriority.WARN) { "HttpServerService hit foreground-service timeout (fgsType=$fgsType); stopping servers" }
        stopAllServers()
        stopForegroundIfNeeded()
        stopSelf(startId)
    }

    override fun onDestroy() {
        serviceScope.cancel()
        val toStop: List<HttpServer>
        synchronized(lock) {
            toStop = instanceServers.values.map { it.server }
            // Only remove entries owned by this service instance so a newer start is untouched.
            instanceServers.forEach { (sourceId, entry) ->
                entry.ownerService = null
                if (servers[sourceId] === entry) {
                    servers.remove(sourceId)
                }
            }
            instanceServers.clear()
        }
        toStop.forEach { runCatching { it.stop() } }
        updatePublishedState()
        isInForeground = false
        super.onDestroy()
    }

    data class Lease(
        val sourceId: Long,
        val port: Int,
        internal val token: Long,
    )

    private class ServerEntry(
        val server: HttpServer,
        val leases: MutableSet<Long>,
        @Volatile var ownerService: HttpServerService? = null,
    )

    private class PendingStart(
        val requestId: Long,
        val sourceId: Long,
        val token: Long,
        val waiter: CompletableDeferred<Int?>,
        @Volatile var cancelled: Boolean = false,
    )

    companion object {
        private const val NAME = "HttpServerService"
        private const val START_TIMEOUT_MS = 10_000L
        private val ACTION_USER_STOP = "${BuildConfig.APPLICATION_ID}.$NAME.ACTION_STOP"
        private val ACTION_STOP_IF_EMPTY = "${BuildConfig.APPLICATION_ID}.$NAME.ACTION_STOP_IF_EMPTY"
        const val EXTRA_SOURCE_ID = "$NAME.EXTRA.SOURCE.ID"
        const val EXTRA_REQUEST_ID = "$NAME.EXTRA.REQUEST.ID"

        private val lock = Any()
        private val nextRequestId = AtomicLong(0L)
        private val nextLeaseToken = AtomicLong(0L)
        private val servers = HashMap<Long, ServerEntry>()
        private val pendingStarts = HashMap<Long, PendingStart>()
        private val startingSources = HashMap<Long, MutableList<PendingStart>>()

        private val _isRunning = MutableStateFlow(false)
        val isRunning = _isRunning.asStateFlow()

        @Volatile
        var port: Int = 0

        private fun updatePublishedState() {
            val activePort: Int
            val running: Boolean
            synchronized(lock) {
                running = servers.isNotEmpty()
                activePort = servers.values.lastOrNull()?.server?.listeningPort ?: 0
            }
            port = activePort
            _isRunning.value = running
        }

        suspend fun acquire(
            context: Context,
            sourceId: Long,
        ): Lease? {
            val token = nextLeaseToken.incrementAndGet()
            val requestId = nextRequestId.incrementAndGet()
            val waiter = CompletableDeferred<Int?>()

            // Fast path: reuse an already-running server for this source without restarting the service.
            synchronized(lock) {
                val existing = servers[sourceId]
                if (existing != null && existing.server.isRunning() && existing.server.listeningPort > 1) {
                    existing.leases.add(token)
                    return Lease(sourceId = sourceId, port = existing.server.listeningPort, token = token)
                }
                pendingStarts[requestId] = PendingStart(
                    requestId = requestId,
                    sourceId = sourceId,
                    token = token,
                    waiter = waiter,
                )
            }

            val intent = Intent(context.applicationContext, HttpServerService::class.java).apply {
                putExtra(EXTRA_SOURCE_ID, sourceId)
                putExtra(EXTRA_REQUEST_ID, requestId)
            }

            return try {
                ContextCompat.startForegroundService(context.applicationContext, intent)
                val boundPort = withTimeoutOrNull(START_TIMEOUT_MS) { waiter.await() }
                if (boundPort == null || boundPort <= 1) {
                    cancelAndCleanup(context, requestId, sourceId, token)
                    null
                } else {
                    Lease(sourceId = sourceId, port = boundPort, token = token)
                }
            } catch (e: CancellationException) {
                cancelAndCleanup(context, requestId, sourceId, token)
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Could not start HttpServerService" }
                cancelAndCleanup(context, requestId, sourceId, token)
                null
            }
        }

        private fun cancelAndCleanup(context: Context, requestId: Long, sourceId: Long, token: Long) {
            var serverToStop: HttpServer? = null
            var shouldSendStop = false
            synchronized(lock) {
                pendingStarts.remove(requestId)?.let { it.cancelled = true }
                startingSources[sourceId]?.forEach {
                    if (it.requestId == requestId) it.cancelled = true
                }
                val entry = servers[sourceId]
                if (entry != null) {
                    entry.leases.remove(token)
                    if (entry.leases.isEmpty()) {
                        servers.remove(sourceId)
                        entry.ownerService?.instanceServers?.remove(sourceId, entry)
                        serverToStop = entry.server
                    }
                }
                shouldSendStop = servers.isEmpty() && pendingStarts.isEmpty()
            }
            serverToStop?.let { runCatching { it.stop() } }
            updatePublishedState()
            if (shouldSendStop) {
                sendStopIfEmpty(context)
            }
        }

        fun release(context: Context, lease: Lease?) {
            if (lease == null) return
            var serverToStop: HttpServer? = null
            var shouldSendStop = false
            synchronized(lock) {
                val entry = servers[lease.sourceId]
                if (entry != null) {
                    entry.leases.remove(lease.token)
                    if (entry.leases.isEmpty()) {
                        servers.remove(lease.sourceId)
                        entry.ownerService?.instanceServers?.remove(lease.sourceId, entry)
                        serverToStop = entry.server
                    }
                }
                shouldSendStop = servers.isEmpty() && pendingStarts.isEmpty()
            }
            serverToStop?.let { runCatching { it.stop() } }
            updatePublishedState()
            if (shouldSendStop) {
                sendStopIfEmpty(context)
            }
        }

        private fun sendStopIfEmpty(context: Context) {
            val stopIntent = Intent(context.applicationContext, HttpServerService::class.java).apply {
                action = ACTION_STOP_IF_EMPTY
            }
            runCatching { context.applicationContext.startService(stopIntent) }
        }
    }
}
