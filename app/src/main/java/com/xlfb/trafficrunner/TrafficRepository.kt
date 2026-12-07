package com.xlfb.trafficrunner

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class RunStatus {
    IDLE,
    RUNNING,
    PAUSED_NON_CELLULAR,
    PAUSED_NO_NETWORK,
    COMPLETED,
    ERROR
}

data class TrafficConfig(
    val url: String = DEFAULT_TEST_URL,
    val limitBytes: Long = 5L * 1024 * 1024 * 1024, // 默认 5 GB
    val threadCount: Int = 2,
    val speedLimitMBps: Int = 5, // 0 表示不限速
    val cellularOnly: Boolean = true
) {
    companion object {
        const val DEFAULT_TEST_URL = "https://speed.cloudflare.com/__down?bytes=104857600"
    }
}

data class TrafficState(
    val status: RunStatus = RunStatus.IDLE,
    val consumedBytes: Long = 0L,
    val currentSpeedBps: Long = 0L,
    val elapsedSeconds: Long = 0L,
    val networkTypeLabel: String = "检测中...",
    val lastError: String? = null,
    val config: TrafficConfig = TrafficConfig()
)

object TrafficRepository {
    private val _state = MutableStateFlow(TrafficState())
    val state: StateFlow<TrafficState> = _state.asStateFlow()

    fun updateState(transform: (TrafficState) -> TrafficState) {
        _state.update(transform)
    }

    fun updateConfig(config: TrafficConfig) {
        _state.update { it.copy(config = config) }
    }

    fun resetStats() {
        _state.update {
            it.copy(
                consumedBytes = 0L,
                currentSpeedBps = 0L,
                elapsedSeconds = 0L,
                lastError = null,
                status = if (it.status == RunStatus.COMPLETED || it.status == RunStatus.ERROR) {
                    RunStatus.IDLE
                } else {
                    it.status
                }
            )
        }
    }
}
