package com.example.xhsnurture

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

class XhsNurtureService : AccessibilityService() {

    companion object {
        @Volatile
        var isRunning = false

        @Volatile
        var sessionStartTimeMs = 0L

        @Volatile
        var skipCurrentRequested = false

        private val logLines = ArrayDeque<String>()
        private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

        @Synchronized
        fun appendLog(msg: String) {
            val line = "[${timeFmt.format(Date())}] $msg"
            logLines.addLast(line)
            while (logLines.size > 30) {
                logLines.removeFirst()
            }
        }

        @Synchronized
        fun getLogsText(): String {
            return if (logLines.isEmpty()) {
                "[系统就绪] 等待开启无障碍服务并启动养号引擎..."
            } else {
                logLines.joinToString("\n")
            }
        }

        @Synchronized
        fun clearLogs() {
            logLines.clear()
        }
    }

    private enum class ScreenState {
        DISCOVER_FEED,      // 首页 -> 发现页
        OTHER_HOME_TAB,     // 首页 -> 关注/同城/购物/消息/我
        USER_PROFILE,       // 个人主页（必须立即返回发现页并下划刷新，防循环）
        NOTE_DETAIL,        // 图文笔记详情页
        FULLSCREEN_VIDEO,   // 视频笔记播放页（严禁左滑或误触头像）
        LIVE_STREAM,        // 直播间
        POPUP_DIALOG,       // 弹窗/广告遮罩
        OTHER_PAGE          // 搜索/商品/H5等其他子页
    }

    private class PrecisionProbabilitySampler {
        private var credit = 0.0
        private var lastConfiguredProb = -1

        fun shouldTrigger(probPercent: Int): Boolean {
            val clamped = probPercent.coerceIn(0, 100)
            if (clamped != lastConfiguredProb) {
                credit = Random.nextDouble(0.0, 0.75)
                lastConfiguredProb = clamped
            }
            if (clamped <= 0) return false
            if (clamped >= 100) return true

            val p = clamped / 100.0
            credit += p
            val jitterThreshold = 1.0 + Random.nextDouble(-0.28, 0.28)
            return if (credit >= jitterThreshold) {
                credit -= 1.0
                true
            } else {
                false
            }
        }
    }

