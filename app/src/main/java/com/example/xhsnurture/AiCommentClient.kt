package com.example.xhsnurture

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object AiCommentClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    suspend fun generateComment(
        apiKey: String,
        baseUrl: String = "https://api.deepseek.com/chat/completions",
        model: String = "deepseek-flash",
        personaPrompt: String,
        noteContent: String
    ): String? = withContext(Dispatchers.IO) {
        if (apiKey.isBlank() || noteContent.isBlank()) return@withContext null

        val systemPrompt = """
            $personaPrompt
            要求：
            1. 严格结合笔记正文内容给出真诚、具体的日常互动回复，严禁套用万能模板。
            2. 字数控制在 12 到 32 个汉字之间，口语化，最多带 1 个自然 emoji。
            3. 严禁出现广告、引流、私信、互粉等营销词汇。
            4. 直接输出评论文本本身，不要加引号或任何解释。
        """.trimIndent()

        val messages = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", systemPrompt))
            put(JSONObject().put("role", "user").put("content", "笔记内容：\n${noteContent.take(650)}"))
        }

        val payload = JSONObject().apply {
            put("model", model)
            put("messages", messages)
            put("temperature", 0.85)
            put("max_tokens", 80)
            if (baseUrl.contains("deepseek")) {
                put("thinking", JSONObject().put("type", "disabled"))
            }
        }

        val request = Request.Builder()
            .url(baseUrl)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val body = response.body?.string() ?: return@withContext null
                val json = JSONObject(body)
                json.getJSONArray("choices")
                    .getJSONObject(0)
                    .getJSONObject("message")
                    .getString("content")
                    .trim()
                    .removeSurrounding("\"")
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }
}
