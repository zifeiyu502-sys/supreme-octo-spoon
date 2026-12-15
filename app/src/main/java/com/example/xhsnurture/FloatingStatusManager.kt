package com.example.xhsnurture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class FloatingStatusManager(private val context: Context) {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var floatingView: View? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateJob: Job? = null

    val isShowing: Boolean
        get() = floatingView != null

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    fun show(): Boolean {
        if (floatingView != null) return true
        if (!Settings.canDrawOverlays(context)) return false

        val view = LayoutInflater.from(context).inflate(R.layout.layout_floating_status, null)

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 36
            y = 220
        }

        val dotView = view.findViewById<View>(R.id.viewStatusDot)
        val tvTitle = view.findViewById<TextView>(R.id.tvFloatTitle)
        val tvAction = view.findViewById<TextView>(R.id.tvFloatAction)
        val tvStats = view.findViewById<TextView>(R.id.tvFloatStats)
        val btnStartPause = view.findViewById<TextView>(R.id.btnFloatStartPause)
        val btnReset = view.findViewById<TextView>(R.id.btnFloatReset)
        val btnClose = view.findViewById<TextView>(R.id.btnFloatClose)

        btnStartPause.setOnClickListener {
            val config = NurtureConfig.load(context)
            val nextState = !NurtureState.snapshot.value.isRunning
            NurtureState.setRunning(nextState, config.maxNotes)
        }

        btnReset.setOnClickListener {
            val config = NurtureConfig.load(context)
            NurtureState.reset(config.maxNotes)
        }

        btnClose.setOnClickListener {
            val config = NurtureConfig.load(context)
            NurtureState.setRunning(false, config.maxNotes)
            hide()
        }

        // 支持拖动悬浮窗位置
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX - initialTouchX).toInt()
                    params.y = initialY + (event.rawY - initialTouchY).toInt()
                    try {
                        windowManager.updateViewLayout(view, params)
                    } catch (_: Exception) {
                    }
                    true
                }
                else -> false
            }
        }

        return try {
            windowManager.addView(view, params)
            floatingView = view

            stateJob?.cancel()
            stateJob = scope.launch {
                NurtureState.snapshot.collectLatest { snap ->
                    tvTitle.text = snap.statusTitle
                    tvAction.text = snap.currentAction
                    tvStats.text =
                        "浏览 ${snap.browsedCount}/${snap.targetCount} | 赞 ${snap.likedCount} | 藏 ${snap.collectedCount} | 评 ${snap.commentedCount}"
                    if (snap.isRunning) {
                        dotView.setBackgroundColor(Color.parseColor("#00E676"))
                        btnStartPause.text = "暂停运行"
                        btnStartPause.setBackgroundColor(Color.parseColor("#F59E0B"))
                    } else {
                        dotView.setBackgroundColor(Color.parseColor("#FF5252"))
                        btnStartPause.text = "开始运行"
                        btnStartPause.setBackgroundColor(Color.parseColor("#FF2442"))
                    }
                }
            }
            true
        } catch (_: Exception) {
            floatingView = null
            false
        }
    }

    fun hide() {
        stateJob?.cancel()
        stateJob = null
        val view = floatingView ?: return
        try {
            windowManager.removeView(view)
        } catch (_: Exception) {
        } finally {
            floatingView = null
        }
    }
}
