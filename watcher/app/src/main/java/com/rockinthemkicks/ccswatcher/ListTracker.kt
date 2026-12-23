package com.rockinthemkicks.ccswatcher

/** The trips on screen. [key] says which page of results and what kind of items these are. */
data class TripList(val key: String, val items: List<String>, val isCodes: Boolean)

/**
 * Notices when trips in the results list are swapped while the total stays the same.
 * No Android code in here.
 *
 * Only a real swap counts: something gone AND something new, read twice in a row. A list that
 * is still loading, scrolled a little, or re-sorted only adds, drops or reorders trips, and
 * those are ignored. A different page of results starts a new baseline without alerting.
 */
class ListTracker(private val confirmMs: Long) {

    data class Change(val gone: List<String>, val new: List<String>, val isCodes: Boolean)

    var known: TripList? = null
        private set
    private var candidate: TripList? = null
    private var candidateSince = 0L

    val pending get() = candidate != null

    fun onList(list: TripList, now: Long): Change? {
        val base = known
        if (base == null || base.key != list.key) { known = list; candidate = null; return null }
        val gone = minus(base.items, list.items)
        val new = minus(list.items, base.items)
        if (new.isEmpty()) { candidate = null; return null }
        if (gone.isEmpty()) { known = list; candidate = null; return null }
        val c = candidate
        if (c == null || c.items.sorted() != list.items.sorted()) {
            candidate = list
            candidateSince = now
            return null
        }
        if (now - candidateSince < confirmMs) return null
        known = list
        candidate = null
        return Change(gone, new, list.isCodes)
    }

    fun pause() { candidate = null }
    fun reset() { known = null; candidate = null }

    private fun minus(a: List<String>, b: List<String>): List<String> {
        val left = b.toMutableList()
        return a.filter { !left.remove(it) }
    }

    companion object {
        private val RANGE = Regex("""(\d+)\s*-\s*\d+\s*of\s*\d+\s*Search""", RegexOption.IGNORE_CASE)
        /** Trip codes look like F1399. The O is for a zero misread by a screen capture. */
        private val CODE = Regex("""(?<![A-Z0-9])([A-Z])([0-9O]{4})(?![A-Z0-9])""")
        private const val MIN_ROWS = 10
        private const val MAX_ROWS = 300

        /**
         * The trips in these texts: trip codes if there are any; otherwise (screen text only,
         * since captures misread too much) everything after the list's "Credit" heading.
         */
        fun from(texts: List<String>, rowsAllowed: Boolean): TripList? {
            if (texts.any { it.contains("Loading", ignoreCase = true) }) return null
            val page = RANGE.find(texts.joinToString(" "))?.groupValues?.get(1) ?: ""
            val codes = texts.flatMap { t ->
                CODE.findAll(t).filter { m -> m.groupValues[2].any { it.isDigit() } }
                    .map { it.groupValues[1] + it.groupValues[2].replace('O', '0') }.toList()
            }
            if (codes.isNotEmpty()) return TripList("codes:$page", codes, true)
            if (!rowsAllowed) return null
            val h = texts.indexOfFirst { it.trim().equals("Credit", ignoreCase = true) }
            if (h < 0) return null
            val rows = texts.drop(h + 1).take(MAX_ROWS).map { it.trim() }
            return if (rows.size < MIN_ROWS) null else TripList("rows:$page", rows, false)
        }
    }
}
