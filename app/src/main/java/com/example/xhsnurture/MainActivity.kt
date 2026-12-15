package com.example.xhsnurture

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.xhsnurture.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var floatingManager: FloatingStatusManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        floatingManager = FloatingStatusManager(applicationContext)

        bindSavedConfig()
        setupListeners()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionIndicators()
    }

    private fun bindSavedConfig() {
        val config = NurtureConfig.load(this)

        binding.sliderMaxNotes.value = config.maxNotes.coerceIn(5, 150).toFloat()
        binding.tvMaxNotesValue.text = "${config.maxNotes} 篇"

        binding.sliderDwellSeconds.value = config.dwellSeconds.coerceIn(3, 30).toFloat()
        binding.tvDwellValue.text = "${config.dwellSeconds} 秒"

        binding.sliderLikeProb.value = config.likeProbability.coerceIn(0, 100).toFloat()
        binding.tvLikeProbValue.text = "${config.likeProbability}%"

        binding.sliderCollectProb.value = config.collectProbability.coerceIn(0, 100).toFloat()
        binding.tvCollectProbValue.text = "${config.collectProbability}%"

        binding.sliderFollowProb.value = config.followProbability.coerceIn(0, 50).toFloat()
        binding.tvFollowProbValue.text = "${config.followProbability}%"

        binding.sliderCommentProb.value = config.commentProbability.coerceIn(0, 80).toFloat()
        binding.tvCommentProbValue.text = "${config.commentProbability}%"

        binding.etApiUrl.setText(config.apiUrl)
        binding.etApiKey.setText(config.apiKey)
        binding.etModelName.setText(config.modelName)
        binding.etKeywords.setText(config.keywords)
    }

    private fun setupListeners() {
        binding.btnAccessibilitySettings.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.btnOverlaySettings.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        binding.sliderMaxNotes.addOnChangeListener { _, value, _ ->
            binding.tvMaxNotesValue.text = "${value.toInt()} 篇"
        }

        binding.sliderDwellSeconds.addOnChangeListener { _, value, _ ->
            binding.tvDwellValue.text = "${value.toInt()} 秒"
        }

        binding.sliderLikeProb.addOnChangeListener { _, value, _ ->
            binding.tvLikeProbValue.text = "${value.toInt()}%"
        }

        binding.sliderCollectProb.addOnChangeListener { _, value, _ ->
            binding.tvCollectProbValue.text = "${value.toInt()}%"
        }

        binding.sliderFollowProb.addOnChangeListener { _, value, _ ->
            binding.tvFollowProbValue.text = "${value.toInt()}%"
        }

        binding.sliderCommentProb.addOnChangeListener { _, value, _ ->
            binding.tvCommentProbValue.text = "${value.toInt()}%"
        }

        binding.btnToggleOverlayOnly.setOnClickListener {
            val config = collectCurrentConfig()
            NurtureConfig.save(this, config)
            if (floatingManager.isShowing) {
                floatingManager.hide()
                Toast.makeText(this, "已隐藏悬浮窗", Toast.LENGTH_SHORT).show()
            } else {
                if (!Settings.canDrawOverlays(this)) {
                    Toast.makeText(this, "请先授予悬浮窗权限", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                floatingManager.show()
            }
        }

        binding.btnSaveAndLaunch.setOnClickListener {
            val config = collectCurrentConfig()
            NurtureConfig.save(this, config)

            if (!isAccessibilityServiceEnabled()) {
                Toast.makeText(this, "请先在系统设置中开启“XHS智能养号无障碍助手”", Toast.LENGTH_LONG).show()
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                return@setOnClickListener
            }

            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "请先授予悬浮窗权限以显示控制面板", Toast.LENGTH_LONG).show()
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
                return@setOnClickListener
            }

            floatingManager.show()
            NurtureState.setRunning(true, config.maxNotes)

            val launchIntent = packageManager.getLaunchIntentForPackage(XhsNurtureService.XHS_PACKAGE)
            if (launchIntent != null) {
                startActivity(launchIntent)
            } else {
                Toast.makeText(this, "配置已保存，悬浮窗已就绪，请手动打开小红书", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun collectCurrentConfig(): NurtureConfig {
        return NurtureConfig(
            maxNotes = binding.sliderMaxNotes.value.toInt(),
            dwellSeconds = binding.sliderDwellSeconds.value.toInt(),
            likeProbability = binding.sliderLikeProb.value.toInt(),
            collectProbability = binding.sliderCollectProb.value.toInt(),
            followProbability = binding.sliderFollowProb.value.toInt(),
            commentProbability = binding.sliderCommentProb.value.toInt(),
            apiUrl = binding.etApiUrl.text?.toString()?.trim()
                .takeUnless { it.isNullOrEmpty() }
                ?: "https://api.openai.com/v1/chat/completions",
            apiKey = binding.etApiKey.text?.toString()?.trim().orEmpty(),
            modelName = binding.etModelName.text?.toString()?.trim()
                .takeUnless { it.isNullOrEmpty() }
                ?: "gpt-4o-mini",
            keywords = binding.etKeywords.text?.toString()?.trim().orEmpty()
        )
    }

    private fun refreshPermissionIndicators() {
        val accEnabled = isAccessibilityServiceEnabled()
        if (accEnabled) {
            binding.tvAccessibilityStatus.text = "已开启（服务运行正常）"
            binding.tvAccessibilityStatus.setTextColor(
                ContextCompat.getColor(this, R.color.status_ok_text)
            )
        } else {
            binding.tvAccessibilityStatus.text = "未开启（点击右侧前往开启）"
            binding.tvAccessibilityStatus.setTextColor(
                ContextCompat.getColor(this, R.color.status_warn_text)
            )
        }

        val overlayEnabled = Settings.canDrawOverlays(this)
        if (overlayEnabled) {
            binding.tvOverlayStatus.text = "已授权（悬浮控制面板可用）"
            binding.tvOverlayStatus.setTextColor(
                ContextCompat.getColor(this, R.color.status_ok_text)
            )
        } else {
            binding.tvOverlayStatus.text = "未授权（用于显示养号实时状态）"
            binding.tvOverlayStatus.setTextColor(
                ContextCompat.getColor(this, R.color.status_warn_text)
            )
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        if (XhsNurtureService.instance != null) return true
        val expectedComponent = ComponentName(this, XhsNurtureService::class.java).flattenToString()
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabledServices)
        while (splitter.hasNext()) {
            val componentName = splitter.next()
            if (componentName.equals(expectedComponent, ignoreCase = true)) {
                return true
            }
        }
        return false
    }
}