    private data class WaterfallCard(
        val rect: Rect,
        val node: AccessibilityNodeInfo,
        val titleText: String,
        val isVideoCard: Boolean
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var workerJob: Job? = null

    private val likeSampler = PrecisionProbabilitySampler()
    private val favSampler = PrecisionProbabilitySampler()
    private val followSampler = PrecisionProbabilitySampler()
    private val commentSampler = PrecisionProbabilitySampler()

    private val recentCardSignatures = ArrayDeque<String>()
    private var forceScrollNextFeed = false
    private var dailyCommentCount = 0
    private var dailyFollowCount = 0
    private var cycleBrowseCount = 0
    private var stuckCount = 0
    private var consecutiveTapFailures = 0
    private var lastTreeFingerprint = ""
    private var sameTreeRepeatCount = 0

    override fun onServiceConnected() {
        super.onServiceConnected()
        appendLog("无障碍服务已连接")
        FloatingStatusManager.show(this)
        startLoopIfNeeded()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (isRunning && (workerJob == null || workerJob?.isActive == false)) {
            startLoopIfNeeded()
        }
    }

    override fun onInterrupt() {
        workerJob?.cancel()
        FloatingStatusManager.hide(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        FloatingStatusManager.hide(this)
    }

    private fun startLoopIfNeeded() {
        workerJob?.cancel()
        workerJob = serviceScope.launch {
            while (isActive) {
                if (!isRunning) {
                    delay(800)
                    continue
                }
                try {
                    runSingleCycle()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.printStackTrace()
                    updateFloat("异常自动恢复中...")
                    delay(1800)
                }
            }
        }
    }

    /**
     * Retrieves Xiaohongshu root window reliably even when floating overlay or video surface
     * causes rootInActiveWindow to transiently return null on HyperOS/MIUI/OriginOS.
     */
    private fun getXhsRootWindow(): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        if (active?.packageName?.toString() == "com.xingin.xhs") {
            return active
        }
        try {
            for (win in windows) {
                val r = win.root
                if (r != null && r.packageName?.toString() == "com.xingin.xhs") {
                    return r
                }
            }
        } catch (_: Exception) {
        }
        return active
    }

    private suspend fun runSingleCycle() {
        val prefs = getSharedPreferences("nurture_cfg", MODE_PRIVATE)

        // Ensure floating window stays visible when enabled
        if (!FloatingStatusManager.isShowing()) {
            FloatingStatusManager.show(this)
        }

        // Auto-stop timer check
        val timerMinutes = prefs.getInt("timer_min", 45).coerceIn(10, 120)
        if (sessionStartTimeMs > 0L) {
            val elapsedMin = (System.currentTimeMillis() - sessionStartTimeMs) / 60_000L
            if (elapsedMin >= timerMinutes) {
                isRunning = false
                appendLog("达到定时 ${timerMinutes} 分钟，自动停机")
                updateFloat("已达定时 ${timerMinutes} 分钟，自动停机")
                return
            }
        }

        val root = getXhsRootWindow()
        val pkg = root?.packageName?.toString() ?: ""

        if (pkg != "com.xingin.xhs") {
            updateFloat("等待切入小红书...")
            delay(1100)
            return
        }

        // Handle manual skip request from floating pill
        if (skipCurrentRequested) {
            skipCurrentRequested = false
            appendLog("手动触发跳过当前页面")
            forceScrollNextFeed = true
            exitNoteDetailToDiscover()
            return
        }

        // Watchdog for frozen UI
        val fingerprint = computeTreeFingerprint(root)
        if (fingerprint == lastTreeFingerprint && fingerprint.isNotEmpty()) {
            sameTreeRepeatCount++
        } else {
            lastTreeFingerprint = fingerprint
            sameTreeRepeatCount = 0
        }

        if (sameTreeRepeatCount >= 5) {
            appendLog("界面停滞，重置导航回发现页")
            updateFloat("界面停滞，重置导航...")
            sameTreeRepeatCount = 0
            recoverFromStuck()
            return
        }

        when (detectScreenState(root)) {
            ScreenState.POPUP_DIALOG -> {
                stuckCount++
                updateFloat("关闭弹窗提示中...")
                dismissKnownPopups(root)
                delay(Random.nextLong(900, 1500))
            }

            ScreenState.USER_PROFILE -> {
                stuckCount++
                appendLog("拦截个人主页 → 返回发现页并下划刷新")
                updateFloat("个人主页 → 自动返回并刷新")
                forceScrollNextFeed = true
                navigateBackToDiscover()
            }

            ScreenState.LIVE_STREAM -> {
                stuckCount++
                appendLog("拦截直播间 → 退出返回")
                updateFloat("直播间 → 自动退出返回")
                forceScrollNextFeed = true
                navigateBackToDiscover()
            }

            ScreenState.OTHER_HOME_TAB -> {
                stuckCount++
                updateFloat("切回首页「发现」频道...")
                switchToDiscoverTab(root)
                delay(Random.nextLong(1100, 1800))
            }

            ScreenState.OTHER_PAGE -> {
                stuckCount++
                updateFloat("子页面 → 返回发现页...")
                navigateBackToDiscover()
            }

            ScreenState.NOTE_DETAIL, ScreenState.FULLSCREEN_VIDEO -> {
                stuckCount = 0
                consecutiveTapFailures = 0
                processCurrentNoteDetail(prefs)
            }

            ScreenState.DISCOVER_FEED -> {
                stuckCount = 0
                browseAndEnterFromDiscoverFeed(prefs)
            }
        }

        if (stuckCount >= 6) {
            appendLog("防卡死归位触发")
            updateFloat("执行防卡死归位...")
            stuckCount = 0
            forceScrollNextFeed = true
            recoverFromStuck()
        }
    }

    private fun detectScreenState(root: AccessibilityNodeInfo): ScreenState {
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels

        var hasPopupBtn = false
        var hasProfileMarker = false
        var hasFansWord = false
        var hasLikesWord = false
        var hasLiveMarker = false
        var hasCommentInputBar = false
        var hasBottomHomeTab = false
        var hasBottomMsgOrMeTab = false
        var discoverTabNode: AccessibilityNodeInfo? = null
        var hasFollowingOrLocalTab = false
        var hasLargeVideoSurface = false

        fun inspect(node: AccessibilityNodeInfo) {
            val text = node.text?.toString()?.trim() ?: ""
            val desc = node.contentDescription?.toString()?.trim() ?: ""
            val cls = node.className?.toString() ?: ""
            val rect = Rect()
            node.getBoundsInScreen(rect)

            // 1. Popup dialog buttons
            if (text.isNotEmpty() && rect.width() in 40..(screenW * 0.72f).toInt()) {
                val popupKeywords = setOf(
                    "我知道了", "以后再说", "暂不升级", "跳过", "跳过广告",
                    "退出直播间", "直接退出", "残忍拒绝", "仅在使用中允许", "关闭"
                )
                if (popupKeywords.contains(text) && (node.isClickable || node.parent?.isClickable == true)) {
                    hasPopupBtn = true
                }
            }

            // 2. Personal Profile markers (cover both combined and split TextViews)
            if (text.isNotEmpty() || desc.isNotEmpty()) {
                val combined = "$text $desc"
                if (combined.contains("小红书号") ||
                    combined.contains("获赞与收藏") ||
                    combined.contains("编辑资料") ||
                    combined.contains("发私信") ||
                    combined.contains("他的笔记") ||
                    combined.contains("她的笔记") ||
                    combined.contains("TA的笔记") ||
                    text == "瞬间" ||
                    text == "赞过"
                ) {
                    hasProfileMarker = true
                }
                if (rect.top < screenH * 0.55f) {
                    if (text == "粉丝") hasFansWord = true
                    if (text == "获赞" || text == "获赞与收藏") hasLikesWord = true
                }
            }

            // 3. Live stream markers
            if (text == "直播中" || text == "聊一聊" || text == "关注主播" || desc.contains("直播间")) {
                hasLiveMarker = true
            }

            // 4. Note detail bottom comment box
            if (rect.top > screenH * 0.75f &&
                (text.startsWith("说点什么") || desc.startsWith("说点什么") ||
                    text.startsWith("写评论") || text.startsWith("友善评论") || text.startsWith("发条评论"))
            ) {
                hasCommentInputBar = true
            }

            // 5. Main bottom navigation bar
            if (rect.top > screenH * 0.86f) {
                if (text == "首页" || desc == "首页") hasBottomHomeTab = true
                if (text == "消息" || text == "我" || desc == "消息" || desc == "我") {
                    hasBottomMsgOrMeTab = true
                }
            }

            // 6. Top channel tabs
            if (rect.bottom < screenH * 0.18f && rect.top >= 0) {
                if (text == "发现" || desc == "发现") {
                    discoverTabNode = node
                }
                if (text == "关注" || text == "同城" || text == "附近") {
                    hasFollowingOrLocalTab = true
                }
            }

            // 7. Full-screen video player surface
            if ((cls.contains("SurfaceView") || cls.contains("TextureView")) &&
                rect.width() > screenW * 0.75f &&
                rect.height() > screenH * 0.45f
            ) {
                hasLargeVideoSurface = true
            }

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { inspect(it) }
            }
        }

        inspect(root)

        if (hasFansWord && hasLikesWord) {
            hasProfileMarker = true
        }

        if (hasPopupBtn) return ScreenState.POPUP_DIALOG
        if (hasProfileMarker && !hasCommentInputBar) return ScreenState.USER_PROFILE
        if (hasLiveMarker && !hasBottomMsgOrMeTab) return ScreenState.LIVE_STREAM

        if (hasBottomHomeTab || hasBottomMsgOrMeTab) {
            val dNode = discoverTabNode
            if (dNode != null) {
                val isSelected = dNode.isSelected || (dNode.parent?.isSelected == true)
                return if (isSelected || hasFollowingOrLocalTab) {
                    if (!isSelected && isAnotherTopTabSelected(root, screenH)) {
                        ScreenState.OTHER_HOME_TAB
                    } else {
                        ScreenState.DISCOVER_FEED
                    }
                } else {
                    ScreenState.OTHER_HOME_TAB
                }
            }
            return ScreenState.OTHER_HOME_TAB
        }

        if (hasLargeVideoSurface) {
            return ScreenState.FULLSCREEN_VIDEO
        }
        if (hasCommentInputBar) {
            return ScreenState.NOTE_DETAIL
        }

        return ScreenState.OTHER_PAGE
    }

