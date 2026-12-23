package com.rockinthemkicks.ccswatcher

import android.content.Context
import android.net.Uri

object Prefs {
    private fun p(c: Context) = c.getSharedPreferences("watcher", Context.MODE_PRIVATE)

    /** The CCS app's package, learned from a snapshot that found the results line. */
    fun ccsPackage(c: Context): String? = p(c).getString("pkg", null)
    fun setCcsPackage(c: Context, pkg: String?) = p(c).edit().putString("pkg", pkg).apply()

    fun soundUri(c: Context): Uri? = p(c).getString("sound", null)?.let { Uri.parse(it) }
    fun setSoundUri(c: Context, uri: Uri?) = p(c).edit().putString("sound", uri?.toString()).apply()

    fun speak(c: Context) = p(c).getBoolean("speak", true)
    fun setSpeak(c: Context, on: Boolean) = p(c).edit().putBoolean("speak", on).apply()

    fun watchList(c: Context) = p(c).getBoolean("watchList", true)
    fun setWatchList(c: Context, on: Boolean) = p(c).edit().putBoolean("watchList", on).apply()

    fun alertCount(c: Context) = p(c).getInt("alerts", 0)
    fun lastAlert(c: Context): String? = p(c).getString("lastAlert", null)
    fun recordAlert(c: Context, text: String) =
        p(c).edit().putInt("alerts", alertCount(c) + 1).putString("lastAlert", text).apply()

    fun snapshot(c: Context): String? = p(c).getString("snapshot", null)
    fun setSnapshot(c: Context, text: String) = p(c).edit().putString("snapshot", text).apply()
}
