package com.example.vision

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * 門口提示音「叮咚」（熟客來店提醒店員）：自己合成，不用音檔。和網頁版 web/js/chime.js 相同的聲音。
 * 兩個音：E6（1319 Hz）→ C6（1047 Hz），各約 0.45 秒、指數衰減，加一點泛音像門鈴。
 */
object Chime {
    private const val TAG = "Chime"
    private const val RATE = 22050
    private val pcm: ShortArray by lazy {
        val notes = listOf(1318.5 to 0.0, 1046.5 to 0.42)
        val n = (RATE * 1.1).toInt()
        ShortArray(n) { i ->
            val t = i.toDouble() / RATE
            var v = 0.0
            for ((f, start) in notes) {
                val u = t - start
                if (u < 0) continue
                val env = exp(-u * 5.0) * minOf(1.0, u * 200)   // 2.5 毫秒起音，避免爆音
                v += env * (sin(2 * PI * f * u) + 0.3 * sin(2 * PI * f * 2 * u) + 0.1 * sin(2 * PI * f * 3 * u))
            }
            (v * 0.45 * Short.MAX_VALUE).coerceIn(-32767.0, 32767.0).toInt().toShort()
        }
    }

    /** 播一次（任何執行緒都可以；不等播完） */
    fun play() {
        try {
            val data = pcm
            val t = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(data.size * 2)
                .build()
            t.write(data, 0, data.size)
            t.setNotificationMarkerPosition(data.size - 1)
            t.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
                override fun onMarkerReached(track: AudioTrack) { track.release() }
                override fun onPeriodicNotification(track: AudioTrack) {}
            })
            t.play()
        } catch (e: Throwable) {
            Log.w(TAG, "提示音播放失敗", e)
        }
    }
}
