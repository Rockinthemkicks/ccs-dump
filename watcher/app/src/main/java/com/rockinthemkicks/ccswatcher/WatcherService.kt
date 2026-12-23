package com.rockinthemkicks.ccswatcher

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Watches the "1 - 4 of 4 Search Results" line in CCS and alerts when the total changes.
 *
 * Read-only: it never taps or types, and the app has no internet access.
 *
 * Finding CCS: the Snapshot button learns which app is CCS (the app in front that shows the
 * results line). It doesn't learn on its own, so a chat or note that happens to contain
 * "of 4 Search Results" can't be mistaken for CCS.
 *
 * Reading: first the screen text Android exposes. CCS is a web page inside an app and may not
 * expose its text, or may keep exposing an old number, so a screen capture read on the phone
 * (no upload) backs it up and double-checks it. See ChangeDetector.
 *
 * It also alerts when trips in the list are swapped but the total stays the same (see
 * ListTracker). That needs the results line on screen, so it knows which part of the list it sees.
 *
 * No false alarms: a new number must be read twice in a row, at least 0.8 s apart, before it
 * alerts. Screens without a results line (loading, other pages) are ignored.
 */
class WatcherService : AccessibilityService() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var alerter: Alerter
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    private var homePkg: String? = null
    /** Last app that came to the front, from window events (backup for the window list). */
    private var eventFront: String? = null

    private val detector = ChangeDetector(CONFIRM_MS)
    private val list = ListTracker(CONFIRM_MS)
    val trips: TripList? get() = list.known
    val confirmed: Int? get() = detector.confirmed
    val textStale: Boolean get() = detector.textStale
    private var lastTreeRead = 0L
    private var lastOcr = 0L
    private var ocrBusy = false

    // Shown on the app screen.
    var events = 0L
        private set
    var front: String? = null
        private set
    var lastReading = "none yet"
        private set
    var lastCapture = "none yet"
        private set

    private val readSoon = Runnable { check(fromEvent = true) }
    private val tick = object : Runnable {
        override fun run() {
            check(fromEvent = false)
            main.postDelayed(this, TICK_MS)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        alerter = Alerter(this)
        homePkg = try {
            packageManager.resolveActivity(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                PackageManager.MATCH_DEFAULT_ONLY
            )?.activityInfo?.packageName
        } catch (e: Exception) { null }
        instance = this
        main.postDelayed(tick, TICK_MS)
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        events++
        val pkg = e.packageName?.toString() ?: return
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && !isOverlay(pkg)) {
            eventFront = pkg
        }
        val ccs = Prefs.ccsPackage(this) ?: return
        if (pkg != ccs) return
        // Read once the page has been quiet briefly.
        main.removeCallbacks(readSoon)
        main.postDelayed(readSoon, SETTLE_MS)
    }

    // ---- Watching ----

    private fun check(fromEvent: Boolean) {
        val ccs = Prefs.ccsPackage(this)
        val fg = foregroundApp()
        front = fg
        if (ccs == null || fg != ccs) { detector.pause(); list.pause(); return }

        val now = SystemClock.uptimeMillis()
        if (now - lastTreeRead < MIN_GAP_MS) return
        lastTreeRead = now
        val page = readTree(ccs)
        val total = page?.total
        if (page != null && total != null) {
            if (!detector.textStale) lastReading = "$total (screen text) at ${clock()}"
            report(detector.onText(total, now))
            if (!detector.textStale) checkList(total, page.visible, true, now)
            if (detector.pending || list.pending) {
                main.removeCallbacks(readSoon)
                main.postDelayed(readSoon, CONFIRM_MS + 50)
            }
        } else {
            detector.onNoText()
        }

        // Captures run off the timer only, so their rate stays steady: often when they are the
        // only trustworthy source, less often when just double-checking the screen text.
        if (fromEvent) return
        val gap = if (total == null || detector.textStale) OCR_GAP_MS else OCR_CHECK_GAP_MS
        if (now - lastOcr < (if (ocrBusy) OCR_TIMEOUT_MS else gap)) return
        lastOcr = now
        ocrBusy = true
        ocrScreen { text ->
            ocrBusy = false
            val t = text?.let { findTotalIn(it) }
            lastCapture = when {
                text == null -> captureError
                t == null -> "no results line seen"
                else -> "$t"
            } + " at ${clock()}"
            if (t != null && foregroundApp() == ccs) {
                val at = SystemClock.uptimeMillis()
                report(detector.onCapture(t, at))
                if (total == null || detector.textStale) checkList(t, text.lines(), false, at)
                if (total == null || detector.textStale) lastReading = "$t (screen capture) at ${clock()}"
            }
        }
    }

    private fun report(change: Pair<Int, Int>?) {
        val (from, to) = change ?: return
        list.reset() // the list changed along with the total; one alert is enough
        Prefs.recordAlert(this, "$from → $to at ${clock()}")
        alerter.alert(from, to)
    }

    /** Looks for swapped trips, but only while the total itself is steady. */
    private fun checkList(total: Int, texts: List<String>, fromScreenText: Boolean, now: Long) {
        if (!Prefs.watchList(this) || detector.pending || total != detector.confirmed) return
        val trips = ListTracker.from(texts, rowsAllowed = fromScreenText) ?: return
        // Screen text and captures can read the same list differently, so never compare the two.
        val source = if (fromScreenText) "text" else "capture"
        val change = list.onList(trips.copy(key = "$source:${trips.key}"), now) ?: return
        val detail = if (change.isCodes)
            "New: ${change.new.joinToString()}. Gone: ${change.gone.joinToString()}" else null
        Prefs.recordAlert(this, "trip list changed at ${clock()}" + (detail?.let { ". $it" } ?: ""))
        alerter.alertList(total, detail)
    }

    /** The app in front: from the window list, then the active window, then window events. */
    private fun foregroundApp(): String? {
        val ws = try { windows } catch (e: Exception) { emptyList<AccessibilityWindowInfo>() }
        val apps = ws.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val w = apps.firstOrNull { it.isFocused } ?: apps.firstOrNull { it.isActive } ?: apps.firstOrNull()
        val pkg = w?.root?.packageName?.toString()
            ?: rootInActiveWindow?.packageName?.toString()
        return if (pkg != null && !isOverlay(pkg)) pkg else eventFront
    }

    /** What the page's exposed text says. [visible] is only what's on screen right now. */
    private class PageText(val total: Int, val visible: List<String>)

    /** Reads the results from every window belonging to [pkg]; null if there's no results line. */
    private fun readTree(pkg: String): PageText? {
        // Android keeps a copy of the screen text and only updates it when the app announces a
        // change, which web pages don't do reliably. Drop the copy so this reads the live text.
        if (Build.VERSION.SDK_INT >= 33) clearCache()
        val ws = try { windows } catch (e: Exception) { emptyList<AccessibilityWindowInfo>() }
        for (w in ws) {
            val r = w.root ?: continue
            if (r.packageName?.toString() == pkg) readPage(r)?.let { return it }
        }
        val r = rootInActiveWindow ?: return null
        return if (r.packageName?.toString() == pkg) readPage(r) else null
    }

    private fun readPage(root: AccessibilityNodeInfo): PageText? {
        // Prefer what's visible: the page can keep an earlier search's line hidden.
        val visible = collectText(root, visibleOnly = true)
        findTotalInParts(visible)?.let { return PageText(it, visible) }
        return findTotalInParts(collectText(root))?.let { PageText(it, emptyList()) }
    }

    private var captureError = "failed"

    private fun ocrScreen(done: (String?) -> Unit) {
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val hb = result.hardwareBuffer
                    val bmp: Bitmap? = try {
                        Bitmap.wrapHardwareBuffer(hb, result.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                    } catch (e: Exception) {
                        null
                    } finally {
                        hb.close()
                    }
                    if (bmp == null) { done(null); return }
                    recognizer.process(InputImage.fromBitmap(bmp, 0))
                        .addOnSuccessListener { done(it.text) }
                        .addOnFailureListener { done(null) }
                }

                override fun onFailure(errorCode: Int) {
                    captureError = "failed (code $errorCode)"
                    done(null)
                }
            })
        } catch (e: Exception) {
            done(null)
        }
    }

    // ---- Snapshot (finds and learns CCS) ----

    fun snapshotIn(delayMs: Long) {
        Prefs.setSnapshot(this, "Waiting ${delayMs / 1000} s. Switch to CCS with the search results showing.")
        main.postDelayed({ takeSnapshot() }, delayMs)
    }

    private fun takeSnapshot() {
        alerter.blip()
        val sb = StringBuilder()
        val fg = foregroundApp()
        sb.append("Taken at ${clock()}\nApp in front: ${fg ?: "unknown"}\n")
        val ws = try { windows } catch (e: Exception) { emptyList<AccessibilityWindowInfo>() }
        sb.append("${ws.size} windows:\n")
        var foundPkg: String? = null
        var foundTotal: Int? = null
        for (w in ws) {
            val r = w.root
            val pkg = r?.packageName?.toString() ?: "?"
            val texts = if (r != null) collectText(r) else emptyList()
            sb.append("• $pkg (${typeName(w.type)}${if (w.isFocused) ", focused" else ""}): ")
                .append("${texts.size} texts ")
                .append(texts.joinToString(" | ").take(200))
                .append('\n')
            if (r != null && foundPkg == null && isCandidate(pkg)) {
                val t = findTotal(r)
                if (t != null) { foundPkg = pkg; foundTotal = t }
            }
        }
        if (foundPkg == null) {
            val r = rootInActiveWindow
            val pkg = r?.packageName?.toString()
            if (r != null && pkg != null && isCandidate(pkg)) {
                val t = findTotal(r)
                if (t != null) { foundPkg = pkg; foundTotal = t }
            }
        }
        if (foundPkg != null && foundTotal != null) {
            learn(sb, foundPkg, foundTotal, "screen text")
            return
        }
        if (fg == null || !isCandidate(fg)) {
            sb.append("\nCCS wasn't in front, so there was nothing to read. Tap Snapshot again and switch to CCS within 10 seconds.")
            Prefs.setSnapshot(this, sb.toString())
            return
        }
        sb.append("\nNo results line in the screen text; trying a screen capture…\n")
        Prefs.setSnapshot(this, sb.toString())
        ocrScreen { text ->
            if (text == null) {
                sb.append("Screen capture failed.")
                Prefs.setSnapshot(this, sb.toString())
                return@ocrScreen
            }
            sb.append("Capture read: ").append(text.replace('\n', ' ').take(250)).append('\n')
            val t = findTotalIn(text)
            if (t != null) learn(sb, fg, t, "screen capture")
            else {
                sb.append("\nNo \"of N Search Results\" line found. Make sure CCS is showing search results, then try again.")
                Prefs.setSnapshot(this, sb.toString())
            }
        }
    }

    private fun learn(sb: StringBuilder, pkg: String, total: Int, how: String) {
        Prefs.setCcsPackage(this, pkg)
        detector.reset(total)
        list.reset()
        lastReading = "$total ($how) at ${clock()}"
        sb.append("\n✓ Found \"of $total Search Results\" in $pkg using $how. ")
            .append("The watcher now watches this app and alerts when $total changes.")
        Prefs.setSnapshot(this, sb.toString())
    }

    fun forgetCcs() {
        Prefs.setCcsPackage(this, null)
        detector.reset(null)
        list.reset()
        lastReading = "none yet"
    }

    fun testAlert() = alerter.alert(4, 5, test = true)

    // ---- Helpers ----

    private fun isOverlay(pkg: String) =
        pkg == "com.android.systemui" || pkg.contains("inputmethod") ||
            pkg.contains("input_mi") || pkg.contains("keyboard")

    private fun isHome(pkg: String) =
        pkg == homePkg || pkg == "com.miui.home" || pkg.contains("launcher")

    /** Could this app be CCS? (not the status bar, keyboard, home screen or this app) */
    private fun isCandidate(pkg: String) = pkg != packageName && !isOverlay(pkg) && !isHome(pkg)

    private fun typeName(t: Int) = when (t) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> "app"
        AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "keyboard"
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "overlay"
        else -> "other"
    }

    private fun clock() = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        main.removeCallbacksAndMessages(null)
        if (::alerter.isInitialized) alerter.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val SETTLE_MS = 250L
        private const val TICK_MS = 700L
        private const val MIN_GAP_MS = 200L
        private const val OCR_GAP_MS = 1200L
        private const val OCR_CHECK_GAP_MS = 2000L
        private const val OCR_TIMEOUT_MS = 10_000L
        private const val CONFIRM_MS = 800L
        private const val MAX_NODES = 3000

        /** "1 - 4 of 4 Search Results" (also "0 of 0 Search Results"); group 1 is the total. */
        private val RESULTS = Regex("""of\s*(\d+)\s*Search\s*Results?""", RegexOption.IGNORE_CASE)

        @Volatile var instance: WatcherService? = null

        fun findTotalIn(text: String): Int? =
            RESULTS.find(text.replace('\n', ' '))?.groupValues?.get(1)?.toIntOrNull()

        /** All text on a screen, in screen order. */
        fun collectText(root: AccessibilityNodeInfo, visibleOnly: Boolean = false): List<String> {
            val parts = ArrayList<String>()
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.addLast(root)
            var seen = 0
            while (stack.isNotEmpty() && seen < MAX_NODES) {
                val n = stack.removeLast()
                seen++
                if (visibleOnly && !n.isVisibleToUser) continue
                n.text?.let { if (it.isNotBlank()) parts.add(it.toString()) }
                n.contentDescription?.let { if (it.isNotBlank()) parts.add(it.toString()) }
                for (i in n.childCount - 1 downTo 0) n.getChild(i)?.let { stack.addLast(it) }
            }
            return parts
        }

        fun findTotal(root: AccessibilityNodeInfo): Int? {
            // Prefer what's visible: the page can keep an earlier search's line hidden.
            return findTotalInParts(collectText(root, visibleOnly = true))
                ?: findTotalInParts(collectText(root))
        }

        private fun findTotalInParts(parts: List<String>): Int? {
            // Usually one piece of text holds the whole line.
            for (p in parts) findTotalIn(p)?.let { return it }
            // Line split across several pieces ("1 - 4 of 4" + "Search Results").
            return findTotalIn(parts.joinToString(" "))
        }
    }
}