    private fun isAnotherTopTabSelected(root: AccessibilityNodeInfo, screenH: Int): Boolean {
        val otherTabs = setOf("关注", "同城", "附近", "直播", "推荐")
        return findNodeRecursive(root) { node ->
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val t = node.text?.toString()?.trim() ?: ""
            rect.bottom < screenH * 0.18f &&
                otherTabs.contains(t) &&
                (node.isSelected || node.parent?.isSelected == true)
        } != null
    }

    private fun switchToDiscoverTab(root: AccessibilityNodeInfo) {
        val screenH = resources.displayMetrics.heightPixels

        val topDiscover = findNodeRecursive(root) { node ->
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val t = node.text?.toString()?.trim() ?: ""
            val d = node.contentDescription?.toString()?.trim() ?: ""
            rect.bottom < screenH * 0.18f && (t == "发现" || d == "发现")
        }
        if (topDiscover != null) {
            clickNodeOrGestureSync(topDiscover)
            return
        }

        val bottomHome = findNodeRecursive(root) { node ->
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val t = node.text?.toString()?.trim() ?: ""
            val d = node.contentDescription?.toString()?.trim() ?: ""
            rect.top > screenH * 0.86f && (t == "首页" || d == "首页")
        }
        if (bottomHome != null) {
            clickNodeOrGestureSync(bottomHome)
        }
    }

    private suspend fun navigateBackToDiscover() {
        val root = getXhsRootWindow()
        if (root != null) {
            val state = detectScreenState(root)
            if (state == ScreenState.DISCOVER_FEED) return
            if (state == ScreenState.OTHER_HOME_TAB) {
                switchToDiscoverTab(root)
                delay(1100)
                return
            }
            val activeEdit = findNodeRecursive(root) {
                it.className?.toString() == "android.widget.EditText" && it.isFocused
            }
            if (activeEdit != null) {
                performGlobalAction(GLOBAL_ACTION_BACK)
                delay(650)
            }
        }

        performGlobalAction(GLOBAL_ACTION_BACK)
        delay(Random.nextLong(1200, 1800))

        val afterRoot = getXhsRootWindow() ?: return
        val afterState = detectScreenState(afterRoot)
        if (afterState == ScreenState.USER_PROFILE || afterState == ScreenState.OTHER_PAGE) {
            val backBtn = findNodeRecursive(afterRoot) { node ->
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val desc = node.contentDescription?.toString() ?: ""
                rect.top < resources.displayMetrics.heightPixels * 0.14f &&
                    rect.left < resources.displayMetrics.widthPixels * 0.22f &&
                    (desc.contains("返回") || desc.contains("关闭") || node.isClickable)
            }
            if (backBtn != null) {
                clickNodeOrGesture(backBtn)
                delay(Random.nextLong(1000, 1600))
            }
        }
    }

