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
    }

    private enum class ScreenState {
        DISCOVER_FEED,      // 首页 -> 发现页
        OTHER_HOME_TAB,     // 首页 -> 关注/同城/购物/消息/我
        USER_PROFILE,       // 个人主页（必须立即返回发现页）
        NOTE_DETAIL,        // 图文或标准视频笔记详情页
        FULLSCREEN_VIDEO,   // 全屏视频流详情页（严禁左滑，否则会滑进个人主页！）
        LIVE_STREAM,        // 直播间
        POPUP_DIALOG,       // 弹窗/广告遮罩
        OTHER_PAGE          // 搜索/商品/H5等其他子页
    }

    /**
     * Error-diffusion quota sampler:
     * Combines organic jitter with cumulative probability tracking so actual action rates
     * closely match the user's configured percentages even in short 10-20 note sessions.
     */
    private class PrecisionProbabilitySampler {
        private var credit = 0.0
        private var lastConfiguredProb = -1

        fun shouldTrigger(probPercent: Int): Boolean {
            val clamped = probPercent.coerceIn(0, 100)
            if (clamped != lastConfiguredProb) {
                // Start with a random initial phase [0.0, 0.75) so first action isn't deterministic
                credit = Random.nextDouble(0.0, 0.75)
                lastConfiguredProb = clamped
            }
            if (clamped <= 0) return false
            if (clamped >= 100) return true

            val p = clamped / 100.0
            credit += p
            // Jittered threshold around 1.0 keeps timing unpredictable while preserving exact long-run ratio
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
        val titleText: String
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var workerJob: Job? = null
    private var floatingManager: FloatingStatusManager? = null

    private val likeSampler = PrecisionProbabilitySampler()
    private val favSampler = PrecisionProbabilitySampler()
    private val followSampler = PrecisionProbabilitySampler()
    private val commentSampler = PrecisionProbabilitySampler()

    private var dailyCommentCount = 0
    private var dailyFollowCount = 0
    private var cycleBrowseCount = 0
    private var stuckCount = 0
    private var consecutiveTapFailures = 0
    private var lastTreeFingerprint = ""
    private var sameTreeRepeatCount = 0

    override fun onServiceConnected() {
        super.onServiceConnected()
        floatingManager = FloatingStatusManager(this)
        startLoopIfNeeded()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (isRunning && (workerJob == null || workerJob?.isActive == false)) {
            startLoopIfNeeded()
        }
    }

    override fun onInterrupt() {
        workerJob?.cancel()
        floatingManager?.hide()
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        floatingManager?.hide()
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

    private suspend fun runSingleCycle() {
        val prefs = getSharedPreferences("nurture_cfg", MODE_PRIVATE)

        // Auto-stop timer check
        val timerMinutes = prefs.getInt("timer_min", 45).coerceIn(10, 120)
        if (sessionStartTimeMs > 0L) {
            val elapsedMin = (System.currentTimeMillis() - sessionStartTimeMs) / 60_000L
            if (elapsedMin >= timerMinutes) {
                isRunning = false
                updateFloat("已达定时 ${timerMinutes} 分钟，自动停机")
                return
            }
        }

        val root = rootInActiveWindow
        val pkg = root?.packageName?.toString() ?: ""

        if (pkg != "com.xingin.xhs") {
            if (pkg == packageName) {
                floatingManager?.hide()
            } else {
                updateFloat("等待切入小红书...")
            }
            delay(1100)
            return
        }

        // Watchdog for frozen UI / loading spinner
        val fingerprint = computeTreeFingerprint(root)
        if (fingerprint == lastTreeFingerprint && fingerprint.isNotEmpty()) {
            sameTreeRepeatCount++
        } else {
            lastTreeFingerprint = fingerprint
            sameTreeRepeatCount = 0
        }

        if (sameTreeRepeatCount >= 4) {
            updateFloat("检测到界面停滞，重置导航...")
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
                updateFloat("个人主页 → 自动返回发现页")
                navigateBackToDiscover()
            }

            ScreenState.LIVE_STREAM -> {
                stuckCount++
                updateFloat("直播间 → 自动退出返回")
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
            updateFloat("执行防卡死归位...")
            stuckCount = 0
            recoverFromStuck()
        }
    }

    private fun detectScreenState(root: AccessibilityNodeInfo): ScreenState {
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels

        var hasPopupBtn = false
        var hasProfileMarker = false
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

            // 2. Personal Profile markers
            if (text.isNotEmpty() || desc.isNotEmpty()) {
                val combined = "$text $desc"
                if (combined.contains("小红书号") ||
                    combined.contains("获赞与收藏") ||
                    combined.contains("编辑资料") ||
                    combined.contains("发私信") ||
                    combined.contains("他的笔记") ||
                    combined.contains("她的笔记") ||
                    combined.contains("TA的笔记")
                ) {
                    hasProfileMarker = true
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

        if (hasLargeVideoSurface && !hasCommentInputBar) {
            return ScreenState.FULLSCREEN_VIDEO
        }
        if (hasCommentInputBar || hasLargeVideoSurface) {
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
        val root = rootInActiveWindow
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

        val afterRoot = rootInActiveWindow ?: return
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
            val r = rootInActiveWindow
            if (r != null && detectScreenState(r) == ScreenState.DISCOVER_FEED) return
            performGlobalAction(GLOBAL_ACTION_BACK)
            delay(800)
        }
        val root = rootInActiveWindow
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
     * Discover Feed browsing & reliable note entry:
     * 1. Waits for scroll inertia to settle before tapping so the tap isn't swallowed by deceleration.
     * 2. Uses awaiting gesture completion + fallback ACTION_CLICK + immediate retry on another card
     *    before ever scrolling away, eliminating "didn't click / skipped without opening" issues.
     */
    private suspend fun browseAndEnterFromDiscoverFeed(prefs: android.content.SharedPreferences) {
        updateFloat("发现页：拟人浏览推荐流...")
        delay(Random.nextLong(1300, 2400))

        // Scroll feed ~45% of the time (or if previous tap failed twice)
        if (consecutiveTapFailures >= 2 || Random.nextInt(100) < 45) {
            consecutiveTapFailures = 0
            swipeVertical(up = true)
            // Wait long enough for RecyclerView scroll inertia to completely stop!
            delay(Random.nextLong(1600, 2500))
        }

        val keywordsRaw = prefs.getString("keywords", "") ?: ""
        val keywords = keywordsRaw.split(",", "，", " ", "\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val cards = findDistinctWaterfallCards()
        if (cards.isEmpty()) {
            updateFloat("未检测到笔记卡片，向下滑动...")
            swipeVertical(up = true)
            delay(1500)
            return
        }

        // Prefer keyword-matched cards if user configured vertical tags
        val matchedCards = if (keywords.isNotEmpty()) {
            cards.filter { card -> keywords.any { kw -> card.titleText.contains(kw, ignoreCase = true) } }
        } else {
            emptyList()
        }

        val candidatePool = if (matchedCards.isNotEmpty()) matchedCards else cards
        val chosen = candidatePool.random()

        updateFloat("点击进入：${chosen.titleText.take(10).ifEmpty { "推荐笔记" }}...")
        val entered = attemptEnterCard(chosen)

        if (!entered && candidatePool.size > 1) {
            // Immediately try a second distinct card on screen without scrolling away!
            val backup = candidatePool.firstOrNull { it.rect != chosen.rect }
            if (backup != null) {
                updateFloat("重试点击另一篇笔记...")
                attemptEnterCard(backup)
            }
        }

        // Check resulting screen state
        val afterRoot = rootInActiveWindow ?: return
        when (detectScreenState(afterRoot)) {
            ScreenState.NOTE_DETAIL, ScreenState.FULLSCREEN_VIDEO -> {
                consecutiveTapFailures = 0
            }
            ScreenState.USER_PROFILE -> {
                consecutiveTapFailures++
                updateFloat("误入个人主页 → 立即返回")
                navigateBackToDiscover()
            }
            ScreenState.LIVE_STREAM -> {
                consecutiveTapFailures++
                updateFloat("误入直播间 → 立即退出")
                navigateBackToDiscover()
            }
            ScreenState.DISCOVER_FEED -> {
                consecutiveTapFailures++
                updateFloat("未打开详情，滑动刷新列表...")
                swipeVertical(up = true)
                delay(1500)
            }
            else -> {
                consecutiveTapFailures++
                navigateBackToDiscover()
            }
        }
    }

    /**
     * Tries gesture tap on the card's upper cover center (awaiting onCompleted),
     * and if the screen hasn't transitioned after 1.6s, falls back to node ACTION_CLICK.
     */
    private suspend fun attemptEnterCard(card: WaterfallCard): Boolean {
        val tapX = card.rect.left + card.rect.width() * (0.34f + Random.nextFloat() * 0.32f)
        val tapY = card.rect.top + card.rect.height() * (0.24f + Random.nextFloat() * 0.26f)
        dispatchTapAwait(tapX, tapY)

        delay(Random.nextLong(1700, 2400))
        val r1 = rootInActiveWindow ?: return false
        if (detectScreenState(r1) != ScreenState.DISCOVER_FEED) {
            return true
        }

        // Fallback: try accessibility ACTION_CLICK on the card node or its clickable ancestor
        var clickableNode: AccessibilityNodeInfo? = card.node
        while (clickableNode != null && !clickableNode.isClickable) {
            clickableNode = clickableNode.parent
        }
        if (clickableNode != null && clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            delay(Random.nextLong(1600, 2200))
            val r2 = rootInActiveWindow ?: return false
            return detectScreenState(r2) != ScreenState.DISCOVER_FEED
        }

        return false
    }

    /**
     * Inside Note Detail (Image/Text or Video):
     * - Strictly detects Video notes so we NEVER swipe horizontally on videos (which triggers User Profile!).
     * - On Image notes, checks slide indicator (e.g., 1/4) and verifies screen state after swiping.
     * - Uses PrecisionProbabilitySampler for accurate Like / Collect / Follow / AI Comment rates.
     */
    private suspend fun processCurrentNoteDetail(prefs: android.content.SharedPreferences) {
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

        incrementStat("stat_browse")
        cycleBrowseCount++

        val root = rootInActiveWindow ?: return
        val screenState = detectScreenState(root)
        val isVideo = (screenState == ScreenState.FULLSCREEN_VIDEO) || detectVideoContent(root)

        if (isVideo) {
            // VIDEO MODE: NEVER swipe horizontally (swiping left on XHS video opens Author Profile!)
            val watchSec = ((dwellSeconds * (0.80f + Random.nextFloat() * 0.50f)).toInt()).coerceIn(5, 32)
            updateFloat("观看视频笔记 (${watchSec}s · 防误划保护)...")
            val chunks = (watchSec / 2).coerceAtLeast(2)
            repeat(chunks) {
                if (!isRunning) return
                delay(2000L)
            }
        } else {
            // IMAGE / TEXT MODE: Detect image count (e.g. "1/5") to avoid overshooting last slide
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
                    if (!isRunning) return
                    updateFloat("浏览图文 (${idx}/$swipeTimes)...")
                    swipeHorizontal(left = true)
                    delay(perSlideMs)

                    // Safety check: if a horizontal swipe accidentally entered User Profile, abort & go back!
                    val checkRoot = rootInActiveWindow
                    if (checkRoot != null && detectScreenState(checkRoot) == ScreenState.USER_PROFILE) {
                        updateFloat("检测到划入主页 → 立即返回发现页")
                        navigateBackToDiscover()
                        return
                    }
                }
            } else {
                updateFloat("阅读单图长文笔记...")
                delay(perSlideMs)
            }

            // Scroll down slightly inside note detail to read body text & comments
            updateFloat("阅读正文与评论区...")
            swipeVertical(up = true, shortDistance = true)
            delay(Random.nextLong(1200, 2200))
        }

        // Re-verify we are still inside a Note Detail before interacting
        val currentRoot = rootInActiveWindow ?: return
        val currentState = detectScreenState(currentRoot)
        if (currentState != ScreenState.NOTE_DETAIL && currentState != ScreenState.FULLSCREEN_VIDEO) {
            navigateBackToDiscover()
            return
        }

        val isFullScreenVideo = (currentState == ScreenState.FULLSCREEN_VIDEO)
        val noteText = extractReadableText(currentRoot)

        // 1. Precision Like
        if (likeSampler.shouldTrigger(likeProb)) {
            if (performLikeAction(isFullScreenVideo)) {
                incrementStat("stat_like")
                updateFloat("已精准点赞 ❤️")
                delay(Random.nextLong(650, 1250))
            }
        }

        // 2. Precision Collect
        if (favSampler.shouldTrigger(favProb)) {
            if (performCollectAction(isFullScreenVideo)) {
                incrementStat("stat_fav")
                updateFloat("已精准收藏 ⭐")
                delay(Random.nextLong(650, 1250))
            }
        }

        // 3. Precision Follow
        if (dailyFollowCount < 12 && followSampler.shouldTrigger(followProb)) {
            if (performFollowAction(isFullScreenVideo)) {
                dailyFollowCount++
                incrementStat("stat_follow")
                updateFloat("已关注作者 ➕")
                delay(Random.nextLong(750, 1400))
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
                    updateFloat("AI 评论已发送 💬")
                }
                delay(Random.nextLong(1300, 2200))
            }
        }

        // Exit back to Discover Feed
        updateFloat("返回发现页继续浏览...")
        exitNoteDetailToDiscover()

        // Anti-risk rest break every 8 notes
        if (cycleBrowseCount % 8 == 0) {
            val restSec = Random.nextInt(5, 11)
            updateFloat("拟人小憩 ${restSec} 秒防风控...")
            delay(restSec * 1000L)
        }
    }

    /**
     * Multi-signal video detector covering full-screen videos, 16:9 / 4:3 inline videos,
     * and video player UI controls so we never mistake a video note for an image carousel.
     */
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

    /**
     * Parses top-right carousel indicator like "1/5" or "1/9" on image notes.
     */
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

    /**
     * Region-constrained Like button clicker (bottom bar on standard note, right action rail on fullscreen video)
     */
    private suspend fun performLikeAction(isFullScreenVideo: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false
        val dm = resources.displayMetrics
        val target = findNodeRecursive(root) { node ->
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val inRegion = if (isFullScreenVideo) {
                rect.left > dm.widthPixels * 0.75f && rect.top > dm.heightPixels * 0.35f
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

    /**
     * Region-constrained Collect button clicker
     */
    private suspend fun performCollectAction(isFullScreenVideo: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false
        val dm = resources.displayMetrics
        val target = findNodeRecursive(root) { node ->
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val inRegion = if (isFullScreenVideo) {
                rect.left > dm.widthPixels * 0.75f && rect.top > dm.heightPixels * 0.45f
            } else {
                rect.top > dm.heightPixels * 0.82f
            }
            if (!inRegion) return@findNodeRecursive false
            val combined = "${node.text ?: ""} ${node.contentDescription ?: ""}"
            combined.contains("收藏") && !combined.contains("已收藏") && !combined.contains("取消")
        } ?: return false

        return clickNodeOrGesture(target)
    }

    /**
     * Region-constrained Follow button clicker (top author bar on standard note, or author area on video)
     */
    private suspend fun performFollowAction(isFullScreenVideo: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false
        val dm = resources.displayMetrics
        val target = findNodeRecursive(root) { node ->
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val inRegion = if (isFullScreenVideo) {
                rect.top > dm.heightPixels * 0.55f || rect.top < dm.heightPixels * 0.16f
            } else {
                rect.top < dm.heightPixels * 0.16f
            }
            if (!inRegion) return@findNodeRecursive false
            node.text?.toString()?.trim() == "关注"
        } ?: return false

        return clickNodeOrGesture(target)
    }

    private suspend fun exitNoteDetailToDiscover() {
        repeat(3) { attempt ->
            val root = rootInActiveWindow ?: return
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
                val r2 = rootInActiveWindow ?: return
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

    private fun findDistinctWaterfallCards(): List<WaterfallCard> {
        val root = rootInActiveWindow ?: return emptyList()
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels

        val minCardW = (screenW * 0.36f).toInt()
        val maxCardW = (screenW * 0.56f).toInt()
        val minCardH = (screenH * 0.16f).toInt()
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
                    rawCards.add(WaterfallCard(Rect(rect), node, subText))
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
        val root = rootInActiveWindow ?: return false
        val trigger = findNodeRecursive(root) { node ->
            val combined = "${node.text ?: ""} ${node.contentDescription ?: ""}"
            combined.contains("说点什么") || combined.contains("写评论") ||
                combined.contains("友善评论") || combined.contains("发条评论") ||
                (node.contentDescription?.toString()?.contains("评论") == true && node.isClickable)
        } ?: return false

        if (!clickNodeOrGesture(trigger)) return false
        delay(Random.nextLong(1100, 1700))

        val editRoot = rootInActiveWindow ?: return false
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

        val sendRoot = rootInActiveWindow ?: return false
        val sendBtn = findNodeRecursive(sendRoot) { it.text?.toString()?.trim() == "发送" }
        val sent = if (sendBtn != null) clickNodeOrGesture(sendBtn) else false
        delay(Random.nextLong(650, 1100))

        val afterRoot = rootInActiveWindow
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
        val x = rect.centerX() + Random.nextInt(-8, 9).toFloat()
        val y = rect.centerY() + Random.nextInt(-8, 9).toFloat()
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
        floatingManager?.updateStatus(status)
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
