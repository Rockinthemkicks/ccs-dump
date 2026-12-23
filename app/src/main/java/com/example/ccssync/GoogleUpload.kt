package com.example.ccssync

import android.accounts.Account
import android.content.ContentResolver
import android.content.Context
import android.os.Bundle
import android.os.PowerManager
import android.provider.CalendarContract
import android.provider.CalendarContract.Events

/**
 * This app writes to the phone's own calendar storage; Android then uploads the
 * changes to Google. The Google Calendar app shows Google's copy, so until that
 * upload runs it keeps showing the old schedule. This asks for the upload and
 * reports changes still waiting.
 */
object GoogleUpload {

    /** Accounts with trip changes Google doesn't have yet, and how many each has. */
    private fun waitingByAccount(c: Context): Map<Account, Int> {
        val out = LinkedHashMap<Account, Int>()
        c.contentResolver.query(
            Events.CONTENT_URI, arrayOf(Events.ACCOUNT_NAME, Events.ACCOUNT_TYPE),
            "${Events.DIRTY} = 1 AND (${Events.TITLE} LIKE '\u2708%' OR ${Events.DESCRIPTION} LIKE '%[ccs-sync:%')",
            null, null
        )?.use { cur ->
            while (cur.moveToNext()) {
                val name = cur.getString(0) ?: continue
                val type = cur.getString(1) ?: continue
                if (type != "com.google") continue
                val a = Account(name, type)
                out[a] = (out[a] ?: 0) + 1
            }
        }
        return out
    }

    /** Asks Android to upload waiting changes now, even if automatic sync is off. */
    fun push(c: Context) {
        if (!Sync.hasCalendarPermission(c)) return
        try {
            for (a in waitingByAccount(c).keys) {
                ContentResolver.requestSync(a, CalendarContract.AUTHORITY, Bundle().apply {
                    putBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, true)
                    putBoolean(ContentResolver.SYNC_EXTRAS_EXPEDITED, true)
                })
            }
        } catch (e: Exception) {
            Prefs.addLog(c, "Couldn't ask Android to sync with Google: ${e.message}")
        }
    }

    /** Whether Google is up to date and, if not, what on the phone may be holding it up. */
    fun status(c: Context): String {
        if (!Sync.hasCalendarPermission(c)) return ""
        return try {
            val waiting = waitingByAccount(c)
            val n = waiting.values.sum()
            if (n == 0) return "Google Calendar: all trip changes uploaded."
            val why = ArrayList<String>()
            if (!ContentResolver.getMasterSyncAutomatically()) why += "automatic sync is off on this phone"
            for (a in waiting.keys) {
                if (!ContentResolver.getSyncAutomatically(a, CalendarContract.AUTHORITY)) why += "Calendar sync is off for ${a.name}"
            }
            if (c.getSystemService(PowerManager::class.java).isPowerSaveMode) why += "battery saver is on"
            "Google Calendar: $n change${if (n == 1) "" else "s"} NOT uploaded yet, so Google Calendar still shows the old schedule." +
                if (why.isEmpty()) "" else " Possible cause: " + why.joinToString("; ") + "."
        } catch (e: Exception) {
            "Google Calendar: couldn't check the upload (${e.message})"
        }
    }
}
