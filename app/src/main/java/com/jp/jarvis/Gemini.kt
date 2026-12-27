package com.jp.jarvis

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** Asks Google Gemini questions and about photos. Needs a free key from aistudio.google.com. */
object Gemini {

    const val DEFAULT_MODEL = "gemini-3.5-flash"

    /** [history] alternates ("user"|"assistant", text) and starts with "user". Blocking: call off the main thread. */
    fun ask(apiKey: String, model: String, history: List<Pair<String, String>>, system: String): String {
        val contents = JSONArray()
        for ((role, text) in history) {
            contents.put(JSONObject()
                .put("role", if (role == "assistant") "model" else "user")
                .put("parts", JSONArray().put(JSONObject().put("text", text))))
        }
        return post(apiKey, model, contents, system)
    }

    /** Asks Gemini about a JPEG photo or screenshot. Blocking: call off the main thread. */
    fun askVision(apiKey: String, model: String, jpeg: ByteArray, prompt: String, system: String): String {
        val image = JSONObject().put("inline_data", JSONObject()
            .put("mime_type", "image/jpeg")
            .put("data", android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP)))
        val parts = JSONArray().put(image).put(JSONObject().put("text", prompt))
        val contents = JSONArray().put(JSONObject().put("role", "user").put("parts", parts))
        return post(apiKey, model, contents, system)
    }

    private fun post(apiKey: String, model: String, contents: JSONArray, system: String): String {
        val url = "https://generativelanguage.googleapis.com/v1beta/models/${model.trim()}:generateContent"
        val conn = URL(url).openConnection() as HttpsURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 60000
            conn.doOutput = true
            conn.setRequestProperty("content-type", "application/json")
            conn.setRequestProperty("x-goog-api-key", apiKey)

            val body = JSONObject()
                .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
                .put("contents", contents)
                .put("generationConfig", JSONObject().put("maxOutputTokens", 2048))
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val response = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val msg = try {
                    JSONObject(response).getJSONObject("error").getString("message")
                } catch (e: Exception) {
                    "HTTP $code"
                }
                throw IOException(msg)
            }

            val json = JSONObject(response)
            val candidates = json.optJSONArray("candidates")
            if (candidates == null || candidates.length() == 0) {
                val blocked = json.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
                return if (blocked.isNotEmpty()) "I can't help with that one." else ""
            }
            val parts = candidates.getJSONObject(0).optJSONObject("content")?.optJSONArray("parts") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val p = parts.getJSONObject(i)
                if (p.optBoolean("thought", false)) continue
                sb.append(p.optString("text"))
            }
            // Strip any markdown so it reads cleanly aloud.
            return sb.toString().replace(Regex("[*#`_]+"), "").trim()
        } finally {
            conn.disconnect()
        }
    }
}
