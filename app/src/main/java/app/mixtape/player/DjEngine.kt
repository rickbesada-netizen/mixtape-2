package app.mixtape.player

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import app.mixtape.data.Settings
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * DJ mode's sound: while a DJ mix plays (its songs carry [PlaybackService.EXTRA_DJ]), each song
 * fades out at its end and the next fades in, silent gaps are cut, and the DJ voice introduces
 * songs with the music turned down underneath ("ducking").
 */
class DjEngine(
    context: Context,
    private val player: ExoPlayer,
    private val settings: Settings,
    /** Whether the phone (not a TV / speaker) is playing, so volume and voice apply. */
    private val playingHere: () -> Boolean,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingIntro: String? = null
    @Volatile private var speaking = false
    private var active = false
    private var volume = 1f

    private val tick = object : Runnable {
        override fun run() {
            update()
            handler.postDelayed(this, 80)
        }
    }

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                val t = tts ?: return@TextToSpeech
                t.language = Locale.getDefault().takeIf { t.isLanguageAvailable(it) >= TextToSpeech.LANG_AVAILABLE } ?: Locale.US
                t.setSpeechRate(1.03f)
                t.setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) { speaking = true }
                    override fun onDone(utteranceId: String?) { speaking = false }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) { speaking = false }
                })
                pendingIntro?.let { speak(it) }
                pendingIntro = null
            }
        }
        handler.post(tick)
    }

    private fun isDj(item: MediaItem?) = item?.mediaMetadata?.extras?.getBoolean(PlaybackService.EXTRA_DJ, false) == true

    private fun update() {
        val dj = isDj(player.currentMediaItem) && playingHere()
        if (!dj) {
            if (active) {
                active = false
                player.skipSilenceEnabled = false
                setVolume(1f)
                tts?.stop()
                speaking = false
            }
            return
        }
        if (!active) {
            active = true
            player.skipSilenceEnabled = true // no dead air between songs
        }
        // Party DJ (best parts): quick mix-outs, and a fast fade-in since it starts mid-song.
        val party = (player.currentMediaItem?.mediaMetadata?.extras?.getLong(PlaybackService.EXTRA_DJ_END, -1L) ?: -1L) > 0
        val fadeMs = (settings.djFadeSec.value * 1000L).let { if (party) minOf(it, 3_000L) else it }
        val pos = player.currentPosition.coerceAtLeast(0)
        val dur = player.duration
        var target = 1f
        if (fadeMs > 0) {
            // Fade out over the last few seconds when another song follows...
            if (dur > 0 && player.hasNextMediaItem()) {
                val left = dur - pos
                if (left < fadeMs) target = min(target, max(0.08f, left.toFloat() / fadeMs))
            }
            // ...and bring the new one in gently.
            val fadeIn = if (party) 900L else min(fadeMs, 3_000L)
            if (pos < fadeIn) target = min(target, 0.3f + 0.7f * pos / fadeIn)
        }
        if (speaking) target = min(target, 0.22f)
        // Ease towards the target so changes never click.
        setVolume(volume + (target - volume) * 0.35f)
    }

    private fun setVolume(v: Float) {
        volume = v.coerceIn(0f, 1f)
        if (player.volume != volume) player.volume = volume
    }

    /** A new song started: the DJ introduces it if this song has words for the DJ. */
    fun onTransition(item: MediaItem?) {
        if (!isDj(item) || !playingHere() || !settings.djVoice.value) return
        val intro = item?.mediaMetadata?.extras?.getString(PlaybackService.EXTRA_DJ_INTRO)?.takeIf { it.isNotBlank() } ?: return
        if (ttsReady) speak(intro) else pendingIntro = intro
    }

    private fun speak(text: String) {
        val t = tts ?: return
        speaking = true
        t.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), "dj-" + System.nanoTime())
    }

    fun release() {
        handler.removeCallbacks(tick)
        runCatching { tts?.stop(); tts?.shutdown() }
        tts = null
    }
}
