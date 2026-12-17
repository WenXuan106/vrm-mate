package com.example.vrmmate

import android.app.Service
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import java.util.Locale

/**
 * A lightweight take on what Project Riko (rayenfeng/riko_project, MIT) does
 * with its VRM companion: it doesn't just sit there, it reacts and chats a
 * little. Riko's version talks to an LLM over the network with real voice
 * synthesis; this is the free/offline/no-API-key version of that idea —
 * a small set of canned lines, shown in a speech bubble and spoken aloud
 * with Android's built-in TextToSpeech engine (no network, no cost).
 *
 * Deliberately NOT included (out of scope for this pass, but exactly where
 * you'd extend it if you want the "real" Riko experience): wiring this up
 * to an actual LLM API for dynamic responses instead of canned lines, and a
 * nicer TTS voice than the device default.
 */
class CompanionVoice(
    private val context: Service,
    private val windowManager: WindowManager,
    private val handler: Handler,
    private val anchorPosition: () -> Pair<Int, Int>,
    private val isScreenOn: () -> Boolean
) {
    private var tts: TextToSpeech? = null
    private var bubbleAdded = false
    private lateinit var bubbleParams: WindowManager.LayoutParams
    private lateinit var bubbleView: TextView

    private val hideBubbleRunnable = Runnable { bubbleView.visibility = android.view.View.GONE }
    private val idleChirpRunnable = object : Runnable {
        override fun run() {
            if (isScreenOn() && (0..100).random() < IDLE_CHIRP_CHANCE_PERCENT) {
                say(IDLE_LINES.random())
            }
            handler.postDelayed(this, (IDLE_MIN_DELAY_MS..IDLE_MAX_DELAY_MS).random())
        }
    }

    fun start() {
        tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.getDefault()
            }
        }
        setupBubbleWindow()
        handler.postDelayed(idleChirpRunnable, (IDLE_MIN_DELAY_MS..IDLE_MAX_DELAY_MS).random())
    }

    /** Call when the mate is tapped (not dragged). */
    fun onTap() {
        say(TAP_LINES.random())
    }

    /** Call while dragging, so the bubble (if showing) follows the mate instead of being left behind. */
    fun followAnchor() {
        if (!bubbleAdded || bubbleView.visibility != android.view.View.VISIBLE) return
        reposition()
    }

    fun destroy() {
        handler.removeCallbacks(idleChirpRunnable)
        handler.removeCallbacks(hideBubbleRunnable)
        tts?.stop()
        tts?.shutdown()
        tts = null
        if (bubbleAdded) {
            try {
                windowManager.removeView(bubbleView)
            } catch (_: Exception) {
            }
        }
    }

    private fun say(line: String) {
        showBubble(line)
        tts?.speak(line, TextToSpeech.QUEUE_FLUSH, null, "vrm_mate_utterance")
    }

    private fun showBubble(text: String) {
        bubbleView.text = text
        reposition()
        bubbleView.visibility = android.view.View.VISIBLE
        handler.removeCallbacks(hideBubbleRunnable)
        handler.postDelayed(hideBubbleRunnable, BUBBLE_VISIBLE_MS)
    }

    private fun reposition() {
        val (anchorX, anchorY) = anchorPosition()
        // Rough placement just above-left of the mate. Not measured against
        // the bubble's actual rendered size — good enough for a short line,
        // may clip on very long text near screen edges.
        bubbleParams.x = anchorX
        bubbleParams.y = (anchorY - BUBBLE_Y_OFFSET_PX).coerceAtLeast(0)
        if (bubbleAdded) {
            try {
                windowManager.updateViewLayout(bubbleView, bubbleParams)
            } catch (_: Exception) {
            }
        }
    }

    private fun setupBubbleWindow() {
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

        bubbleParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        bubbleView = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(28, 16, 28, 16)
            visibility = android.view.View.GONE
            background = GradientDrawable().apply {
                setColor(0xCC222222.toInt())
                cornerRadius = 28f
            }
        }

        try {
            windowManager.addView(bubbleView, bubbleParams)
            bubbleAdded = true
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    companion object {
        private const val BUBBLE_VISIBLE_MS = 2500L
        private const val BUBBLE_Y_OFFSET_PX = 160
        private const val IDLE_MIN_DELAY_MS = 3 * 60_000L
        private const val IDLE_MAX_DELAY_MS = 7 * 60_000L
        private const val IDLE_CHIRP_CHANCE_PERCENT = 40 // not every timer tick actually chirps

        private val TAP_LINES = listOf(
            "Hey, that tickles!",
            "Yes? Need something?",
            "Hehe~",
            "Don't poke me too much!",
            "I'm right here, you know."
        )
        private val IDLE_LINES = listOf(
            "Just hanging out here~",
            "Don't forget to take a break!",
            "I'm watching you work... no pressure.",
            "*hums quietly*",
            "Still here!"
        )
    }
}
