package com.tarkovdrops.auto.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class ServiceMode {
    IDLE,
    CHECKING,
    WAITING_FOR_DROPS,
    WATCHING
}

data class DropsStatus(
    val mode: ServiceMode = ServiceMode.IDLE,
    val currentChannel: String = "-",
    val playerState: String = "대기 중",
    val perfStatsText: String = "-",
    val dropProgressText: String = "진행 중인 드롭스 없음",
    val readyToClaimCount: Int = 0,
    val readyDropNames: List<String> = emptyList(),
    val claimedDropNames: List<String> = emptyList(),
    val inProgressDropNames: List<String> = emptyList(),
    val completedDropCount: Int = 0,
    val totalDropCount: Int = 0,
    val remainingDropCount: Int = 0,
    val allDropsCompleted: Boolean = false,
    val needsLogin: Boolean = false,
    val manualBusy: Boolean = false,
    val logs: List<String> = emptyList()
) {
    val isRunning: Boolean
        get() = mode != ServiceMode.IDLE
}

object DropsStateRepository {
    private const val MAX_LOGS = 50
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.KOREA)

    private val _state = MutableStateFlow(DropsStatus())
    val state: StateFlow<DropsStatus> = _state.asStateFlow()

    fun update(transform: (DropsStatus) -> DropsStatus) {
        _state.update(transform)
    }

    fun log(message: String) {
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        val entry = "[$ts] $message"
        _state.update { current ->
            val updated = (current.logs + entry).takeLast(MAX_LOGS)
            current.copy(logs = updated)
        }
    }

    fun clearLogs() {
        _state.update { it.copy(logs = emptyList()) }
    }
}