    private suspend fun recoverFromStuck() {
        repeat(2) {
            val r = getXhsRootWindow()
            if (r != null && detectScreenState(r) == ScreenState.DISCOVER_FEED) return
            performGlobalAction(GLOBAL_ACTION_BACK)
            delay(800)
        }
        val root = getXhsRootWindow()
        if (root != null) {
            val state = detectScreenState(root)
            if (state == ScreenState.OTHER_HOME_TAB) {
                switchToDiscoverTab(root)
                delay(1200)
                return
            }
            if (state == ScreenState.DISCOVER_FEED) {
                swipeVertical(up = true)
                return
            }
        }
        val intent = packageManager.getLaunchIntentForPackage("com.xingin.xhs")
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            startActivity(intent)
            delay(2000)
        }
    }

    private fun dismissKnownPopups(root: AccessibilityNodeInfo) {
        val popupKeywords = listOf(
            "我知道了", "以后再说", "暂不升级", "跳过广告", "跳过",
            "直接退出", "退出直播间", "残忍拒绝", "仅在使用中允许", "关闭"
        )
        for (kw in popupKeywords) {
            val target = findNodeRecursive(root) { node ->
                node.text?.toString()?.trim() == kw
            }
            if (target != null && clickNodeOrGestureSync(target)) {
                return
            }
        }
    }

    /**
     * Discover Feed browsing & anti-loop card selection:
     * - Forces scroll when returning from an accidental User Profile or repeated tap failure.
     * - Filters out video cards if user enabled "Only Image/Text Notes".
     * - Filters out blacklist keywords and prefers vertical keywords.
     * - Tracks recentCardSignatures so the exact same card is NEVER clicked twice in a row.
     * - Taps upper cover center (18%..38% of card height), far away from bottom author avatar!
     */
    private suspend fun browseAndEnterFromDiscoverFeed(prefs: android.content.SharedPreferences) {
        updateFloat("发现页：扫描推荐流...")
        delay(Random.nextLong(1200, 2100))

        val mustScroll = forceScrollNextFeed || consecutiveTapFailures >= 2 || Random.nextInt(100) < 48
        if (mustScroll) {
            forceScrollNextFeed = false
            consecutiveTapFailures = 0
            swipeVertical(up = true)
            delay(Random.nextLong(1700, 2500))
        }

        val skipVideo = prefs.getBoolean("skip_video", false)
        val keywords = parseKeywordList(prefs.getString("keywords", "") ?: "")
        val blacklist = parseKeywordList(prefs.getString("blacklist", "") ?: "")

        var cards = findDistinctWaterfallCards()
            .filterNot { card -> blacklist.any { bad -> card.titleText.contains(bad, ignoreCase = true) } }
            .filterNot { card -> skipVideo && card.isVideoCard }

        if (cards.isEmpty()) {
            updateFloat("无匹配卡片，向下滑动刷新...")
            swipeVertical(up = true)
            delay(1600)
            return
        }

        // Exclude recently clicked cards to prevent re-entering the same note in a loop
        val freshCards = cards.filterNot { card ->
            val sig = buildCardSignature(card)
            recentCardSignatures.contains(sig)
        }
        if (freshCards.isNotEmpty()) {
            cards = freshCards
        }

        val matchedCards = if (keywords.isNotEmpty()) {
            cards.filter { card -> keywords.any { kw -> card.titleText.contains(kw, ignoreCase = true) } }
        } else {
            emptyList()
        }

        val candidatePool = if (matchedCards.isNotEmpty()) matchedCards else cards
        val chosen = candidatePool.random()
        recordCardSignature(chosen)

        val typeTag = if (chosen.isVideoCard) "视频" else "图文"
        val shortTitle = chosen.titleText.take(10).ifEmpty { "推荐笔记" }
        appendLog("发现页点击[$typeTag]：$shortTitle")
        updateFloat("进入[$typeTag]：$shortTitle...")

        val entered = attemptEnterCard(chosen)
        if (!entered && candidatePool.size > 1) {
            val backup = candidatePool.firstOrNull { it.rect != chosen.rect }
            if (backup != null) {
                recordCardSignature(backup)
                updateFloat("重试点击另一篇笔记...")
                attemptEnterCard(backup)
            }
        }

        val afterRoot = getXhsRootWindow() ?: return
        when (detectScreenState(afterRoot)) {
            ScreenState.NOTE_DETAIL, ScreenState.FULLSCREEN_VIDEO -> {
                consecutiveTapFailures = 0
            }
            ScreenState.USER_PROFILE -> {
                consecutiveTapFailures++
                forceScrollNextFeed = true
                appendLog("误入个人主页 → 秒退并下划")
                updateFloat("误入个人主页 → 立即返回")
                navigateBackToDiscover()
            }
            ScreenState.LIVE_STREAM -> {
                consecutiveTapFailures++
                forceScrollNextFeed = true
                updateFloat("误入直播间 → 立即退出")
                navigateBackToDiscover()
            }
            ScreenState.DISCOVER_FEED -> {
                consecutiveTapFailures++
                updateFloat("未打开详情，滑动刷新...")
                swipeVertical(up = true)
                delay(1500)
            }
            else -> {
                consecutiveTapFailures++
                navigateBackToDiscover()
            }
        }
    }

    private fun parseKeywordList(raw: String): List<String> {
        return raw.split(",", "，", " ", "\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    private fun buildCardSignature(card: WaterfallCard): String {
        val textKey = card.titleText.take(24)
        return if (textKey.length >= 4) textKey else "${card.rect.left}_${card.rect.top}"
    }

    private fun recordCardSignature(card: WaterfallCard) {
        val sig = buildCardSignature(card)
        recentCardSignatures.addLast(sig)
        while (recentCardSignatures.size > 12) {
            recentCardSignatures.removeFirst()
        }
    }

    /**
     * Taps strictly on the upper cover image zone (18%..38% of card height)
     * so we NEVER accidentally hit the bottom-left author avatar or nickname.
     */
    private suspend fun attemptEnterCard(card: WaterfallCard): Boolean {
        val tapX = card.rect.left + card.rect.width() * (0.35f + Random.nextFloat() * 0.30f)
        val tapY = card.rect.top + card.rect.height() * (0.18f + Random.nextFloat() * 0.20f)
        dispatchTapAwait(tapX, tapY)

        delay(Random.nextLong(1700, 2300))
        val r1 = getXhsRootWindow() ?: return false
        if (detectScreenState(r1) != ScreenState.DISCOVER_FEED) {
            return true
        }

        // Fallback: try accessibility ACTION_CLICK on the outer card container
        var clickableNode: AccessibilityNodeInfo? = card.node
        while (clickableNode != null && !clickableNode.isClickable) {
            clickableNode = clickableNode.parent
        }
        if (clickableNode != null && clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            delay(Random.nextLong(1600, 2100))
            val r2 = getXhsRootWindow() ?: return false
            return detectScreenState(r2) != ScreenState.DISCOVER_FEED
        }

        return false
    }

    private suspend fun processCurrentNoteDetail(prefs: android.content.SharedPreferences) {
        val skipVideo = prefs.getBoolean("skip_video", false)
        val likeProb = prefs.getInt("like_prob", 40)
        val favProb = prefs.getInt("fav_prob", 20)
        val followProb = prefs.getInt("follow_prob", 10)
        val commentProb = prefs.getInt("comment_prob", 20)
        val dwellSeconds = prefs.getInt("dwell_sec", 10).coerceIn(4, 30)
        val maxDailyComments = prefs.getInt("max_comments", 15)
        val baseUrl = prefs.getString("base_url", "https://api.deepseek.com/chat/completions")
            ?: "https://api.deepseek.com/chat/completions"
        val model = prefs.getString("model_name", "deepseek-flash") ?: "deepseek-flash"
        val apiKey = prefs.getString("api_key", "") ?: ""
        val persona = prefs.getString("persona", "你是一个热爱生活的普通小红书用户，语气轻松真诚。") ?: ""

        val root = getXhsRootWindow() ?: return
        val screenState = detectScreenState(root)
        val isVideo = (screenState == ScreenState.FULLSCREEN_VIDEO) || detectVideoContent(root)

        if (isVideo && skipVideo) {
            appendLog("检测到视频笔记（已开仅刷图文）→ 秒退")
            updateFloat("跳过视频 → 返回发现页...")
            forceScrollNextFeed = true
            exitNoteDetailToDiscover()
            return
        }

        incrementStat("stat_browse")
        cycleBrowseCount++

        if (isVideo) {
            val watchSec = ((dwellSeconds * (0.80f + Random.nextFloat() * 0.45f)).toInt()).coerceIn(5, 30)
            updateFloat("观看视频 (${watchSec}s · 锁定防误划)...")
            val chunks = (watchSec / 2).coerceAtLeast(2)
            repeat(chunks) {
                if (!isRunning || skipCurrentRequested) return
                delay(2000L)
            }
        } else {
            val totalSlides = detectImageCarouselCount(root)
            val maxSwipes = if (totalSlides > 1) (totalSlides - 1).coerceAtMost(4) else 2
            val swipeTimes = if (maxSwipes >= 1) Random.nextInt(1, maxSwipes + 1) else 0
            val perSlideMs = if (swipeTimes > 0) {
                ((dwellSeconds * 1000L) / (swipeTimes + 1)).coerceIn(1300L, 3200L)
            } else {
                (dwellSeconds * 1000L).coerceIn(3000L, 8000L)
            }

            if (swipeTimes > 0) {
                for (idx in 1..swipeTimes) {
                    if (!isRunning || skipCurrentRequested) return
                    updateFloat("浏览图文 (${idx}/$swipeTimes)...")
                    swipeHorizontal(left = true)
                    delay(perSlideMs)

                    val checkRoot = getXhsRootWindow()
                    if (checkRoot != null && detectScreenState(checkRoot) == ScreenState.USER_PROFILE) {
                        appendLog("左滑触发个人主页 → 立即退出并刷新")
                        updateFloat("误入主页 → 立即返回发现页")
                        forceScrollNextFeed = true
                        navigateBackToDiscover()
                        return
                    }
                }
            } else {
                updateFloat("阅读单图长文笔记...")
                delay(perSlideMs)
            }

            updateFloat("阅读正文与评论区...")
            swipeVertical(up = true, shortDistance = true)
            delay(Random.nextLong(1200, 2100))
        }

        if (skipCurrentRequested) return

        // Re-verify screen state before interacting
        val currentRoot = getXhsRootWindow() ?: return
        val currentState = detectScreenState(currentRoot)
        if (currentState != ScreenState.NOTE_DETAIL && currentState != ScreenState.FULLSCREEN_VIDEO) {
            forceScrollNextFeed = true
            navigateBackToDiscover()
            return
        }

        val isFullScreenVideo = (currentState == ScreenState.FULLSCREEN_VIDEO)
        val noteText = extractReadableText(currentRoot)

        // 1. Precision Like
        if (likeSampler.shouldTrigger(likeProb)) {
            if (performLikeAction(isFullScreenVideo)) {
                incrementStat("stat_like")
                appendLog("执行精准点赞 ❤️")
                updateFloat("已精准点赞 ❤️")
                delay(Random.nextLong(650, 1200))
            }
        }

        // 2. Precision Collect
        if (favSampler.shouldTrigger(favProb)) {
            if (performCollectAction(isFullScreenVideo)) {
                incrementStat("stat_fav")
                appendLog("执行精准收藏 ⭐")
                updateFloat("已精准收藏 ⭐")
                delay(Random.nextLong(650, 1200))
            }
        }

        // 3. Precision Follow (Strictly guarded against tapping avatar!)
        if (dailyFollowCount < 12 && followSampler.shouldTrigger(followProb)) {
            if (performFollowAction(isFullScreenVideo)) {
                dailyFollowCount++
                incrementStat("stat_follow")
                appendLog("执行关注作者 ➕")
                updateFloat("已关注作者 ➕")
                delay(Random.nextLong(750, 1300))
            }
        }

        // 4. Precision AI Comment
        if (dailyCommentCount < maxDailyComments &&
            apiKey.isNotBlank() &&
            noteText.length >= 6 &&
            commentSampler.shouldTrigger(commentProb)
        ) {
            updateFloat("AI 正在生成内容评论...")
            val aiReply = AiCommentClient.generateComment(
                apiKey = apiKey,
                baseUrl = baseUrl,
                model = model,
                personaPrompt = persona,
                noteContent = noteText
            )
            if (!aiReply.isNullOrBlank()) {
                updateFloat("发送评论：${aiReply.take(10)}...")
                val sent = postCommentSafely(aiReply)
                if (sent) {
                    dailyCommentCount++
                    incrementStat("stat_comment")
                    appendLog("AI 评论已发送：$aiReply")
                    updateFloat("AI 评论已发送 💬")
                }
                delay(Random.nextLong(1200, 2000))
            }
        }

        // Exit back to Discover Feed
        updateFloat("返回发现页继续浏览...")
        exitNoteDetailToDiscover()

        if (cycleBrowseCount % 8 == 0) {
            val restSec = Random.nextInt(5, 10)
            appendLog("拟人小憩 ${restSec} 秒防风控")
            updateFloat("拟人小憩 ${restSec} 秒防风控...")
            delay(restSec * 1000L)
        }
    }

    private fun detectVideoContent(root: AccessibilityNodeInfo): Boolean {
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val timeRegex = Regex("""^\d{1,2}:\d{2}$""")

        return findNodeRecursive(root) { node ->
            val cls = node.className?.toString() ?: ""
            val desc = node.contentDescription?.toString()?.trim() ?: ""
            val text = node.text?.toString()?.trim() ?: ""
            val rect = Rect()
            node.getBoundsInScreen(rect)

            val hasPlayerView = (cls.contains("SurfaceView") || cls.contains("TextureView") || cls.contains("VideoView")) &&
                rect.width() > screenW * 0.45f && rect.height() > 140

            val hasVideoControl = desc.contains("视频播放") ||
                desc.contains("暂停视频") ||
                desc.contains("静音") ||
                desc.contains("取消静音") ||
                desc.contains("开启声音") ||
                desc.contains("全屏") ||
                text == "倍速" ||
                text == "清屏" ||
                (cls.contains("SeekBar") && rect.top < screenH * 0.85f)

            val hasDurationBadge = rect.top < screenH * 0.78f && timeRegex.matches(text)

            hasPlayerView || hasVideoControl || hasDurationBadge
        } != null
    }

    private fun detectImageCarouselCount(root: AccessibilityNodeInfo): Int {
        val screenH = resources.displayMetrics.heightPixels
        val indicatorRegex = Regex("""^1/(\d{1,2})$""")
        var count = 1
        findNodeRecursive(root) { node ->
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val text = node.text?.toString()?.trim() ?: ""
            val desc = node.contentDescription?.toString()?.trim() ?: ""
            if (rect.top < screenH * 0.55f) {
                val m = indicatorRegex.find(text) ?: indicatorRegex.find(desc)
                if (m != null) {
                    count = m.groupValues[1].toIntOrNull() ?: 1
                    return@findNodeRecursive true
                }
            }
            false
        }
        return count
    }

    private suspend fun performLikeAction(isFullScreenVideo: Boolean): Boolean {
        val root = getXhsRootWindow() ?: return false
        val dm = resources.displayMetrics
        val target = findNodeRecursive(root) { node ->
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val inRegion = if (isFullScreenVideo) {
                rect.left > dm.widthPixels * 0.78f && rect.top > dm.heightPixels * 0.45f && rect.bottom < dm.heightPixels * 0.88f
            } else {
                rect.top > dm.heightPixels * 0.82f
            }
            if (!inRegion) return@findNodeRecursive false
            val combined = "${node.text ?: ""} ${node.contentDescription ?: ""}"
            (combined.contains("点赞") || combined.contains("赞")) &&
                !combined.contains("已点赞") && !combined.contains("已赞") && !combined.contains("取消")
        } ?: return false

        return clickNodeOrGesture(target)
    }

    private suspend fun performCollectAction(isFullScreenVideo: Boolean): Boolean {
        val root = getXhsRootWindow() ?: return false
        val dm = resources.displayMetrics
        val target = findNodeRecursive(root) { node ->
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val inRegion = if (isFullScreenVideo) {
                rect.left > dm.widthPixels * 0.78f && rect.top > dm.heightPixels * 0.52f && rect.bottom < dm.heightPixels * 0.90f
            } else {
                rect.top > dm.heightPixels * 0.82f
            }
            if (!inRegion) return@findNodeRecursive false
            val combined = "${node.text ?: ""} ${node.contentDescription ?: ""}"
            combined.contains("收藏") && !combined.contains("已收藏") && !combined.contains("取消")
        } ?: return false

        return clickNodeOrGesture(target)
    }

    private suspend fun performFollowAction(isFullScreenVideo: Boolean): Boolean {
        val root = getXhsRootWindow() ?: return false
        val dm = resources.displayMetrics
        val target = findNodeRecursive(root) { node ->
            val rect = Rect()
            node.getBoundsInScreen(rect)
            // Must be a compact button, never a wide row that could hit the author avatar/name
            if (rect.width() <= 0 || rect.width() > (dm.widthPixels * 0.24f).toInt() || rect.height() > (dm.heightPixels * 0.08f).toInt()) {
                return@findNodeRecursive false
            }
            val inRegion = if (isFullScreenVideo) {
                (rect.top > dm.heightPixels * 0.65f && rect.left < dm.widthPixels * 0.75f) ||
                    (rect.top < dm.heightPixels * 0.16f && rect.left > dm.widthPixels * 0.55f)
            } else {
                rect.top < dm.heightPixels * 0.16f && rect.left > dm.widthPixels * 0.55f
            }
            if (!inRegion) return@findNodeRecursive false
            node.text?.toString()?.trim() == "关注"
        } ?: return false

        return clickNodeOrGesture(target)
    }

    private suspend fun exitNoteDetailToDiscover() {
        repeat(3) { attempt ->
            val root = getXhsRootWindow() ?: return
            val state = detectScreenState(root)
            if (state == ScreenState.DISCOVER_FEED) {
                swipeVertical(up = true)
                delay(1400)
                return
            }
            if (state == ScreenState.OTHER_HOME_TAB) {
                switchToDiscoverTab(root)
                delay(1100)
                return
            }

            val openEdit = findNodeRecursive(root) {
                it.className?.toString() == "android.widget.EditText" && it.isFocused
            }
            if (openEdit != null) {
                performGlobalAction(GLOBAL_ACTION_BACK)
                delay(650)
            }

            performGlobalAction(GLOBAL_ACTION_BACK)
            delay(Random.nextLong(1200, 1900))

            if (attempt >= 1) {
                val r2 = getXhsRootWindow() ?: return
                if (detectScreenState(r2) != ScreenState.DISCOVER_FEED) {
                    val topLeftBack = findNodeRecursive(r2) { node ->
                        val rect = Rect()
                        node.getBoundsInScreen(rect)
                        val desc = node.contentDescription?.toString() ?: ""
                        rect.top < resources.displayMetrics.heightPixels * 0.14f &&
                            rect.left < resources.displayMetrics.widthPixels * 0.20f &&
                            (desc.contains("返回") || desc.contains("关闭"))
                    }
                    if (topLeftBack != null) {
                        clickNodeOrGesture(topLeftBack)
                        delay(1100)
                    }
                }
            }
        }
    }

    /**
     * Finds distinct full-height waterfall cards in Discover feed.
     * Requires minCardH >= 24% screen height so clipped author-only footers are never mistaken for cards!
     */
    private fun findDistinctWaterfallCards(): List<WaterfallCard> {
        val root = getXhsRootWindow() ?: return emptyList()
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels

        val minCardW = (screenW * 0.36f).toInt()
        val maxCardW = (screenW * 0.56f).toInt()
        val minCardH = (screenH * 0.24f).toInt()
        val maxCardH = (screenH * 0.65f).toInt()
        val safeTop = (screenH * 0.13f).toInt()
        val safeBottom = (screenH * 0.86f).toInt()

        val rawCards = mutableListOf<WaterfallCard>()

        fun traverse(node: AccessibilityNodeInfo) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val w = rect.width()
            val h = rect.height()

            if (w in minCardW..maxCardW &&
                h in minCardH..maxCardH &&
                rect.top >= safeTop &&
                rect.bottom <= safeBottom
            ) {
                val subText = collectSubtreeText(node).trim()
                val isLiveOrAd = subText.contains("直播中") ||
                    subText.contains("直播") ||
                    subText.contains("广告") ||
                    subText.contains("赞助")
                if (!isLiveOrAd && (node.isClickable || node.childCount > 0 || subText.isNotEmpty())) {
                    val isVid = detectCardIsVideo(node, subText)
                    rawCards.add(WaterfallCard(Rect(rect), node, subText, isVid))
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { traverse(it) }
            }
        }

        traverse(root)
        if (rawCards.isEmpty()) return emptyList()

        val distinct = mutableListOf<WaterfallCard>()
        for (candidate in rawCards.sortedByDescending { it.rect.width() * it.rect.height() }) {
            val overlaps = distinct.any { existing ->
                val interLeft = max(existing.rect.left, candidate.rect.left)
                val interTop = max(existing.rect.top, candidate.rect.top)
                val interRight = min(existing.rect.right, candidate.rect.right)
                val interBottom = min(existing.rect.bottom, candidate.rect.bottom)
                if (interLeft < interRight && interTop < interBottom) {
                    val interArea = (interRight - interLeft) * (interBottom - interTop)
                    val smallerArea = min(
                        existing.rect.width() * existing.rect.height(),
                        candidate.rect.width() * candidate.rect.height()
                    ).coerceAtLeast(1)
                    interArea.toFloat() / smallerArea.toFloat() > 0.45f
                } else {
                    false
                }
            }
            if (!overlaps) {
                distinct.add(candidate)
            }
        }
        return distinct
    }

    private fun detectCardIsVideo(cardNode: AccessibilityNodeInfo, subText: String): Boolean {
        if (subText.contains("视频")) return true
        val durationRegex = Regex("""\b\d{1,2}:\d{2}\b""")
        if (durationRegex.containsMatchIn(subText)) return true

        val cardRect = Rect()
        cardNode.getBoundsInScreen(cardRect)
        var foundPlayBadge = false
        fun scan(n: AccessibilityNodeInfo, depth: Int) {
            if (depth > 4 || foundPlayBadge) return
            val desc = n.contentDescription?.toString() ?: ""
            if (desc.contains("视频") || desc.contains("播放")) {
                foundPlayBadge = true
                return
            }
            val r = Rect()
            n.getBoundsInScreen(r)
            if (r.width() in 24..95 && r.height() in 24..95 &&
                r.right > cardRect.right - 90 && r.top < cardRect.top + 90
            ) {
                foundPlayBadge = true
                return
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { scan(it, depth + 1) }
            }
        }
        scan(cardNode, 0)
        return foundPlayBadge
    }

    private fun collectSubtreeText(node: AccessibilityNodeInfo, depth: Int = 0): String {
        if (depth > 4) return ""
        val sb = StringBuilder()
        node.text?.let { sb.append(it).append(" ") }
        node.contentDescription?.let { sb.append(it).append(" ") }
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { sb.append(collectSubtreeText(it, depth + 1)) }
        }
        return sb.toString()
    }

    private fun extractReadableText(root: AccessibilityNodeInfo): String {
        val sb = StringBuilder()
        fun traverse(node: AccessibilityNodeInfo) {
            val text = node.text?.toString()?.trim()
            if (!text.isNullOrEmpty() &&
                text.length >= 4 &&
                !text.startsWith("说点什么") &&
                !text.all { it.isDigit() || it == '.' || it == ':' || it == '万' }
            ) {
                sb.append(text).append("\n")
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { traverse(it) }
            }
        }
        traverse(root)
        return sb.toString().take(800)
    }

    private suspend fun postCommentSafely(commentText: String): Boolean {
        val root = getXhsRootWindow() ?: return false
        val trigger = findNodeRecursive(root) { node ->
            val combined = "${node.text ?: ""} ${node.contentDescription ?: ""}"
            combined.contains("说点什么") || combined.contains("写评论") ||
                combined.contains("友善评论") || combined.contains("发条评论") ||
                (node.contentDescription?.toString()?.contains("评论") == true && node.isClickable)
        } ?: return false

        if (!clickNodeOrGesture(trigger)) return false
        delay(Random.nextLong(1100, 1700))

        val editRoot = getXhsRootWindow() ?: return false
        val editText = findNodeRecursive(editRoot) {
            it.className?.toString() == "android.widget.EditText" && it.isEditable
        } ?: run {
            performGlobalAction(GLOBAL_ACTION_BACK)
            return false
        }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, commentText)
        }
        val setOk = editText.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!setOk) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("xhs_comment", commentText))
            editText.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            editText.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }
        delay(Random.nextLong(750, 1300))

        val sendRoot = getXhsRootWindow() ?: return false
        val sendBtn = findNodeRecursive(sendRoot) { it.text?.toString()?.trim() == "发送" }
        val sent = if (sendBtn != null) clickNodeOrGesture(sendBtn) else false
        delay(Random.nextLong(650, 1100))

        val afterRoot = getXhsRootWindow()
        if (afterRoot != null) {
            val lingeringEdit = findNodeRecursive(afterRoot) {
                it.className?.toString() == "android.widget.EditText" && it.isFocused
            }
            if (lingeringEdit != null) {
                performGlobalAction(GLOBAL_ACTION_BACK)
                delay(600)
            }
        }
        return sent
    }

    private suspend fun clickNodeOrGesture(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            current = current.parent
        }
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.isEmpty) return false
        val x = rect.centerX() + Random.nextInt(-6, 7).toFloat()
        val y = rect.centerY() + Random.nextInt(-6, 7).toFloat()
        return dispatchTapAwait(x, y)
    }

    private fun clickNodeOrGestureSync(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            current = current.parent
        }
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.isEmpty) return false
        val dm = resources.displayMetrics
        val safeX = (rect.centerX() + Random.nextInt(-6, 7).toFloat()).coerceIn(24f, dm.widthPixels - 24f)
        val safeY = (rect.centerY() + Random.nextInt(-6, 7).toFloat()).coerceIn(70f, dm.heightPixels - 70f)
        val path = Path().apply { moveTo(safeX, safeY) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 70L))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    private suspend fun dispatchTapAwait(x: Float, y: Float): Boolean =
        suspendCancellableCoroutine { cont ->
            val dm = resources.displayMetrics
            val safeX = x.coerceIn(24f, dm.widthPixels - 24f)
            val safeY = y.coerceIn(70f, dm.heightPixels - 70f)
            val path = Path().apply { moveTo(safeX, safeY) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, Random.nextLong(55, 105)))
                .build()

            val accepted = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!accepted && cont.isActive) {
                cont.resume(false)
            }
        }

    private fun swipeVertical(up: Boolean, shortDistance: Boolean = false) {
        val dm = resources.displayMetrics
        val startX = dm.widthPixels * (0.44f + Random.nextFloat() * 0.12f)
        val endX = startX + Random.nextInt(-34, 35)
        val startY = if (up) dm.heightPixels * 0.74f else dm.heightPixels * 0.30f
        val endY = if (up) {
            if (shortDistance) dm.heightPixels * 0.48f else dm.heightPixels * 0.25f
        } else {
            dm.heightPixels * 0.74f
        }

        val path = Path().apply {
            moveTo(startX, startY)
            quadTo(
                (startX + endX) / 2 + Random.nextInt(-25, 26),
                (startY + endY) / 2,
                endX,
                endY
            )
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, Random.nextLong(320, 560)))
            .build()
        dispatchGesture(gesture, null, null)
    }

    private fun swipeHorizontal(left: Boolean) {
        val dm = resources.displayMetrics
        val y = dm.heightPixels * (0.34f + Random.nextFloat() * 0.14f)
        val startX = if (left) dm.widthPixels * 0.80f else dm.widthPixels * 0.20f
        val endX = if (left) dm.widthPixels * 0.20f else dm.widthPixels * 0.80f

        val path = Path().apply {
            moveTo(startX, y)
            lineTo(endX, y + Random.nextInt(-18, 19))
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, Random.nextLong(270, 420)))
            .build()
        dispatchGesture(gesture, null, null)
    }

    private fun computeTreeFingerprint(root: AccessibilityNodeInfo?): String {
        if (root == null) return ""
        val sb = StringBuilder()
        var count = 0
        fun walk(node: AccessibilityNodeInfo) {
            if (count > 35) return
            count++
            node.text?.let { if (it.isNotEmpty()) sb.append(it.take(8)).append("|") }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { walk(it) }
            }
        }
        walk(root)
        return sb.toString()
    }

    private fun updateFloat(status: String) {
        val prefix = if (cycleBrowseCount > 0) "已阅${cycleBrowseCount} · " else ""
        FloatingStatusManager.updateStatus(this, "$prefix$status")
    }

    private fun incrementStat(key: String) {
        val prefs = getSharedPreferences("nurture_cfg", MODE_PRIVATE)
        val current = prefs.getInt(key, 0)
        prefs.edit().putInt(key, current + 1).apply()
    }

    private fun findNodeRecursive(
        node: AccessibilityNodeInfo,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        if (predicate(node)) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeRecursive(child, predicate)
            if (found != null) return found
        }
        return null
    }
}
