package com.example.xhsnurture

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var tvServiceBadge: TextView
    private lateinit var tvPermDesc: TextView
    private lateinit var tvFloatPermDesc: TextView
    private lateinit var btnOpenOverlay: MaterialButton
    private lateinit var tvLiveLog: TextView

    private lateinit var tvStatBrowse: TextView
    private lateinit var tvStatLike: TextView
    private lateinit var tvStatFav: TextView
    private lateinit var tvStatFollow: TextView
    private lateinit var tvStatComment: TextView

    private lateinit var sliderLike: Slider
    private lateinit var sliderFav: Slider
    private lateinit var sliderFollow: Slider
    private lateinit var sliderComment: Slider
    private lateinit var sliderDwell: Slider
    private lateinit var sliderTimer: Slider

    private lateinit var tvLikeValue: TextView
    private lateinit var tvFavValue: TextView
    private lateinit var tvFollowValue: TextView
    private lateinit var tvCommentValue: TextView
    private lateinit var tvDwellValue: TextView
    private lateinit var tvTimerValue: TextView

    private lateinit var switchSkipVideo: MaterialSwitch
    private lateinit var switchKeepAwake: MaterialSwitch

    private lateinit var etApiKey: TextInputEditText
    private lateinit var etKeywords: TextInputEditText
    private lateinit var etBlacklist: TextInputEditText
    private lateinit var etPersona: TextInputEditText
    private lateinit var etBaseUrl: TextInputEditText
    private lateinit var etModelName: TextInputEditText
    private lateinit var etMaxComments: TextInputEditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        loadSavedSettings()
        setupListeners()
    }

    override fun onResume() {
        super.onResume()
        refreshStatusAndStats()
        if (Settings.canDrawOverlays(this) && XhsNurtureService.isRunning) {
            FloatingStatusManager.show(this)
        }
    }

    private fun bindViews() {
        tvServiceBadge = findViewById(R.id.tvServiceBadge)
        tvPermDesc = findViewById(R.id.tvPermDesc)
        tvFloatPermDesc = findViewById(R.id.tvFloatPermDesc)
        btnOpenOverlay = findViewById(R.id.btnOpenOverlay)
        tvLiveLog = findViewById(R.id.tvLiveLog)

        tvStatBrowse = findViewById(R.id.tvStatBrowse)
        tvStatLike = findViewById(R.id.tvStatLike)
        tvStatFav = findViewById(R.id.tvStatFav)
        tvStatFollow = findViewById(R.id.tvStatFollow)
        tvStatComment = findViewById(R.id.tvStatComment)

        sliderLike = findViewById(R.id.sliderLike)
        sliderFav = findViewById(R.id.sliderFav)
        sliderFollow = findViewById(R.id.sliderFollow)
        sliderComment = findViewById(R.id.sliderComment)
        sliderDwell = findViewById(R.id.sliderDwell)
        sliderTimer = findViewById(R.id.sliderTimer)

        tvLikeValue = findViewById(R.id.tvLikeValue)
        tvFavValue = findViewById(R.id.tvFavValue)
        tvFollowValue = findViewById(R.id.tvFollowValue)
        tvCommentValue = findViewById(R.id.tvCommentValue)
        tvDwellValue = findViewById(R.id.tvDwellValue)
        tvTimerValue = findViewById(R.id.tvTimerValue)

        switchSkipVideo = findViewById(R.id.switchSkipVideo)
        switchKeepAwake = findViewById(R.id.switchKeepAwake)

        etApiKey = findViewById(R.id.etApiKey)
        etKeywords = findViewById(R.id.etKeywords)
        etBlacklist = findViewById(R.id.etBlacklist)
        etPersona = findViewById(R.id.etPersona)
        etBaseUrl = findViewById(R.id.etBaseUrl)
        etModelName = findViewById(R.id.etModelName)
        etMaxComments = findViewById(R.id.etMaxComments)
    }

    private fun loadSavedSettings() {
        val prefs = getSharedPreferences("nurture_cfg", MODE_PRIVATE)

        val like = prefs.getInt("like_prob", 40).coerceIn(0, 100)
        val fav = prefs.getInt("fav_prob", 20).coerceIn(0, 100)
        val follow = prefs.getInt("follow_prob", 10).coerceIn(0, 100)
        val comment = prefs.getInt("comment_prob", 20).coerceIn(0, 100)
        val dwell = prefs.getInt("dwell_sec", 10).coerceIn(4, 30)
        val timer = prefs.getInt("timer_min", 45).coerceIn(10, 120)

        sliderLike.value = like.toFloat()
        sliderFav.value = fav.toFloat()
        sliderFollow.value = follow.toFloat()
        sliderComment.value = comment.toFloat()
        sliderDwell.value = dwell.toFloat()
        sliderTimer.value = timer.toFloat()

        tvLikeValue.text = "${like}%"
        tvFavValue.text = "${fav}%"
        tvFollowValue.text = "${follow}%"
        tvCommentValue.text = "${comment}%"
        tvDwellValue.text = "${dwell} 秒"
        tvTimerValue.text = "${timer} 分钟"

        switchSkipVideo.isChecked = prefs.getBoolean("skip_video", false)
        val keepAwake = prefs.getBoolean("keep_awake", true)
        switchKeepAwake.isChecked = keepAwake
        applyKeepAwakeFlag(keepAwake)

        etApiKey.setText(prefs.getString("api_key", ""))
        etKeywords.setText(prefs.getString("keywords", ""))
        etBlacklist.setText(prefs.getString("blacklist", ""))
        etPersona.setText(
            prefs.getString("persona", "你是一个热爱分享日常的普通小红书用户，说话真诚自然、有共鸣感。")
        )
        etBaseUrl.setText(
            prefs.getString("base_url", "https://api.deepseek.com/chat/completions")
        )
        etModelName.setText(prefs.getString("model_name", "deepseek-flash"))
        etMaxComments.setText(prefs.getInt("max_comments", 15).toString())
    }

    private fun setupListeners() {
        sliderLike.addOnChangeListener { _, value, _ -> tvLikeValue.text = "${value.toInt()}%" }
        sliderFav.addOnChangeListener { _, value, _ -> tvFavValue.text = "${value.toInt()}%" }
        sliderFollow.addOnChangeListener { _, value, _ -> tvFollowValue.text = "${value.toInt()}%" }
        sliderComment.addOnChangeListener { _, value, _ -> tvCommentValue.text = "${value.toInt()}%" }
        sliderDwell.addOnChangeListener { _, value, _ -> tvDwellValue.text = "${value.toInt()} 秒" }
        sliderTimer.addOnChangeListener { _, value, _ -> tvTimerValue.text = "${value.toInt()} 分钟" }

        switchSkipVideo.setOnCheckedChangeListener { _, _ -> saveSettings() }
        switchKeepAwake.setOnCheckedChangeListener { _, isChecked ->
            applyKeepAwakeFlag(isChecked)
            saveSettings()
        }

        findViewById<TextView>(R.id.tvPresetSafe).setOnClickListener {
            applyPreset(like = 30f, fav = 15f, follow = 5f, comment = 10f, dwell = 12f, timer = 30f, label = "新号稳健模式")
        }
        findViewById<TextView>(R.id.tvPresetActive).setOnClickListener {
            applyPreset(like = 55f, fav = 30f, follow = 15f, comment = 25f, dwell = 10f, timer = 45f, label = "强标签活跃模式")
        }
        findViewById<TextView>(R.id.tvPresetBrowse).setOnClickListener {
            applyPreset(like = 20f, fav = 10f, follow = 0f, comment = 0f, dwell = 8f, timer = 30f, label = "纯浏览轻互动模式")
        }

        findViewById<TextView>(R.id.tvResetStats).setOnClickListener {
            val prefs = getSharedPreferences("nurture_cfg", MODE_PRIVATE)
            prefs.edit()
                .putInt("stat_browse", 0)
                .putInt("stat_like", 0)
                .putInt("stat_fav", 0)
                .putInt("stat_follow", 0)
                .putInt("stat_comment", 0)
                .apply()
            refreshStatusAndStats()
            Toast.makeText(this, "实时统计已清零", Toast.LENGTH_SHORT).show()
        }

        findViewById<TextView>(R.id.tvClearLogs).setOnClickListener {
            XhsNurtureService.clearLogs()
            tvLiveLog.text = XhsNurtureService.getLogsText()
        }

        findViewById<TextView>(R.id.tvResetDefaults).setOnClickListener {
            applyPreset(like = 40f, fav = 20f, follow = 10f, comment = 20f, dwell = 10f, timer = 45f, label = "默认推荐参数")
        }

        findViewById<TextView>(R.id.tvTestAi).setOnClickListener {
            saveSettings()
            val apiKey = etApiKey.text?.toString()?.trim() ?: ""
            if (apiKey.isBlank()) {
                Toast.makeText(this, "请先填写 API Key", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val tvBtn = it as TextView
            tvBtn.text = "测试连接中..."
            tvBtn.isEnabled = false

            lifecycleScope.launch {
                val reply = AiCommentClient.generateComment(
                    apiKey = apiKey,
                    baseUrl = etBaseUrl.text?.toString()?.trim().orEmpty().ifEmpty { "https://api.deepseek.com/chat/completions" },
                    model = etModelName.text?.toString()?.trim().orEmpty().ifEmpty { "deepseek-flash" },
                    personaPrompt = etPersona.text?.toString()?.trim().orEmpty(),
                    noteContent = "今天周末在家里做了一顿低脂减脂餐，煎鸡胸肉配牛油果沙拉，味道居然意外地很不错！"
                )
                tvBtn.text = "⚡ 测试 AI 接口"
                tvBtn.isEnabled = true

                if (!reply.isNullOrBlank()) {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("AI 接口测试成功")
                        .setMessage("模拟生成的笔记评论：\n\n“$reply”")
                        .setPositiveButton("确定", null)
                        .show()
                } else {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("AI 接口调用失败")
                        .setMessage("请检查 API Key、接口地址或模型名称是否正确，并确认账号余额充足。")
                        .setPositiveButton("知道了", null)
                        .show()
                }
            }
        }

        findViewById<MaterialButton>(R.id.btnOpenAccessibility).setOnClickListener {
            saveSettings()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        btnOpenOverlay.setOnClickListener {
            saveSettings()
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "请在权限列表中允许「显示在其他应用上层」", Toast.LENGTH_LONG).show()
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            } else {
                if (FloatingStatusManager.isShowing()) {
                    FloatingStatusManager.hide(this)
                    btnOpenOverlay.text = "显示悬浮窗"
                    Toast.makeText(this, "悬浮窗已隐藏", Toast.LENGTH_SHORT).show()
                } else {
                    FloatingStatusManager.show(this)
                    btnOpenOverlay.text = "隐藏悬浮窗"
                    Toast.makeText(this, "悬浮智控胶囊已弹出（可自由拖动）", Toast.LENGTH_SHORT).show()
                }
            }
        }

        findViewById<MaterialButton>(R.id.btnStopService).setOnClickListener {
            XhsNurtureService.isRunning = false
            XhsNurtureService.sessionStartTimeMs = 0L
            XhsNurtureService.appendLog("用户手动停止养号引擎")
            FloatingStatusManager.updateStatus(this, "已停止运行")
            refreshStatusAndStats()
            Toast.makeText(this, "已停止自动养号", Toast.LENGTH_SHORT).show()
        }

        findViewById<MaterialButton>(R.id.btnStartAndJump).setOnClickListener {
            saveSettings()
            if (!isAccessibilityEnabled()) {
                Toast.makeText(this, "请先在无障碍设置中开启「XHS智能养号 Pro」", Toast.LENGTH_LONG).show()
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                return@setOnClickListener
            }

            if (Settings.canDrawOverlays(this)) {
                FloatingStatusManager.show(this)
                FloatingStatusManager.updateStatus(this, "正在启动并跳转小红书...")
            } else {
                Toast.makeText(this, "提示：未授予定位/悬浮窗权限，建议先点「显示悬浮窗」开启", Toast.LENGTH_LONG).show()
            }

            XhsNurtureService.sessionStartTimeMs = System.currentTimeMillis()
            XhsNurtureService.isRunning = true
            XhsNurtureService.appendLog("启动养号引擎 → 跳转小红书")
            refreshStatusAndStats()

            val launchIntent = packageManager.getLaunchIntentForPackage("com.xingin.xhs")
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launchIntent)
            } else {
                Toast.makeText(this, "未检测到小红书 App，请手动打开小红书", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun applyPreset(
        like: Float,
        fav: Float,
        follow: Float,
        comment: Float,
        dwell: Float,
        timer: Float,
        label: String
    ) {
        sliderLike.value = like
        sliderFav.value = fav
        sliderFollow.value = follow
        sliderComment.value = comment
        sliderDwell.value = dwell
        sliderTimer.value = timer
        saveSettings()
        Toast.makeText(this, "已切换为「$label」", Toast.LENGTH_SHORT).show()
    }

    private fun applyKeepAwakeFlag(keepAwake: Boolean) {
        if (keepAwake) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun saveSettings() {
        val prefs = getSharedPreferences("nurture_cfg", MODE_PRIVATE)
        prefs.edit()
            .putInt("like_prob", sliderLike.value.toInt())
            .putInt("fav_prob", sliderFav.value.toInt())
            .putInt("follow_prob", sliderFollow.value.toInt())
            .putInt("comment_prob", sliderComment.value.toInt())
            .putInt("dwell_sec", sliderDwell.value.toInt())
            .putInt("timer_min", sliderTimer.value.toInt())
            .putBoolean("skip_video", switchSkipVideo.isChecked)
            .putBoolean("keep_awake", switchKeepAwake.isChecked)
            .putString("api_key", etApiKey.text?.toString()?.trim() ?: "")
            .putString("keywords", etKeywords.text?.toString()?.trim() ?: "")
            .putString("blacklist", etBlacklist.text?.toString()?.trim() ?: "")
            .putString(
                "persona",
                etPersona.text?.toString()?.trim()?.ifEmpty {
                    "你是一个热爱分享日常的普通小红书用户，说话真诚自然、有共鸣感。"
                } ?: ""
            )
            .putString(
                "base_url",
                etBaseUrl.text?.toString()?.trim()?.ifEmpty {
                    "https://api.deepseek.com/chat/completions"
                } ?: "https://api.deepseek.com/chat/completions"
            )
            .putString(
                "model_name",
                etModelName.text?.toString()?.trim()?.ifEmpty { "deepseek-flash" } ?: "deepseek-flash"
            )
            .putInt("max_comments", etMaxComments.text?.toString()?.toIntOrNull() ?: 15)
            .apply()
    }

    private fun refreshStatusAndStats() {
        val enabled = isAccessibilityEnabled()
        tvServiceBadge.text = when {
            !enabled -> "无障碍未开启"
            XhsNurtureService.isRunning -> "● 引擎运行中"
            else -> "● 引擎已就绪"
        }
        tvPermDesc.text = if (enabled) {
            "无障碍服务已激活，可自动识别发现页与返回"
        } else {
            "开启后方可自动识别发现页、点击笔记与返回"
        }

        val overlayEnabled = Settings.canDrawOverlays(this)
        if (overlayEnabled) {
            btnOpenOverlay.text = if (FloatingStatusManager.isShowing()) "隐藏悬浮窗" else "显示悬浮窗"
            tvFloatPermDesc.text = "悬浮权限已就绪，点击右侧按钮可随时预览/切换悬浮窗"
        } else {
            btnOpenOverlay.text = "开启悬浮窗"
            tvFloatPermDesc.text = "未开启悬浮权限：点击右侧去系统设置开启「显示在其他应用上层」"
        }

        val prefs = getSharedPreferences("nurture_cfg", MODE_PRIVATE)
        tvStatBrowse.text = prefs.getInt("stat_browse", 0).toString()
        tvStatLike.text = prefs.getInt("stat_like", 0).toString()
        tvStatFav.text = prefs.getInt("stat_fav", 0).toString()
        tvStatFollow.text = prefs.getInt("stat_follow", 0).toString()
        tvStatComment.text = prefs.getInt("stat_comment", 0).toString()

        tvLiveLog.text = XhsNurtureService.getLogsText()
    }

    private fun isAccessibilityEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val enabledServices = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_GENERIC)
        return enabledServices.any {
            it.resolveInfo?.serviceInfo?.packageName == packageName
        }
    }
}
