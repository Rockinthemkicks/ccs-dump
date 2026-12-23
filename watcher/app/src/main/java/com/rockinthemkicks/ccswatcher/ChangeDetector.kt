package com.rockinthemkicks.ccswatcher

/**
 * Decides when the results total has really changed. No Android code in here.
 *
 * Two sources feed it: the screen text Android exposes, and a capture of the actual screen.
 * CCS is a web page, and its exposed text can stay frozen on an old number. So when two
 * captures in a row show the same number and the screen text says otherwise, the capture
 * wins and the screen text is ignored until the two agree again.
 */
class ChangeDetector(private val confirmMs: Long) {

    /** Last confirmed total; null until the first reading. */
    var confirmed: Int? = null
        private set
    /** True while the screen text is known to be out of date. */
    var textStale = false
        private set

    private var candidate: Int? = null
    private var candidateSince = 0L
    private var lastText: Int? = null
    private var disputed: Int? = null
    private var disputedSince = 0L

    /** Is a new number waiting for its second reading? */
    val pending get() = candidate != null

    /** Screen text reading. Returns old to new if this confirms a change. */
    fun onText(total: Int, now: Long): Pair<Int, Int>? {
        lastText = total
        return if (textStale) null else decide(total, now)
    }

    /** The page exposed no results line as text, so captures stand on their own. */
    fun onNoText() { lastText = null }

    /** Screen capture reading. Returns old to new if this confirms a change. */
    fun onCapture(total: Int, now: Long): Pair<Int, Int>? {
        val text = lastText
        if (text == null) { disputed = null; return decide(total, now) }
        if (text == total) { disputed = null; textStale = false; return decide(total, now) }
        if (textStale) return decide(total, now)
        if (disputed != total) { disputed = total; disputedSince = now; return null }
        if (now - disputedSince < confirmMs) return null
        disputed = null
        textStale = true
        return accept(total)
    }

    /** CCS left the screen: a half-confirmed number no longer counts. */
    fun pause() { candidate = null; disputed = null }

    fun reset(total: Int?) {
        confirmed = total
        candidate = null
        disputed = null
        lastText = null
        textStale = false
    }

    private fun decide(total: Int, now: Long): Pair<Int, Int>? {
        if (confirmed == null || total == confirmed) return accept(total)
        if (candidate != total) { candidate = total; candidateSince = now; return null }
        return if (now - candidateSince < confirmMs) null else accept(total)
    }

    private fun accept(total: Int): Pair<Int, Int>? {
        val base = confirmed
        confirmed = total
        candidate = null
        return if (base == null || base == total) null else base to total
    }
}
