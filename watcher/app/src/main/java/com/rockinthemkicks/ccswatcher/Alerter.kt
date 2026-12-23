package com.rockinthemkicks.ccswatcher

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * Plays the alert: sound, vibration, a spoken line and a notification.
 *
 * Sound and speech use the ALARM stream so they still play when the phone is on
 * silent or do-not-disturb (where notification sounds are muted).
 */
class Alerter(private val ctx: Context) {

    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    init {
        tts = TextToSpeech(ctx) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                tts?.setLanguage(Locale.US)
                tts?.setAudioAttributes(ALARM)
            }
        }
    }

    fun alert(from: Int, to: Int, test: Boolean = false) {
        val line = if (test) "Test. Search results changed from $from to $to"
                   else "Search results changed from $from to $to"
        fire(if (test) "Test alert" else "Search results: $from → $to", line, line)
    }

    /** Same number of results, but different trips. */
    fun alertList(total: Int, detail: String?) =
        fire("Trip list changed", detail ?: "Still $total results, but the trips are different",
            "Trip list changed. Still $total results.")

    private fun fire(title: String, text: String, spoken: String) {
        playSound()
        vibrate()
        if (Prefs.speak(ctx)) main.postDelayed({
            if (ttsReady) tts?.speak(spoken, TextToSpeech.QUEUE_FLUSH, Bundle(), "change")
        }, 1800)
        notify(title, text)
    }

    /** Short sound to confirm the snapshot was taken. */
    fun blip() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_ALARM, 80)
            tg.startTone(ToneGenerator.TONE_PROP_ACK, 300)
            main.postDelayed({ tg.release() }, 500)
        } catch (e: Exception) { }
    }

    private fun playSound() {
        val uri: Uri? = Prefs.soundUri(ctx)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
        if (uri == null) { beep(); return }
        try {
            val mp = MediaPlayer()
            mp.setAudioAttributes(ALARM)
            mp.setDataSource(ctx, uri)
            mp.setOnPreparedListener { it.start() }
            mp.setOnErrorListener { p, _, _ -> p.release(); beep(); true }
            mp.prepareAsync()
            // Long alarm sounds loop or run on; cut them off after a few seconds.
            main.postDelayed({
                try { if (mp.isPlaying) mp.stop() } catch (e: Exception) { }
                mp.release()
            }, 3500)
        } catch (e: Exception) {
            beep()
        }
    }

    private fun beep() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_ALARM, 100)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 600)
            main.postDelayed({ tg.release() }, 800)
        } catch (e: Exception) { }
    }

    @Suppress("DEPRECATION")
    private fun vibrate() {
        try {
            val v = ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 400, 200, 400), -1), ALARM)
        } catch (e: Exception) { }
    }

    private fun notify(title: String, text: String) {
        try {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Search results alerts", NotificationManager.IMPORTANCE_HIGH)
                        .apply { setSound(null, null) } // the alert plays its own sound
                )
            }
            val n = Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .build()
            nm.notify(1, n)
        } catch (e: SecurityException) {
            // notifications not allowed; sound, vibration and speech still work
        }
    }

    fun shutdown() {
        main.removeCallbacksAndMessages(null)
        tts?.shutdown()
    }

    companion object {
        private const val CHANNEL = "alerts"
        val ALARM: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
    }
}
