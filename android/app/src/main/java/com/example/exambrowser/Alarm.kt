package com.example.exambrowser

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper

/**
 * Alarm nyaring untuk pelanggaran. Memakai jalur suara alarm (tetap bunyi walau HP mode senyap)
 * dan menaikkan volume alarm ke maksimum. Volume lama dikembalikan saat alarm dimatikan.
 */
class Alarm(private val ctx: Context) {
    private val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val h = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var tone: ToneGenerator? = null
    private var savedVolume = -1

    var active = false
        private set

    private val toneLoop = object : Runnable {
        override fun run() {
            if (!active) return
            try {
                tone?.startTone(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK, 900)
            } catch (_: Exception) {
            }
            h.postDelayed(this, 1000)
        }
    }

    fun start() {
        if (active) return
        active = true
        try {
            savedVolume = audio.getStreamVolume(AudioManager.STREAM_ALARM)
            audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
        } catch (_: Exception) {
        }

        var started = false
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val p = MediaPlayer()
            p.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            p.setDataSource(ctx, uri)
            p.isLooping = true
            p.setVolume(1f, 1f)
            p.prepare()
            p.start()
            player = p
            started = true
        } catch (_: Exception) {
            try {
                player?.release()
            } catch (_: Exception) {
            }
            player = null
        }

        if (!started) {
            try {
                tone = ToneGenerator(AudioManager.STREAM_ALARM, 100)
                h.post(toneLoop)
            } catch (_: Exception) {
            }
        }
    }

    fun stop() {
        if (!active) return
        active = false
        h.removeCallbacks(toneLoop)
        try {
            player?.stop()
        } catch (_: Exception) {
        }
        try {
            player?.release()
        } catch (_: Exception) {
        }
        player = null
        try {
            tone?.release()
        } catch (_: Exception) {
        }
        tone = null
        if (savedVolume >= 0) {
            try {
                audio.setStreamVolume(AudioManager.STREAM_ALARM, savedVolume, 0)
            } catch (_: Exception) {
            }
            savedVolume = -1
        }
    }
}
