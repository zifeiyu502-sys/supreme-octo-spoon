package com.example.xhsnurture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import kotlin.math.abs

object FloatingStatusManager {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var floatView: View? = null
    private var tvStatus: TextView? = null
    private var tvSkip: TextView? = null
    private var tvToggle: TextView? = null
    private var tvFold: TextView? = null
    private var viewDot: View? = null
    private var isFolded = false
    private var lastText = "智控悬浮窗已就绪"

    fun isShowing(): Boolean = floatView != null

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    fun show(context: Context) {
        val appCtx = context.applicationContext
        mainHandler.post {
            if (floatView != null) {
                refreshVisuals()
                return@post
            }
            if (!Settings.canDrawOverlays(appCtx)) return@post

            try {
                val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val view = LayoutInflater.from(appCtx).inflate(R.layout.layout_floating_status, null)
                tvStatus = view.findViewById(R.id.tvFloatStatus)
                tvSkip = view.findViewById(R.id.tvFloatSkip)
                tvToggle = view.findViewById(R.id.tvFloatToggle)
                tvFold = view.findViewById(R.id.tvFloatFold)
                viewDot = view.findViewById(R.id.viewDot)

                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = 24
                    y = 140
                }

                var initialX = 0
                var initialY = 0
                var initialTouchX = 0f
                var initialTouchY = 0f
                var moved = false

                view.setOnTouchListener { _, event ->
                    when (event.action) {
                        MotionEvent.ACTION_DOWN -> {
                            initialX = params.x
                            initialY = params.y
                            initialTouchX = event.rawX
                            initialTouchY = event.rawY
                            moved = false
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = (event.rawX - initialTouchX).toInt()
                            val dy = (event.rawY - initialTouchY).toInt()
                            if (abs(dx) > 6 || abs(dy) > 6) moved = true
                            params.x = initialX + dx
                            params.y = initialY + dy
                            try {
                                wm.updateViewLayout(view, params)
                            } catch (_: Exception) {
                            }
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            if (!moved && isFolded) {
                                isFolded = false
                                refreshVisuals()
                            }
                            true
                        }
                        else -> false
                    }
                }

                tvSkip?.setOnClickListener {
                    XhsNurtureService.skipCurrentRequested = true
                    updateStatus(appCtx, "已触发跳过 → 返回发现页...")
                }

                tvToggle?.setOnClickListener {
                    XhsNurtureService.isRunning = !XhsNurtureService.isRunning
                    if (XhsNurtureService.isRunning) {
                        if (XhsNurtureService.sessionStartTimeMs == 0L) {
                            XhsNurtureService.sessionStartTimeMs = System.currentTimeMillis()
                        }
                        updateStatus(appCtx, "已恢复运行，扫描发现页...")
                    } else {
                        updateStatus(appCtx, "已暂停（点击继续恢复）")
                    }
                }

                tvFold?.setOnClickListener {
                    isFolded = !isFolded
                    refreshVisuals()
                }

                wm.addView(view, params)
                floatView = view
                refreshVisuals()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun updateStatus(context: Context, text: String) {
        lastText = text
        val appCtx = context.applicationContext
        mainHandler.post {
            if (floatView == null && Settings.canDrawOverlays(appCtx)) {
                show(appCtx)
            }
            refreshVisuals()
        }
    }

    private fun refreshVisuals() {
        val running = XhsNurtureService.isRunning
        tvStatus?.text = lastText
        tvToggle?.text = if (running) "暂停" else "继续"
        viewDot?.backgroundTintList = android.content.res.ColorStateList.valueOf(
            if (running) 0xFF10B981.toInt() else 0xFFF59E0B.toInt()
        )

        if (isFolded) {
            tvStatus?.visibility = View.GONE
            tvSkip?.visibility = View.GONE
            tvToggle?.visibility = View.GONE
            tvFold?.text = "▶"
        } else {
            tvStatus?.visibility = View.VISIBLE
            tvSkip?.visibility = View.VISIBLE
            tvToggle?.visibility = View.VISIBLE
            tvFold?.text = "◀"
        }
    }

    fun hide(context: Context) {
        val appCtx = context.applicationContext
        mainHandler.post {
            try {
                val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                floatView?.let { wm.removeView(it) }
            } catch (_: Exception) {
            } finally {
                floatView = null
                tvStatus = null
                tvSkip = null
                tvToggle = null
                tvFold = null
                viewDot = null
            }
        }
    }
}
