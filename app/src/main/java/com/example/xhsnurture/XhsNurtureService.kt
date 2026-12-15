package com.example.xhsnurture

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.random.Random

class XhsNurtureService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var workerJob: Job? = null
    private val aiClient = AiCommentClient()

    private enum class ScreenState {
        UNKNOWN,
        POPUP_DIALOG,
        DISCOVER_FEED,
        NOTE_DETAIL
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        startAutomationLoop()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 状态由后台协程式状态机主动轮询识别，避免高频事件重入
    }

    override fun onInterrupt() {
        val config = NurtureConfig.load(this)
        NurtureState.setRunning(false, config.maxNotes)
    }

    override fun onDestroy() {
        workerJob?.cancel()
        serviceScope.cancel()
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    private fun startAutomationLoop() {
        workerJob?.cancel()
        workerJob = serviceScope.launch {
            while (isActive) {
                val snap = NurtureState.snapshot.value
                if (!snap.isRunning) {
                    delay(800L)
                    continue
                }

                val config = NurtureConfig.load(this@XhsNurtureService)
                if (snap.browsedCount >= config.maxNotes) {
                    NurtureState.setRunning(false, config.maxNotes)
                    NurtureState.updateAction(
                        action = "已完成本轮 ${config.maxNotes} 篇笔记养号目标",
                        title = "XHS养号 · 已完成"
                    )
                    delay(1000L)
                    continue
                }

                val root: AccessibilityNodeInfo? = rootInActiveWindow
                if (root == null || root.packageName?.toString() != XHS_PACKAGE) {
                    NurtureState.updateAction("请切换到小红书 App 界面...")
                    delay(1500L)
                    continue
                }

                when (detectScreenState(root)) {
                    ScreenState.POPUP_DIALOG -> {
                        NurtureState.updateAction("检测到弹窗，尝试关闭...")
                        dismissPopupIfNeeded(root)
                        delay(randomDelay(1000L, 1800L))
                    }

                    ScreenState.DISCOVER_FEED -> {
                        handleDiscoverFeed(root, config)
                    }

                    ScreenState.NOTE_DETAIL -> {
                        handleNoteDetail(root, config)
                    }

                    ScreenState.UNKNOWN -> {
                        NurtureState.updateAction("正在识别当前页面...")
                        delay(1200L)
                    }
                }
            }
        }
    }

    private fun detectScreenState(root: AccessibilityNodeInfo): ScreenState {
        // 1. 优先识别常见阻断弹窗（青少年模式/升级提醒/位置权限等）
        val dismissNode = findFirstNodeByTexts(root, listOf("我知道了", "以后再说", "暂不升级", "关闭", "跳过"))
        val hasPopupKeyword = findFirstNodeByTexts(root, listOf("青少年模式", "发现新版本", "开启通知")) != null
        if (dismissNode != null && hasPopupKeyword) {
            return ScreenState.POPUP_DIALOG
        }

        // 2. 识别笔记详情页（通常包含返回按钮 + 点赞/收藏/评论区特征）
        val hasCommentInput = findFirstNodeByTexts(root, listOf("说点什么", "爱评论的人运气都不差")) != null
        val hasBackBtn = findFirstNodeByDesc(root, listOf("返回")) != null
        if (hasCommentInput && hasBackBtn) {
            return ScreenState.NOTE_DETAIL
        }

        // 3. 识别首页/发现页双列信息流
        val hasDiscoverTab = findFirstNodeByTexts(root, listOf("发现", "推荐")) != null
        if (hasDiscoverTab) {
            return ScreenState.DISCOVER_FEED
        }

        return ScreenState.UNKNOWN
    }

    private suspend fun handleDiscoverFeed(root: AccessibilityNodeInfo, config: NurtureConfig) {
        NurtureState.updateAction("正在发现页浏览，随机筛选笔记...")
        delay(randomDelay(1200L, 2500L))

        val keywords = config.keywordList()
        val candidates = collectFeedCardCandidates(root, keywords)

        if (candidates.isNotEmpty()) {
            val targetNode = candidates[Random.nextInt(candidates.size)]
            val titlePreview = extractNodeText(targetNode).take(14).ifBlank { "推荐笔记" }
            NurtureState.updateAction("点击进入笔记：$titlePreview")
            clickNodeOrBounds(targetNode)
            delay(randomDelay(2000L, 3200L))
        } else {
            NurtureState.updateAction("向下滑动刷新发现页内容...")
            performHumanSwipeUp()
            delay(randomDelay(1800L, 3000L))
        }
    }

    private suspend fun handleNoteDetail(root: AccessibilityNodeInfo, config: NurtureConfig) {
        NurtureState.recordBrowse(config.maxNotes)
        val baseMillis = config.dwellSeconds * 1000L
        val actualDwell = (baseMillis * Random.nextDouble(0.8, 1.35)).toLong().coerceAtLeast(3000L)
        NurtureState.updateAction("阅读笔记中，预计停留 ${actualDwell / 1000} 秒...")

        // 模拟阅读期间的自然滑动（看图或翻看评论）
        val halfDwell = actualDwell / 2
        delay(halfDwell)
        if (Random.nextBoolean()) {
            performHumanSwipeUp()
        }
        delay(actualDwell - halfDwell)

        val latestRoot = rootInActiveWindow ?: root

        // 1. 概率点赞
        if (shouldTrigger(config.likeProbability)) {
            val likeNode = findFirstNodeByDesc(latestRoot, listOf("点赞", "喜欢"))
            if (likeNode != null) {
                NurtureState.updateAction("执行拟人点赞...")
                if (clickNodeOrBounds(likeNode)) {
                    NurtureState.recordLike()
                    delay(randomDelay(800L, 1500L))
                }
            }
        }

        // 2. 概率收藏
        if (shouldTrigger(config.collectProbability)) {
            val collectNode = findFirstNodeByDesc(latestRoot, listOf("收藏"))
            if (collectNode != null) {
                NurtureState.updateAction("执行拟人收藏...")
                if (clickNodeOrBounds(collectNode)) {
                    NurtureState.recordCollect()
                    delay(randomDelay(800L, 1500L))
                }
            }
        }

        // 3. 概率关注
        if (shouldTrigger(config.followProbability)) {
            val followNode = findExactTextNode(latestRoot, "关注")
            if (followNode != null) {
                NurtureState.updateAction("执行关注作者...")
                if (clickNodeOrBounds(followNode)) {
                    NurtureState.recordFollow()
                    delay(randomDelay(900L, 1600L))
                }
            }
        }

        // 4. 概率 AI 评论
        if (shouldTrigger(config.commentProbability)) {
            performAiComment(latestRoot, config)
        }

        // 5. 返回发现页并滑动一段距离
        NurtureState.updateAction("互动完成，返回发现页...")
        performGlobalAction(GLOBAL_ACTION_BACK)
        delay(randomDelay(1400L, 2400L))
        performHumanSwipeUp()
        delay(randomDelay(1200L, 2200L))
    }

    private suspend fun performAiComment(root: AccessibilityNodeInfo, config: NurtureConfig) {
        val commentTrigger = findFirstNodeByTexts(root, listOf("说点什么", "爱评论的人运气都不差")) ?: return
        NurtureState.updateAction("正在提取笔记语境并生成 AI 评论...")

        val noteContext = extractAllVisibleText(root)
        val generatedText = aiClient.generateComment(noteContext, config)

        if (!clickNodeOrBounds(commentTrigger)) return
        delay(randomDelay(1200L, 1900L))

        val inputRoot = rootInActiveWindow ?: return
        val editTextNode = findFirstEditableNode(inputRoot) ?: return

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, generatedText)
        }
        val textSet = editTextNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!textSet) return

        delay(randomDelay(900L, 1500L))

        val sendRoot = rootInActiveWindow ?: return
        val sendBtn = findExactTextNode(sendRoot, "发送")
        if (sendBtn != null && clickNodeOrBounds(sendBtn)) {
            NurtureState.recordComment()
            NurtureState.updateAction("已发送 AI 评论：$generatedText")
            delay(randomDelay(1200L, 2000L))
        }
    }

    private fun dismissPopupIfNeeded(root: AccessibilityNodeInfo) {
        val btn = findFirstNodeByTexts(root, listOf("我知道了", "以后再说", "暂不升级", "关闭", "跳过"))
        if (btn != null) {
            clickNodeOrBounds(btn)
        }
    }

    // ==================== 空安全节点遍历工具方法 ====================

    private fun collectFeedCardCandidates(
        root: AccessibilityNodeInfo,
        keywords: List<String>
    ): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        val screenHeight = resources.displayMetrics.heightPixels

        traverseNodes(root) { node ->
            val rect = Rect()
            node.getBoundsInScreen(rect)
            // 位于屏幕中部可点击区域的卡片
            val inMiddleArea = rect.top > (screenHeight * 0.16).toInt() &&
                rect.bottom < (screenHeight * 0.86).toInt() &&
                rect.width() > 200 &&
                rect.height() > 180

            if (inMiddleArea && (node.isClickable || node.parent?.isClickable == true)) {
                val text = extractNodeText(node)
                if (keywords.isEmpty() || keywords.any { kw -> text.contains(kw, ignoreCase = true) }) {
                    result.add(node)
                }
            }
        }
        return result
    }

    private fun findFirstNodeByTexts(
        root: AccessibilityNodeInfo?,
        targets: List<String>
    ): AccessibilityNodeInfo? {
        if (root == null) return null
        var matched: AccessibilityNodeInfo? = null
        traverseNodes(root) { node ->
            if (matched != null) return@traverseNodes
            val text = node.text?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            if (targets.any { t -> text.contains(t, ignoreCase = true) || desc.contains(t, ignoreCase = true) }) {
                matched = node
            }
        }
        return matched
    }

    private fun findExactTextNode(
        root: AccessibilityNodeInfo?,
        exactText: String
    ): AccessibilityNodeInfo? {
        if (root == null) return null
        var matched: AccessibilityNodeInfo? = null
        traverseNodes(root) { node ->
            if (matched != null) return@traverseNodes
            val text = node.text?.toString()?.trim().orEmpty()
            if (text == exactText) {
                matched = node
            }
        }
        return matched
    }

    private fun findFirstNodeByDesc(
        root: AccessibilityNodeInfo?,
        descKeywords: List<String>
    ): AccessibilityNodeInfo? {
        if (root == null) return null
        var matched: AccessibilityNodeInfo? = null
        traverseNodes(root) { node ->
            if (matched != null) return@traverseNodes
            val desc = node.contentDescription?.toString().orEmpty()
            if (descKeywords.any { k -> desc.contains(k, ignoreCase = true) }) {
                matched = node
            }
        }
        return matched
    }

    private fun findFirstEditableNode(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (root == null) return null
        var matched: AccessibilityNodeInfo? = null
        traverseNodes(root) { node ->
            if (matched != null) return@traverseNodes
            if (node.isEditable || node.className?.toString() == "android.widget.EditText") {
                matched = node
            }
        }
        return matched
    }

    private fun extractNodeText(node: AccessibilityNodeInfo?): String {
        if (node == null) return ""
        val sb = StringBuilder()
        traverseNodes(node) { child ->
            val t = child.text?.toString()?.trim().orEmpty()
            if (t.isNotEmpty()) {
                sb.append(t).append(" ")
            }
        }
        return sb.toString().trim()
    }

    private fun extractAllVisibleText(root: AccessibilityNodeInfo?): String {
        if (root == null) return ""
        val parts = mutableListOf<String>()
        traverseNodes(root) { node ->
            val t = node.text?.toString()?.trim().orEmpty()
            if (t.length in 4..120) {
                parts.add(t)
            }
        }
        return parts.distinct().take(12).joinToString("；")
    }

    private fun traverseNodes(
        node: AccessibilityNodeInfo?,
        visitor: (AccessibilityNodeInfo) -> Unit
    ) {
        if (node == null) return
        visitor(node)
        val count = node.childCount
        for (i in 0 until count) {
            val child: AccessibilityNodeInfo? = node.getChild(i)
            if (child != null) {
                traverseNodes(child, visitor)
            }
        }
    }

    private fun clickNodeOrBounds(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false

        // 向上查找可点击父节点（最多 4 层）
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 4) {
            if (current.isClickable) {
                if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
            }
            current = current.parent
            depth++
        }

        // 回退至节点屏幕中心点拟人点击手势
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() <= 0 || rect.height() <= 0) return false

        val jitterX = Random.nextInt(-6, 7)
        val jitterY = Random.nextInt(-6, 7)
        val tapX = (rect.centerX() + jitterX).coerceAtLeast(10).toFloat()
        val tapY = (rect.centerY() + jitterY).coerceAtLeast(10).toFloat()

        val path = Path().apply { moveTo(tapX, tapY) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, Random.nextLong(55L, 110L))
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    private fun performHumanSwipeUp() {
        val metrics = resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels

        val startX = (width * Random.nextDouble(0.42, 0.58)).toFloat()
        val endX = (width * Random.nextDouble(0.38, 0.62)).toFloat()
        val startY = (height * Random.nextDouble(0.70, 0.80)).toFloat()
        val endY = (height * Random.nextDouble(0.24, 0.36)).toFloat()
        val midX = (startX + endX) / 2f + Random.nextInt(-35, 36)
        val midY = (startY + endY) / 2f

        val path = Path().apply {
            moveTo(startX, startY)
            quadTo(midX, midY, endX, endY)
        }
        val duration = Random.nextLong(320L, 540L)
        val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    private fun shouldTrigger(probabilityPercent: Int): Boolean {
        if (probabilityPercent <= 0) return false
        if (probabilityPercent >= 100) return true
        return Random.nextInt(100) < probabilityPercent
    }

    private fun randomDelay(minMs: Long, maxMs: Long): Long {
        return Random.nextLong(minMs, maxMs + 1)
    }

    companion object {
        const val XHS_PACKAGE = "com.xingin.xhs"

        @Volatile
        var instance: XhsNurtureService? = null
            private set
    }
}
