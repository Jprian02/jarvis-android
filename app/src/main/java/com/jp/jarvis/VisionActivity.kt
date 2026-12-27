package com.jp.jarvis

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Bundle
import android.provider.MediaStore
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale

/** Jarvis Vision: take a photo, and Claude tells you what it is, reads it, or translates it. */
class VisionActivity : Activity(), TextToSpeech.OnInitListener {

    companion object {
        const val EXTRA_PROMPT = "prompt"
        private const val REQ_CAMERA = 11

        fun open(ctx: Context, prompt: String) {
            val i = Intent(ctx, VisionActivity::class.java).putExtra(EXTRA_PROMPT, prompt)
            if (ctx !is Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
        }
    }

    private lateinit var photo: ImageView
    private lateinit var answer: TextView
    private lateinit var orb: JarvisOrb
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeech: String? = null
    private val file by lazy { File(File(cacheDir, "vision").apply { mkdirs() }, "photo.jpg") }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF050B14.toInt())
            setPadding((20 * d).toInt(), (24 * d).toInt(), (20 * d).toInt(), (20 * d).toInt())
        }
        root.addView(TextView(this).apply {
            text = "JARVIS VISION"
            setTextColor(0xFF00E5FF.toInt())
            textSize = 20f
            letterSpacing = 0.2f
            typeface = android.graphics.Typeface.MONOSPACE
        })
        orb = JarvisOrb(this).apply { state = JarvisOrb.State.THINKING }
        root.addView(orb, LinearLayout.LayoutParams((90 * d).toInt(), (90 * d).toInt()).apply {
            gravity = Gravity.CENTER_HORIZONTAL; topMargin = (12 * d).toInt()
        })
        photo = ImageView(this).apply { adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER }
        root.addView(photo, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (260 * d).toInt()).apply {
            topMargin = (12 * d).toInt()
        })
        answer = TextView(this).apply {
            setTextColor(0xFFE6F7FF.toInt())
            textSize = 17f
            setTextIsSelectable(true)
            text = "Opening the camera…"
        }
        root.addView(ScrollView(this).apply { addView(answer) }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = (14 * d).toInt() })
        root.addView(TextView(this).apply {
            text = "Tap here to take another photo"
            setTextColor(0xFF7A93A8.toInt())
            gravity = Gravity.CENTER
            setPadding(0, (12 * d).toInt(), 0, 0)
            setOnClickListener { openCamera() }
        })
        setContentView(root)
        tts = TextToSpeech(this, this)

        val prefs = getSharedPreferences("jarvis", MODE_PRIVATE)
        if (!ClaudeChat.hasKey(prefs)) {
            show("Vision needs a Gemini API key. Add one in Jarvis settings (⚙), then try again.")
            return
        }
        if (savedInstanceState == null) openCamera()
    }

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        val t = tts ?: return
        JarvisVoice.apply(t, getSharedPreferences("jarvis", MODE_PRIVATE))
        ttsReady = true
        pendingSpeech?.let { speak(it) }
    }

    private fun speak(text: String) {
        if (!ttsReady) { pendingSpeech = text; return }
        pendingSpeech = null
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "vision")
    }

    private fun show(text: String, talk: Boolean = true) {
        answer.text = text
        orb.state = JarvisOrb.State.IDLE
        if (talk) speak(text)
    }

    private fun openCamera() {
        try {
            val uri = PhotoFiles.uri(this, file)
            val i = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
                .putExtra(MediaStore.EXTRA_OUTPUT, uri)
                .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            @Suppress("DEPRECATION")
            startActivityForResult(i, REQ_CAMERA)
        } catch (e: Exception) {
            show("I couldn't open the camera: ${e.message}")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAMERA) return
        if (resultCode != RESULT_OK || !file.exists()) {
            if (answer.text == "Opening the camera…") finish()
            return
        }
        val bmp = ImageTools.loadPhoto(file) ?: run { show("I couldn't read that photo."); return }
        photo.setImageBitmap(bmp)
        answer.text = "Looking…"
        orb.state = JarvisOrb.State.THINKING
        val prompt = intent.getStringExtra(EXTRA_PROMPT).orEmpty().ifBlank { "Describe what this is in two short sentences." }
        ImageTools.askClaude(this, bmp, prompt) { reply -> show(reply) }
    }
}

object ImageTools {

    /** Loads a camera photo, shrunk to at most ~1600 px and turned the right way up. */
    fun loadPhoto(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1600) sample *= 2
        val bmp = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val rotation = try {
            when (ExifInterface(file.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        } catch (e: Exception) { 0f }
        if (rotation == 0f) return bmp
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rotation) }, true)
    }

    fun toJpeg(bmp: Bitmap, maxSide: Int = 1280): ByteArray {
        val scale = maxSide.toFloat() / maxOf(bmp.width, bmp.height)
        val b = if (scale < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true) else bmp
        return ByteArrayOutputStream().use { out -> b.compress(Bitmap.CompressFormat.JPEG, 82, out); out.toByteArray() }
    }

    /** Sends the picture to Jarvis's brain (Gemini or Claude) in the background; [onDone] runs on the main thread. */
    fun askClaude(ctx: Context, bmp: Bitmap, prompt: String, onDone: (String) -> Unit) {
        val prefs = ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE)
        val brain = ClaudeChat.brainName(prefs)
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        Thread {
            val reply = try {
                ClaudeChat.askVisionBlocking(prefs, toJpeg(bmp), prompt).ifBlank { "I'm not sure what that is." }
            } catch (e: Exception) {
                "I couldn't reach $brain: ${e.message}"
            }
            main.post { onDone(reply) }
        }.start()
    }
}
