package com.example.xhsnurture

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import kotlin.random.Random

class AiCommentClient {

    private val fallbackComments = listOf(
        "写得好实用，先马住了！",
        "这个分享太及时了，刚好需要参考一下",
        "很有质感呀，细节拉满了",
        "学到了学到了，感谢博主分享",
        "看起来好舒服，收藏慢慢看～",
        "干货满满，支持一下！"
    )

    suspend fun generateComment(noteContext: String, config: NurtureConfig): String =
        withContext(Dispatchers.IO) {
            val apiKey = config.apiKey.trim()
            val apiUrl = config.apiUrl.trim()
            if (apiKey.isEmpty() || apiUrl.isEmpty()) {
                return@withContext pickFallback()
            }

            try {
                val url = URL(apiUrl)
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 10_000
                    readTimeout = 15_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    setRequestProperty("Authorization", "Bearer $apiKey")
                }

                val trimmedContext = noteContext.take(400).ifBlank { "一篇日常生活与好物分享笔记" }
                val systemPrompt = "你是一个真实的小红书普通用户。请根据笔记内容生成一条自然、真诚、口语化的简短评论（10到25个字之间），不要带任何引号、标签或营销感，只输出评论正文。"

                val messages = JSONArray().apply {
                    put(JSONObject().apply {
                        put("role", "system")
                        put("content", systemPrompt)
                    })
                    put(JSONObject().apply {
                        put("role", "user")
                        put("content", "笔记内容：$trimmedContext")
                    })
                }

                val payload = JSONObject().apply {
                    put("model", config.modelName.ifBlank { "gpt-4o-mini" })
                    put("messages", messages)
                    put("temperature", 0.85)
                    put("max_tokens", 60)
                }

                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(payload.toString())
                    writer.flush()
                }

                val code = conn.responseCode
                if (code in 200..299) {
                    val responseText = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val json = JSONObject(responseText)
                    val choices = json.optJSONArray("choices")
                    if (choices != null && choices.length() > 0) {
                        val content = choices.getJSONObject(0)
                            .optJSONObject("message")
                            ?.optString("content")
                            ?.trim()
                            ?.trim('"', '“', '”')
                        if (!content.isNullOrBlank()) {
                            return@withContext content
                        }
                    }
                }
                pickFallback()
            } catch (_: Exception) {
                pickFallback()
            }
        }

    private fun pickFallback(): String {
        return fallbackComments[Random.nextInt(fallbackComments.size)]
    }
}
