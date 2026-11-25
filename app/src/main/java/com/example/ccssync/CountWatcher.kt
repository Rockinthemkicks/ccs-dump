package com.example.ccssync

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale

/**
 * Watches the "1 - 4 of 4 Search Results" line in CCS and alerts when the total changes.
 *
 * Read-only: it never taps or types. Once it has found CCS it only listens to that app.
 *
 * Speed: it reads the screen right after CCS redraws, and also every 0.7 s while CCS is
 * open (CCS is a web page inside an app and doesn't always report its redraws).
 *
 * No false alarms: a new number must be read the same way for at least 0.8 s (two or
 * more reads in a row) before it alerts, so a half-loaded page doesn't count. Screens
 * without a results line (loading, other pages) are ignored rather than read as a change.
 */
class CountWatcher : AccessibilityService() {

    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    /** Last confirmed total; null until the first read after the watcher starts. */
    private var confirmed: Int? = null
    /** A different total that is being checked before alerting. */
    private var candidate: Int? = null
    private var candidateSince = 0L
    private var ccsOpen = false
    private var lastRead = 0L

    private val readNow = Runnable { read() }
    private val heartbeat = object : Runnable {
        override fun run() {
            if (!ccsOpen) return
            read()
            main.postDelayed(this, HEARTBEAT_MS)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        tts = TextToSpeech(this) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                tts?.setLanguage(Locale.US)
                tts?.setAudioAttributes(MEDIA)
            }
        }
        WatchPrefs.learnedPackage(this)?.let { limitTo(it) }
        Prefs.addLog(this, "Results watcher on" +
            (WatchPrefs.learnedPackage(this)?.let { " (watching $it)" } ?: ", waiting to see CCS"))
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName) return
        val learned = WatchPrefs.learnedPackage(this)
        if (learned != null && pkg != learned) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) leftCcs()
            return
        }
        if (!ccsOpen) {
            ccsOpen = true
            main.postDelayed(heartbeat, HEARTBEAT_MS)
        }
        // Read once the page has been quiet briefly, but never wait longer than the heartbeat.
        main.removeCallbacks(readNow)
        main.postDelayed(readNow, SETTLE_MS)
    }

    private fun leftCcs() {
        ccsOpen = false
        candidate = null
        main.removeCallbacks(heartbeat)
        main.removeCallbacks(readNow)
    }

    private fun read() {
        val now = SystemClock.uptimeMillis()
        if (now - lastRead < MIN_GAP_MS) return
        lastRead = now
        val root = rootInActiveWindow ?: run { leftCcs(); return } // another app is in front
        val pkg = root.packageName?.toString()
        val learned = WatchPrefs.learnedPackage(this)
        if (pkg == null || pkg == packageName) return
        if (learned != null && pkg != learned) { leftCcs(); return }

        val total = findTotal(root) ?: return // loading or another page: ignore
        if (learned == null) {
            // First time the results line is seen: this is CCS. Listen only to it from now on.
            WatchPrefs.setLearnedPackage(this, pkg)
            limitTo(pkg)
            Prefs.addLog(this, "Results watcher found CCS ($pkg) and is listening only to it")
        }
        decide(total, now)
    }

    private fun decide(total: Int, now: Long) {
        val base = confirmed
        if (base == null) { confirmed = total; return } // first reading is the starting point
        if (total == base) { candidate = null; return }
        if (candidate != total) {
            candidate = total
            candidateSince = now
            main.postDelayed(readNow, CONFIRM_MS + 50)
            return
        }
        if (now - candidateSince < CONFIRM_MS) {
            main.postDelayed(readNow, CONFIRM_MS - (now - candidateSince) + 50)
            return
        }
        confirmed = total
        candidate = null
        alert(base, total)
    }

    private fun alert(from: Int, to: Int) {
        Prefs.addLog(this, "Search results changed from $from to $to")
        if (WatchPrefs.beep(this)) beep()
        if (WatchPrefs.speak(this) && ttsReady) {
            val delay = if (WatchPrefs.beep(this)) 500L else 0L
            main.postDelayed({
                tts?.speak("Search results changed from $from to $to", TextToSpeech.QUEUE_FLUSH, Bundle(), "change")
            }, delay)
        }
    }

    private fun beep() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 100)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 400)
            main.postDelayed({ tg.release() }, 600)
        } catch (e: Exception) {
            // no beep if the audio system refuses; speaking still works
        }
    }

    /** Only receive events from CCS from now on. */
    private fun limitTo(pkg: String) {
        val info = serviceInfo ?: return
        info.packageNames = arrayOf(pkg)
        serviceInfo = info
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        main.removeCallbacksAndMessages(null)
        tts?.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val SETTLE_MS = 250L
        private const val HEARTBEAT_MS = 700L
        private const val MIN_GAP_MS = 200L
        private const val CONFIRM_MS = 800L
        private const val MAX_NODES = 3000

        private val MEDIA = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        /** "1 - 4 of 4 Search Results" (also "0 of 0 Search Results"); group 1 is the total. */
        private val RESULTS = Regex("""of\s+(\d+)\s+Search\s+Results""", RegexOption.IGNORE_CASE)

        @Volatile var instance: CountWatcher? = null

        fun isOn() = instance != null

        /** Look for CCS again (if the wrong app was picked up). */
        fun forgetApp(c: Context) {
            WatchPrefs.setLearnedPackage(c, null)
            instance?.let { w ->
                w.confirmed = null
                w.serviceInfo?.let { info -> info.packageNames = null; w.serviceInfo = info }
            }
        }

        /** Plays the alert as it would sound for a change, to check the volume. */
        fun test(c: Context) {
            val w = instance
            if (w != null) { w.alert(4, 5); return }
            try {
                val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 100)
                tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 400)
                Handler(Looper.getMainLooper()).postDelayed({ tg.release() }, 600)
            } catch (e: Exception) {}
        }

        /** Reads the page's text in screen order and finds the results total. */
        fun findTotal(root: AccessibilityNodeInfo): Int? {
            val parts = ArrayList<String>()
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.addLast(root)
            var seen = 0
            while (stack.isNotEmpty() && seen < MAX_NODES) {
                val n = stack.removeLast()
                seen++
                n.text?.let { if (it.isNotBlank()) parts.add(it.toString()) }
                n.contentDescription?.let { if (it.isNotBlank()) parts.add(it.toString()) }
                for (i in n.childCount - 1 downTo 0) n.getChild(i)?.let { stack.addLast(it) }
            }
            // Usually one piece of text holds the whole line.
            for (p in parts) RESULTS.find(p)?.let { return it.groupValues[1].toIntOrNull() }
            // Line split across several nodes ("1 - 4 of 4" + "Search Results").
            return RESULTS.find(parts.joinToString(" "))?.groupValues?.get(1)?.toIntOrNull()
        }
    }
}

/** Watcher settings. */
object WatchPrefs {
    private fun p(c: Context) = c.getSharedPreferences("watch", Context.MODE_PRIVATE)

    fun beep(c: Context) = p(c).getBoolean("beep", true)
    fun setBeep(c: Context, on: Boolean) = p(c).edit().putBoolean("beep", on).apply()
    fun speak(c: Context) = p(c).getBoolean("speak", true)
    fun setSpeak(c: Context, on: Boolean) = p(c).edit().putBoolean("speak", on).apply()

    /** The CCS app's package, found the first time its results line is seen. */
    fun learnedPackage(c: Context): String? = p(c).getString("pkg", null)
    fun setLearnedPackage(c: Context, pkg: String?) = p(c).edit().putString("pkg", pkg).apply()
}
