package com.xlfb.trafficrunner

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.xlfb.trafficrunner.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        startTrafficService()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        initViews()
        detectInitialNetwork()
        observeState()
    }

    private fun initViews() {
        val initialConfig = TrafficRepository.state.value.config
        binding.etTargetUrl.setText(initialConfig.url)
        binding.switchCellularOnly.isChecked = initialConfig.cellularOnly
        binding.sliderThreads.value = initialConfig.threadCount.toFloat()
        binding.tvThreadCount.text = "${initialConfig.threadCount} 线程"
        binding.sliderSpeedLimit.value = initialConfig.speedLimitMBps.toFloat()
        binding.tvSpeedLimit.text = formatSpeedLimitLabel(initialConfig.speedLimitMBps)

        binding.switchCellularOnly.setOnCheckedChangeListener { _, isChecked ->
            applyConfigChange { it.copy(cellularOnly = isChecked) }
        }

        binding.chipGroupLimit.setOnCheckedStateChangeListener { _, checkedIds ->
            val limitBytes = when (checkedIds.firstOrNull()) {
                R.id.chip1GB -> 1L * 1024 * 1024 * 1024
                R.id.chip5GB -> 5L * 1024 * 1024 * 1024
                R.id.chip10GB -> 10L * 1024 * 1024 * 1024
                R.id.chip50GB -> 50L * 1024 * 1024 * 1024
                R.id.chipUnlimited -> 0L
                else -> 5L * 1024 * 1024 * 1024
            }
            applyConfigChange { it.copy(limitBytes = limitBytes) }
        }

        binding.sliderThreads.addOnChangeListener { _, value, fromUser ->
            val threads = value.toInt()
            binding.tvThreadCount.text = "$threads 线程"
            if (fromUser) {
                applyConfigChange { it.copy(threadCount = threads) }
            }
        }

        binding.sliderSpeedLimit.addOnChangeListener { _, value, fromUser ->
            val speed = value.toInt()
            binding.tvSpeedLimit.text = formatSpeedLimitLabel(speed)
            if (fromUser) {
                applyConfigChange { it.copy(speedLimitMBps = speed) }
            }
        }

        binding.btnToggle.setOnClickListener {
            val state = TrafficRepository.state.value
            val isRunning = state.status == RunStatus.RUNNING ||
                state.status == RunStatus.PAUSED_NON_CELLULAR ||
                state.status == RunStatus.PAUSED_NO_NETWORK
            if (isRunning) {
                stopTrafficService()
            } else {
                val urlText = binding.etTargetUrl.text?.toString()?.trim().orEmpty()
                if (!urlText.startsWith("http://") && !urlText.startsWith("https://")) {
                    Toast.makeText(this, "请输入有效的 http/https 测速 URL", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                TrafficRepository.updateConfig(
                    TrafficRepository.state.value.config.copy(url = urlText)
                )
                requestNotificationAndStart()
            }
        }

        binding.btnReset.setOnClickListener {
            val state = TrafficRepository.state.value
            val isRunning = state.status == RunStatus.RUNNING ||
                state.status == RunStatus.PAUSED_NON_CELLULAR ||
                state.status == RunStatus.PAUSED_NO_NETWORK
            if (isRunning) {
                startService(Intent(this, TrafficService::class.java).apply {
                    action = TrafficService.ACTION_RESET
                })
            } else {
                TrafficRepository.resetStats()
            }
        }
    }

    private fun applyConfigChange(transform: (TrafficConfig) -> TrafficConfig) {
        val updated = transform(TrafficRepository.state.value.config)
        TrafficRepository.updateConfig(updated)
        val status = TrafficRepository.state.value.status
        if (status == RunStatus.RUNNING ||
            status == RunStatus.PAUSED_NON_CELLULAR ||
            status == RunStatus.PAUSED_NO_NETWORK
        ) {
            startService(Intent(this, TrafficService::class.java).apply {
                action = TrafficService.ACTION_REFRESH_CONFIG
            })
        }
    }

    private fun requestNotificationAndStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        startTrafficService()
    }

    private fun startTrafficService() {
        val intent = Intent(this, TrafficService::class.java).apply {
            action = TrafficService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopTrafficService() {
        val intent = Intent(this, TrafficService::class.java).apply {
            action = TrafficService.ACTION_STOP
        }
        startService(intent)
    }

    private fun detectInitialNetwork() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val label = when {
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true -> "无网络连接"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动数据 (4G/5G)"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            else -> "其他网络"
        }
        TrafficRepository.updateState { it.copy(networkTypeLabel = label) }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                TrafficRepository.state.collect { state ->
                    renderState(state)
                }
            }
        }
    }

    private fun renderState(state: TrafficState) {
        binding.tvNetworkBadge.text = state.networkTypeLabel
        binding.tvConsumedBytes.text = FormatUtils.formatBytes(state.consumedBytes)
        binding.tvSpeed.text = FormatUtils.formatSpeed(state.currentSpeedBps)
        binding.tvDuration.text = FormatUtils.formatDuration(state.elapsedSeconds)

        val limit = state.config.limitBytes
        if (limit > 0) {
            binding.tvTargetLimit.text = "目标上限：${FormatUtils.formatBytes(limit)}"
            val progress = ((state.consumedBytes.toDouble() / limit.toDouble()) * 1000)
                .toInt()
                .coerceIn(0, 1000)
            binding.progressTraffic.progress = progress
        } else {
            binding.tvTargetLimit.text = "目标上限：不限制"
            binding.progressTraffic.progress = 0
        }

        val (statusText, statusColorRes, isActiveTask) = when (state.status) {
            RunStatus.IDLE -> Triple("状态：已停止", R.color.status_idle, false)
            RunStatus.RUNNING -> Triple("状态：正在跑流量", R.color.status_running, true)
            RunStatus.PAUSED_NON_CELLULAR -> Triple("状态：已暂停（当前非移动网络）", R.color.status_paused, true)
            RunStatus.PAUSED_NO_NETWORK -> Triple("状态：已暂停（无网络连接）", R.color.status_paused, true)
            RunStatus.COMPLETED -> Triple("状态：已达到目标流量", R.color.status_running, false)
            RunStatus.ERROR -> Triple("状态：发生异常", R.color.status_error, false)
        }
        binding.tvRunStatus.text = statusText
        binding.tvRunStatus.setTextColor(ContextCompat.getColor(this, statusColorRes))
        binding.btnToggle.text = if (isActiveTask) "停止运行" else "开始跑流量"

        if (state.lastError.isNullOrBlank()) {
            binding.tvError.visibility = View.GONE
        } else {
            binding.tvError.visibility = View.VISIBLE
            binding.tvError.text = "提示：${state.lastError}"
        }
    }

    private fun formatSpeedLimitLabel(speedMBps: Int): String {
        return if (speedMBps <= 0) "不限速" else "$speedMBps MB/s"
    }
}
