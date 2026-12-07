package com.xlfb.trafficrunner

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicLong

class TrafficService : Service() {

    companion object {
        const val ACTION_START = "com.xlfb.trafficrunner.START"
        const val ACTION_STOP = "com.xlfb.trafficrunner.STOP"
        const val ACTION_RESET = "com.xlfb.trafficrunner.RESET"
        const val ACTION_REFRESH_CONFIG = "com.xlfb.trafficrunner.REFRESH_CONFIG"

        private const val CHANNEL_ID = "traffic_runner_channel"
        private const val NOTIFICATION_ID = 1001
        private const val BUFFER_SIZE = 32 * 1024
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var workerJobs: List<Job> = emptyList()
    private var tickerJob: Job? = null

    private var isUserRunning = false
    private val totalBytes = AtomicLong(0L)
    private val secondWindowBytes = AtomicLong(0L)
    private val rateLimiterBytes = AtomicLong(0L)
    @Volatile
    private var rateWindowStartMs = System.currentTimeMillis()

    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var connectivityManager: ConnectivityManager
    private lateinit var notificationManager: NotificationManager

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            evaluateNetworkAndSyncWorkers()
        }

        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities
        ) {
            evaluateNetworkAndSyncWorkers()
        }

        override fun onLost(network: Network) {
            evaluateNetworkAndSyncWorkers()
        }
    }

    override fun onCreate() {
        super.onCreate()
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
        totalBytes.set(TrafficRepository.state.value.consumedBytes)
        connectivityManager.registerDefaultNetworkCallback(networkCallback)
        evaluateNetworkAndSyncWorkers()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startTrafficTask()
            ACTION_STOP -> stopTrafficTask()
            ACTION_RESET -> {
                totalBytes.set(0L)
                secondWindowBytes.set(0L)
                TrafficRepository.resetStats()
                if (isUserRunning) {
                    updateNotification()
                }
            }
            ACTION_REFRESH_CONFIG -> {
                if (isUserRunning) {
                    restartWorkersIfEligible()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startTrafficTask() {
        if (isUserRunning) return
        val currentState = TrafficRepository.state.value
        val limit = currentState.config.limitBytes
        if (limit > 0 && totalBytes.get() >= limit) {
            totalBytes.set(0L)
            TrafficRepository.resetStats()
        }
        isUserRunning = true
        acquireWakeLock()
        startForeground(NOTIFICATION_ID, buildNotification("准备启动..."))
        startTicker()
        evaluateNetworkAndSyncWorkers()
    }

    private fun stopTrafficTask() {
        isUserRunning = false
        stopWorkers()
        tickerJob?.cancel()
        tickerJob = null
        releaseWakeLock()
        TrafficRepository.updateState {
            it.copy(
                status = RunStatus.IDLE,
                currentSpeedBps = 0L
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun evaluateNetworkAndSyncWorkers() {
        val activeNetwork = connectivityManager.activeNetwork
        val caps = activeNetwork?.let { connectivityManager.getNetworkCapabilities(it) }

        val hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val isCellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        val isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true

        val networkLabel = when {
            !hasInternet -> "无网络连接"
            isCellular -> "移动数据 (4G/5G)"
            isWifi -> "Wi-Fi"
            else -> "其他网络"
        }

        TrafficRepository.updateState { it.copy(networkTypeLabel = networkLabel) }

        if (!isUserRunning) return

        val config = TrafficRepository.state.value.config
        when {
            !hasInternet -> {
                stopWorkers()
                TrafficRepository.updateState {
                    it.copy(status = RunStatus.PAUSED_NO_NETWORK, currentSpeedBps = 0L)
                }
                updateNotification()
            }
            config.cellularOnly && !isCellular -> {
                stopWorkers()
                TrafficRepository.updateState {
                    it.copy(status = RunStatus.PAUSED_NON_CELLULAR, currentSpeedBps = 0L)
                }
                updateNotification()
            }
            else -> {
                if (workerJobs.isEmpty() || workerJobs.all { !it.isActive }) {
                    TrafficRepository.updateState {
                        it.copy(status = RunStatus.RUNNING, lastError = null)
                    }
                    startWorkers(activeNetwork)
                }
            }
        }
    }

    private fun restartWorkersIfEligible() {
        stopWorkers()
        evaluateNetworkAndSyncWorkers()
    }

    private fun startWorkers(network: Network?) {
        stopWorkers()
        val config = TrafficRepository.state.value.config
        val threads = config.threadCount.coerceIn(1, 8)
        workerJobs = (1..threads).map { workerId ->
            serviceScope.launch {
                runDownloadLoop(workerId, network)
            }
        }
    }

    private fun stopWorkers() {
        workerJobs.forEach { it.cancel() }
        workerJobs = emptyList()
    }

    private suspend fun runDownloadLoop(workerId: Int, network: Network?) {
        val buffer = ByteArray(BUFFER_SIZE)
        var consecutiveErrors = 0

        while (serviceScope.isActive && isUserRunning) {
            val state = TrafficRepository.state.value
            val config = state.config
            if (config.limitBytes > 0 && totalBytes.get() >= config.limitBytes) {
                onLimitReached()
                break
            }

            var connection: HttpURLConnection? = null
            var input: InputStream? = null
            try {
                val url = URL(config.url)
                connection = if (network != null) {
                    network.openConnection(url) as HttpURLConnection
                } else {
                    url.openConnection() as HttpURLConnection
                }
                connection.connectTimeout = 10_000
                connection.readTimeout = 15_000
                connection.useCaches = false
                connection.setRequestProperty("Cache-Control", "no-cache")
                connection.setRequestProperty("User-Agent", "TrafficRunner/1.0")

                val code = connection.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code")
                }

                input = connection.inputStream
                consecutiveErrors = 0

                while (serviceScope.isActive && isUserRunning) {
                    val currentConfig = TrafficRepository.state.value.config
                    if (currentConfig.limitBytes > 0 && totalBytes.get() >= currentConfig.limitBytes) {
                        onLimitReached()
                        return
                    }

                    throttleIfNeeded(currentConfig.speedLimitMBps)

                    val read = input.read(buffer)
                    if (read == -1) break

                    val newTotal = totalBytes.addAndGet(read.toLong())
                    secondWindowBytes.addAndGet(read.toLong())
                    rateLimiterBytes.addAndGet(read.toLong())

                    if (currentConfig.limitBytes > 0 && newTotal >= currentConfig.limitBytes) {
                        onLimitReached()
                        return
                    }
                }
            } catch (e: Exception) {
                if (!serviceScope.isActive || !isUserRunning) break
                consecutiveErrors++
                val msg = e.message ?: "网络请求异常"
                if (consecutiveErrors >= 5) {
                    TrafficRepository.updateState {
                        it.copy(lastError = "线程#$workerId: $msg")
                    }
                }
                delay(minOf(consecutiveErrors * 1000L, 5000L))
            } finally {
                try { input?.close() } catch (_: Exception) {}
                try { connection?.disconnect() } catch (_: Exception) {}
            }
        }
    }

    private suspend fun throttleIfNeeded(speedLimitMBps: Int) {
        if (speedLimitMBps <= 0) return
        val maxBytesPerSecond = speedLimitMBps.toLong() * 1024L * 1024L
        val now = System.currentTimeMillis()
        val elapsed = now - rateWindowStartMs
        if (elapsed >= 1000L) {
            rateWindowStartMs = now
            rateLimiterBytes.set(0L)
            return
        }
        if (rateLimiterBytes.get() >= maxBytesPerSecond) {
            val sleepMs = (1000L - elapsed).coerceIn(20L, 1000L)
            delay(sleepMs)
        }
    }

    private fun onLimitReached() {
        if (!isUserRunning) return
        isUserRunning = false
        stopWorkers()
        tickerJob?.cancel()
        tickerJob = null
        releaseWakeLock()
        TrafficRepository.updateState {
            it.copy(
                status = RunStatus.COMPLETED,
                consumedBytes = totalBytes.get(),
                currentSpeedBps = 0L
            )
        }
        notificationManager.notify(
            NOTIFICATION_ID,
            buildNotification("已完成目标流量：${FormatUtils.formatBytes(totalBytes.get())}")
        )
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = serviceScope.launch {
            while (isActive && isUserRunning) {
                delay(1000L)
                val speed = secondWindowBytes.getAndSet(0L)
                val consumed = totalBytes.get()
                TrafficRepository.updateState { state ->
                    val addSec = if (state.status == RunStatus.RUNNING) 1L else 0L
                    state.copy(
                        consumedBytes = consumed,
                        currentSpeedBps = speed,
                        elapsedSeconds = state.elapsedSeconds + addSec
                    )
                }
                updateNotification()
            }
        }
    }

    private fun updateNotification() {
        val state = TrafficRepository.state.value
        val text = when (state.status) {
            RunStatus.RUNNING -> {
                val limitText = if (state.config.limitBytes > 0) {
                    " / ${FormatUtils.formatBytes(state.config.limitBytes)}"
                } else ""
                "已用 ${FormatUtils.formatBytes(state.consumedBytes)}$limitText · ${FormatUtils.formatSpeed(state.currentSpeedBps)}"
            }
            RunStatus.PAUSED_NON_CELLULAR -> "已暂停：当前非移动网络 (${state.networkTypeLabel})"
            RunStatus.PAUSED_NO_NETWORK -> "已暂停：等待网络连接"
            RunStatus.COMPLETED -> "已完成目标流量 ${FormatUtils.formatBytes(state.consumedBytes)}"
            else -> "已就绪"
        }
        notificationManager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(contentText: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, TrafficService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_traffic)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setContentIntent(openAppIntent)
            .setOngoing(isUserRunning)
            .setOnlyAlertOnce(true)
            .addAction(0, "停止", stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "流量运行状态",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "显示后台流量消耗进度与实时速率"
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TrafficRunner::WakeLock")
        }
        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire(6 * 60 * 60 * 1000L) // 最长 6 小时保护
        }
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) {
            wakeLock?.release()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            connectivityManager.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {}
        releaseWakeLock()
        serviceScope.cancel()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
