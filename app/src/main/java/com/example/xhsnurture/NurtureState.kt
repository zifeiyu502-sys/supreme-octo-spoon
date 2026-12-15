package com.example.xhsnurture

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class RuntimeSnapshot(
    val isRunning: Boolean = false,
    val statusTitle: String = "XHS养号 · 待机中",
    val currentAction: String = "点击“开始运行”并打开小红书发现页",
    val browsedCount: Int = 0,
    val targetCount: Int = 30,
    val likedCount: Int = 0,
    val collectedCount: Int = 0,
    val followedCount: Int = 0,
    val commentedCount: Int = 0
)

object NurtureState {
    private val _snapshot = MutableStateFlow(RuntimeSnapshot())
    val snapshot: StateFlow<RuntimeSnapshot> = _snapshot.asStateFlow()

    fun setRunning(running: Boolean, targetCount: Int) {
        _snapshot.update {
            it.copy(
                isRunning = running,
                targetCount = targetCount,
                statusTitle = if (running) "XHS养号 · 运行中" else "XHS养号 · 已暂停",
                currentAction = if (running) "正在检测小红书页面状态..." else "任务已暂停"
            )
        }
    }

    fun updateAction(action: String, title: String? = null) {
        _snapshot.update {
            it.copy(
                statusTitle = title ?: it.statusTitle,
                currentAction = action
            )
        }
    }

    fun recordBrowse(targetCount: Int) {
        _snapshot.update {
            it.copy(
                browsedCount = it.browsedCount + 1,
                targetCount = targetCount
            )
        }
    }

    fun recordLike() {
        _snapshot.update { it.copy(likedCount = it.likedCount + 1) }
    }

    fun recordCollect() {
        _snapshot.update { it.copy(collectedCount = it.collectedCount + 1) }
    }

    fun recordFollow() {
        _snapshot.update { it.copy(followedCount = it.followedCount + 1) }
    }

    fun recordComment() {
        _snapshot.update { it.copy(commentedCount = it.commentedCount + 1) }
    }

    fun reset(targetCount: Int) {
        _snapshot.value = RuntimeSnapshot(
            isRunning = false,
            statusTitle = "XHS养号 · 已重置",
            currentAction = "计数已清零，点击开始运行",
            targetCount = targetCount
        )
    }
}
