package com.jp.jarvis

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL

/**
 * Sends commands to Jarvis Laptop (laptop-agent/agent.py) over your Wi-Fi.
 * The laptop shows its address and a pairing code; both go in Jarvis settings.
 */
object Laptop {

    const val DEFAULT_PORT = 8765
    private val main = Handler(Looper.getMainLooper())

    fun isSet(prefs: SharedPreferences): Boolean =
        prefs.getString("laptop_addr", "").orEmpty().isNotBlank() && prefs.getString("laptop_code", "").orEmpty().isNotBlank()

    private fun baseUrl(prefs: SharedPreferences): String {
        var a = prefs.getString("laptop_addr", "").orEmpty().trim().removeSuffix("/")
        if (!a.contains("://")) a = "http://$a"
        val hostPart = a.substringAfter("://")
        if (!hostPart.contains(":")) a = "$a:$DEFAULT_PORT"
        return a
    }

    /** Sends [text] to the laptop in the background and calls [onDone] on the main thread with what to say. */
    fun send(prefs: SharedPreferences, text: String, onDone: (String) -> Unit) {
        val url = baseUrl(prefs) + "/command"
        val code = prefs.getString("laptop_code", "").orEmpty().trim()
        Thread {
            val reply = try {
                val conn = URL(url).openConnection() as HttpURLConnection
                try {
                    conn.requestMethod = "POST"
                    conn.connectTimeout = 4000
                    conn.readTimeout = 60000
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.setRequestProperty("X-Jarvis-Code", code)
                    conn.outputStream.use { it.write(JSONObject().put("text", text).toString().toByteArray(Charsets.UTF_8)) }
                    val status = conn.responseCode
                    val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                    val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    val said = try { JSONObject(body).optString("reply") } catch (e: Exception) { "" }
                    said.ifBlank { if (status in 200..299) "Done on your laptop." else "The laptop said error $status." }
                } finally {
                    conn.disconnect()
                }
            } catch (e: SocketTimeoutException) {
                "Your laptop took too long to answer."
            } catch (e: Exception) {
                "I couldn't reach your laptop. Make sure Jarvis Laptop is running and both are on the same Wi-Fi."
            }
            main.post { onDone(reply) }
        }.start()
    }

    /** Asks the laptop's Ollama a question; it only answers, it doesn't control the laptop. Call off the main thread. */
    fun askBlocking(prefs: SharedPreferences, history: List<Pair<String, String>>): String {
        val messages = JSONArray()
        for ((role, text) in history.takeLast(8)) messages.put(JSONObject().put("role", role).put("content", text))
        val conn = URL(baseUrl(prefs) + "/ask").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 2500
            conn.readTimeout = 90000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("X-Jarvis-Code", prefs.getString("laptop_code", "").orEmpty().trim())
            conn.outputStream.use { it.write(JSONObject().put("messages", messages).toString().toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode != 200) throw IOException("laptop error ${conn.responseCode}")
            return JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).getString("reply")
        } finally {
            conn.disconnect()
        }
    }
}
