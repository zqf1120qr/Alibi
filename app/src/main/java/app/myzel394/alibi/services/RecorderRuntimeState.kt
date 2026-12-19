package app.myzel394.alibi.services

import app.myzel394.alibi.enums.RecorderState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 进程级录制运行状态快照，供 Quick Settings 磁贴、App Shortcuts 与通知栏按钮快速判断当前状态。
 */
object RecorderRuntimeState {
    enum class ActiveKind { NONE, AUDIO, VIDEO }

    data class Snapshot(
        val kind: ActiveKind = ActiveKind.NONE,
        val state: RecorderState = RecorderState.IDLE,
        val bookmarkCount: Int = 0,
    )

    private val _snapshot = MutableStateFlow(Snapshot())
    val snapshot: StateFlow<Snapshot> = _snapshot.asStateFlow()

    fun update(kind: ActiveKind, state: RecorderState, bookmarkCount: Int = 0) {
        _snapshot.value = Snapshot(kind = kind, state = state, bookmarkCount = bookmarkCount)
    }

    fun clearIfMatches(kind: ActiveKind) {
        if (_snapshot.value.kind == kind) {
            _snapshot.value = Snapshot()
        }
    }

    val isActivelyRecording: Boolean
        get() = _snapshot.value.kind != ActiveKind.NONE &&
            (_snapshot.value.state == RecorderState.RECORDING || _snapshot.value.state == RecorderState.PAUSED)
}
