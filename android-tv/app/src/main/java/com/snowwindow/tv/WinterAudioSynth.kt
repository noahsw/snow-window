package com.snowwindow.tv

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.Random
import kotlin.concurrent.Volatile
import kotlin.math.PI
import kotlin.math.sin

/**
 * Procedural stereo winter wind + cozy fireplace crackle synthesizer using AudioTrack.
 */
class WinterAudioSynth {
    private val sampleRate = 44100
    private var track: AudioTrack? = null
    private var worker: Thread? = null

    @Volatile private var running = false
    @Volatile private var enabled = false
    @Volatile private var windVolume = 0.55f
    @Volatile private var fireVolume = 0.35f
    @Volatile private var windStrength = 0.32f
    @Volatile private var gustLevel = 0f

    fun update(
        enabled: Boolean,
        wind: Float,
        windVolume: Float,
        fireplaceVolume: Float,
        gust: Float,
    ) {
        this.enabled = enabled
        this.windStrength = kotlin.math.abs(wind).coerceIn(0f, 1f)
        this.windVolume = windVolume.coerceIn(0f, 1f)
        this.fireVolume = fireplaceVolume.coerceIn(0f, 1f)
        this.gustLevel = gust.coerceIn(0f, 1.5f)
        if (enabled && !running) start()
    }

    @Synchronized
    fun start() {
        if (running) return
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(4096)

        val audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build(),
            )
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        track = audioTrack
        running = true
        audioTrack.play()

        worker = Thread({
            val rng = Random()
            val frames = 1024
            val pcm = ShortArray(frames * 2)
            var b0L = 0f; var b1L = 0f; var b2L = 0f
            var b0R = 0f; var b1R = 0f; var b2R = 0f
            var lpWindL = 0f; var lpWindR = 0f
            var lpFire = 0f
            var phase = 0.0
            var masterGain = 0f
            var crackleEnv = 0f
            var crackleSamplesLeft = 0

            while (running) {
                val targetGain = if (enabled) 1f else 0f
                val wVol = windVolume
                val fVol = fireVolume
                val wEnergy = (0.30f + windStrength * 0.72f + gustLevel * 0.65f).coerceIn(0f, 1.5f)

                for (i in 0 until frames) {
                    masterGain += (targetGain - masterGain) * 0.0005f
                    if (masterGain < 0.0002f && !enabled) {
                        pcm[i * 2] = 0
                        pcm[i * 2 + 1] = 0
                        continue
                    }

                    phase += 0.11 / sampleRate
                    val lfo = 0.55f + 0.45f * sin(phase * 2.0 * PI).toFloat()

                    val whiteL = rng.nextFloat() * 2f - 1f
                    val whiteR = rng.nextFloat() * 2f - 1f

                    // Simple Paul Kellet pink approximation
                    b0L = 0.997f * b0L + whiteL * 0.029f
                    b1L = 0.985f * b1L + whiteL * 0.032f
                    b2L = 0.950f * b2L + whiteL * 0.048f
                    val pinkL = (b0L + b1L + b2L + whiteL * 0.18f) * 0.6f

                    b0R = 0.997f * b0R + whiteR * 0.029f
                    b1R = 0.985f * b1R + whiteR * 0.032f
                    b2R = 0.950f * b2R + whiteR * 0.048f
                    val pinkR = (b0R + b1R + b2R + whiteR * 0.18f) * 0.6f

                    val alphaW = (0.04f + 0.07f * lfo + gustLevel * 0.08f).coerceIn(0.02f, 0.35f)
                    lpWindL += (pinkL - lpWindL) * alphaW
                    lpWindR += (pinkR - lpWindR) * alphaW

                    // Warm hearth rumble + occasional wood pops
                    lpFire += ((pinkL + pinkR) * 0.5f - lpFire) * 0.015f
                    if (crackleSamplesLeft <= 0 && rng.nextInt(9500) == 0) {
                        crackleSamplesLeft = 180 + rng.nextInt(650)
                        crackleEnv = 0.25f + rng.nextFloat() * 0.55f
                    }
                    var pop = 0f
                    if (crackleSamplesLeft > 0) {
                        pop = (rng.nextFloat() * 2f - 1f) * crackleEnv
                        crackleEnv *= 0.988f
                        crackleSamplesLeft--
                    }

                    val outL = (lpWindL * wVol * wEnergy * 0.85f + (lpFire * 0.65f + pop * 0.28f) * fVol) * masterGain
                    val outR = (lpWindR * wVol * wEnergy * 0.85f + (lpFire * 0.65f + pop * 0.24f) * fVol) * masterGain

                    pcm[i * 2] = (outL.coerceIn(-0.95f, 0.95f) * 32767f).toInt().toShort()
                    pcm[i * 2 + 1] = (outR.coerceIn(-0.95f, 0.95f) * 32767f).toInt().toShort()
                }
                audioTrack.write(pcm, 0, pcm.size)
            }
        }, "SnowWindowAudio").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun stop() {
        running = false
        worker?.let {
            try { it.join(300) } catch (_: InterruptedException) {}
        }
        worker = null
        track?.let {
            try {
                it.pause()
                it.flush()
                it.release()
            } catch (_: Exception) {}
        }
        track = null
    }
}
