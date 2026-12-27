package com.jp.jarvis

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

/** Asks Claude general questions Jarvis can't handle on the phone. Needs your own API key. */
object Claude {

    const val DEFAULT_MODEL = "claude-haiku-5-5"

    fun systemPrompt(userName: String): String {
        val now = SimpleDateFormat("EEEE, d MMMM yyyy, h:mm a", Locale.US).format(Date())
        return "You are Jarvis, a friendly voice assistant on $userName's Android phone. " +
            "Your replies are read aloud, so answer in one to three short sentences of plain text: " +
            "no markdown, no lists, no emoji. It is now $now. " +
            "You can't see live data such as weather, news or scores; say so briefly if asked. " +
            "If asked to do something on the phone, suggest a command such as 'set an alarm for 7 am', " +
            "'open YouTube', 'scroll down' or 'tap Login'. " +
            "To control the laptop, the user starts a command with 'laptop', such as 'laptop open Chrome' or 'laptop volume 40'."
    }

    /** [history] alternates ("user"|"assistant", text) and starts with "user". Blocking: call off the main thread. */
    fun ask(apiKey: String, model: String, history: List<Pair<String, String>>, userName: String): String {
        val messages = JSONArray()
        for ((role, text) in history) {
            messages.put(JSONObject().put("role", role).put("content", text))
        }
        return post(apiKey, model, messages, systemPrompt(userName), 400)
    }

    /** Asks Claude about a JPEG photo or screenshot. Blocking: call off the main thread. */
    fun askVision(apiKey: String, model: String, jpeg: ByteArray, prompt: String, userName: String): String {
        val image = JSONObject()
            .put("type", "image")
            .put("source", JSONObject()
                .put("type", "base64")
                .put("media_type", "image/jpeg")
                .put("data", android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP)))
        val content = JSONArray().put(image).put(JSONObject().put("type", "text").put("text", prompt))
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", content))
        return post(apiKey, model, messages, systemPrompt(userName), 700)
    }

    private fun post(apiKey: String, model: String, messages: JSONArray, system: String, maxTokens: Int): String {
        val conn = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpsURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 45000
            conn.doOutput = true
            conn.setRequestProperty("content-type", "application/json")
            conn.setRequestProperty("x-api-key", apiKey)
            conn.setRequestProperty("anthropic-version", "2023-06-01")

            val body = JSONObject()
                .put("model", model)
                .put("max_tokens", maxTokens)
                .put("system", system)
                .put("messages", messages)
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

            val content = JSONObject(response).getJSONArray("content")
            val sb = StringBuilder()
            for (i in 0 until content.length()) {
                val block = content.getJSONObject(i)
                if (block.optString("type") == "text") sb.append(block.optString("text"))
            }
            // Strip any markdown so it reads cleanly aloud.
            return sb.toString().replace(Regex("[*#`_]+"), "").trim()
        } finally {
            conn.disconnect()
        }
    }
}
