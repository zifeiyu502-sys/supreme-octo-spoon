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

class FloatingStatusManager(private val context: Context) {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var floatView: View? = null
    private var tvStatus: TextView? = null
    private var tvToggle: TextView? = null
    private var viewDot: View? = null

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    fun show() {
        mainHandler.post {
            if (floatView != null) return@post
            if (!Settings.canDrawOverlays(context)) return@post

            try {
                val view = LayoutInflater.from(context).inflate(R.layout.layout_floating_status, null)
                tvStatus = view.findViewById(R.id.tvFloatStatus)
                tvToggle = view.findViewById(R.id.tvFloatToggle)
                viewDot = view.findViewById(R.id.viewDot)

                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = 24
                    y = 135
                }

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
                            windowManager.updateViewLayout(view, params)
                            true
                        }
                        else -> false
                    }
                }

                tvToggle?.setOnClickListener {
                    XhsNurtureService.isRunning = !XhsNurtureService.isRunning
                    if (XhsNurtureService.isRunning) {
                        XhsNurtureService.sessionStartTimeMs = System.currentTimeMillis()
                        updateStatus("已恢复运行，扫描发现页...")
                    } else {
                        updateStatus("已暂停（点击右侧继续）")
                    }
                }

                windowManager.addView(view, params)
                floatView = view
                refreshToggleVisual()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun updateStatus(text: String) {
        mainHandler.post {
            if (floatView == null && Settings.canDrawOverlays(context)) {
                show()
            }
            tvStatus?.text = text
            refreshToggleVisual()
        }
    }

    private fun refreshToggleVisual() {
        val running = XhsNurtureService.isRunning
        tvToggle?.text = if (running) "暂停" else "继续"
        viewDot?.backgroundTintList = android.content.res.ColorStateList.valueOf(
            if (running) 0xFF10B981.toInt() else 0xFFF59E0B.toInt()
        )
    }

    fun hide() {
        mainHandler.post {
            try {
                floatView?.let { windowManager.removeView(it) }
            } catch (_: Exception) {
            } finally {
                floatView = null
                tvStatus = null
                tvToggle = null
                viewDot = null
            }
        }
    }
}
