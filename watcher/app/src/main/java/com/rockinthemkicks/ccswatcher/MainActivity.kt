package com.rockinthemkicks.ccswatcher

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private var localAlerter: Alerter? = null

    private val refresh = object : Runnable {
        override fun run() {
            render()
            main.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = dp(16)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        fun button(label: String, action: () -> Unit) {
            val b = Button(this).apply {
                text = label
                setOnClickListener { action() }
            }
            col.addView(b, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) })
        }

        button("Open accessibility settings") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        button("Snapshot in 10 sec (switch to CCS now)") {
            val s = WatcherService.instance
            if (s == null) toast("Turn on CCS Watcher in Accessibility settings first")
            else {
                s.snapshotIn(10_000)
                toast("Switch to CCS now. You'll hear a short tone when it's taken.")
            }
        }
        button("Choose alert sound") { pickSound() }
        button("Test alert") {
            val s = WatcherService.instance
            if (s != null) s.testAlert()
            else (localAlerter ?: Alerter(this).also { localAlerter = it }).alert(4, 5, test = true)
        }
        button("Forget CCS app") {
            val s = WatcherService.instance
            if (s != null) s.forgetCcs() else Prefs.setCcsPackage(this, null)
            render()
        }
        col.addView(CheckBox(this).apply {
            text = "Speak the change out loud"
            isChecked = Prefs.speak(this@MainActivity)
            setOnCheckedChangeListener { _, on -> Prefs.setSpeak(this@MainActivity, on) }
        })

        col.addView(CheckBox(this).apply {
            text = "Also alert when trips change but the total doesn't"
            isChecked = Prefs.watchList(this@MainActivity)
            setOnCheckedChangeListener { _, on -> Prefs.setWatchList(this@MainActivity, on) }
        })

        status = TextView(this).apply {
            textSize = 15f
            setTextIsSelectable(true)
            setPadding(0, dp(12), 0, 0)
        }
        col.addView(status)
        setContentView(ScrollView(this).apply { addView(col) })

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
    }

    override fun onResume() {
        super.onResume()
        main.post(refresh)
    }

    override fun onPause() {
        main.removeCallbacks(refresh)
        super.onPause()
    }

    override fun onDestroy() {
        localAlerter?.shutdown()
        super.onDestroy()
    }

    private fun render() {
        val s = WatcherService.instance
        val ccs = Prefs.ccsPackage(this)
        status.text = buildString {
            if (s == null) {
                append("Watcher: OFF. Turn on CCS Watcher in Accessibility settings.\n")
            } else {
                append("Watcher: ON\n")
                append("Events received: ${s.events}\n")
            }
            append("CCS app: ")
            append(ccs ?: "not set yet. Open CCS search results, tap Snapshot, then switch to CCS.")
            append('\n')
            if (s != null) {
                append("In front now: ${s.front ?: "unknown"}\n")
                append("Watching now: ${if (ccs != null && s.front == ccs) "yes" else "no (CCS isn't in front)"}\n")
                append("Current total: ${s.confirmed ?: "–"}\n")
                val trips = s.trips
                append("Trip list: ")
                append(when {
                    !Prefs.watchList(this@MainActivity) -> "not watching (box unticked)"
                    trips == null -> "not read yet"
                    trips.isCodes -> trips.items.joinToString().take(300)
                    else -> "watching ${trips.items.size} pieces of text (no trip codes seen)"
                })
                append('\n')
                append("Last reading: ${s.lastReading}\n")
                append("Last screen capture: ${s.lastCapture}\n")
                if (s.textStale) append("CCS's page text is out of date, so using screen captures.\n")
            }
            append("Alerts fired: ${Prefs.alertCount(this@MainActivity)}")
            append(" (last: ${Prefs.lastAlert(this@MainActivity) ?: "never"})\n")
            append("Alert sound: ${soundName()}\n")
            append("\nSNAPSHOT:\n${Prefs.snapshot(this@MainActivity) ?: "none yet"}")
        }
    }

    private fun soundName(): String {
        val uri = Prefs.soundUri(this) ?: return "default notification sound"
        return try {
            RingtoneManager.getRingtone(this, uri)?.getTitle(this) ?: uri.toString()
        } catch (e: Exception) {
            uri.toString()
        }
    }

    @Suppress("DEPRECATION")
    private fun pickSound() {
        val i = Intent(RingtoneManager.ACTION_RINGTONE_PICKER)
            .putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_ALL)
            .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
            .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
            .putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, Prefs.soundUri(this))
        startActivityForResult(i, PICK_SOUND)
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_SOUND || resultCode != RESULT_OK) return
        val uri: Uri? = if (Build.VERSION.SDK_INT >= 33)
            data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java)
        else data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
        Prefs.setSoundUri(this, uri)
        render()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val PICK_SOUND = 1
    }
}
