package com.example.xhsnurture

import android.content.Context

data class NurtureConfig(
    val maxNotes: Int = 30,
    val dwellSeconds: Int = 8,
    val likeProbability: Int = 35,
    val collectProbability: Int = 15,
    val followProbability: Int = 5,
    val commentProbability: Int = 10,
    val apiUrl: String = "https://api.openai.com/v1/chat/completions",
    val apiKey: String = "",
    val modelName: String = "gpt-4o-mini",
    val keywords: String = ""
) {
    fun keywordList(): List<String> {
        return keywords.split(",", "，", " ")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    companion object {
        private const val PREF_NAME = "xhs_nurture_prefs"

        fun load(context: Context): NurtureConfig {
            val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            return NurtureConfig(
                maxNotes = sp.getInt("maxNotes", 30),
                dwellSeconds = sp.getInt("dwellSeconds", 8),
                likeProbability = sp.getInt("likeProbability", 35),
                collectProbability = sp.getInt("collectProbability", 15),
                followProbability = sp.getInt("followProbability", 5),
                commentProbability = sp.getInt("commentProbability", 10),
                apiUrl = sp.getString("apiUrl", "https://api.openai.com/v1/chat/completions")
                    ?: "https://api.openai.com/v1/chat/completions",
                apiKey = sp.getString("apiKey", "") ?: "",
                modelName = sp.getString("modelName", "gpt-4o-mini") ?: "gpt-4o-mini",
                keywords = sp.getString("keywords", "") ?: ""
            )
        }

        fun save(context: Context, config: NurtureConfig) {
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt("maxNotes", config.maxNotes)
                .putInt("dwellSeconds", config.dwellSeconds)
                .putInt("likeProbability", config.likeProbability)
                .putInt("collectProbability", config.collectProbability)
                .putInt("followProbability", config.followProbability)
                .putInt("commentProbability", config.commentProbability)
                .putString("apiUrl", config.apiUrl)
                .putString("apiKey", config.apiKey)
                .putString("modelName", config.modelName)
                .putString("keywords", config.keywords)
                .apply()
        }
    }
}
