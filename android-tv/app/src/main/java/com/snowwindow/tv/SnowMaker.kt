package com.snowwindow.tv

import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * "Make it snow": one tap creates the snowy picture for the current light, then the depth picture that lets snow
 * fall behind trees and roofs. It runs on the TV, so it finishes even if the phone goes to sleep.
 *
 * It always starts the view over, because pictures of an old view don't line up with a new one. Nothing is replaced
 * until the new picture has arrived.
 */
class SnowMaker(private val work: Work) {
    interface Work {
        /** The folder for the view on screen. */
        fun dir(): File
        /** How long the camera or photo has been showing, or null when there is no picture to work from. */
        fun viewReadyMs(): Long?
        fun captureFrame(): ByteArray?
        fun slotNow(): String
        fun isVeryDark(): Boolean
        fun makeSnowy(frame: ByteArray, slot: String, key: Pair<String, String>): ByteArray
        fun makeDepth(frame: ByteArray, key: Pair<String, String>): ByteArray
        fun onProgress(status: JSONObject)
        /** The new picture is saved. [keepKey]: the picture for the other time of day may follow by itself. */
        fun onPicture(slot: String, key: Pair<String, String>, keepKey: Boolean)
        fun onFinished()
        fun pause(ms: Long) = Thread.sleep(ms)
    }

    /** Shared with automatic captures, so two pictures are never paid for at once. */
    val busy = AtomicBoolean(false)

    @Volatile var status: JSONObject = describe("idle")
        private set

    private fun describe(step: String, message: String = "", detail: String = ""): JSONObject =
        JSONObject().put("step", step).put("message", message).put("detail", detail)

    private fun report(step: String, message: String = "", detail: String = "") {
        status = describe(step, message, detail)
        work.onProgress(status)
    }

    /** Claims the job. Returns false if a picture is already being made; otherwise call [run] next. */
    fun begin(): Boolean {
        if (!busy.compareAndSet(false, true)) return false
        report("picture", "Making your yard snowy. This takes about a minute.")
        return true
    }

    /** Runs to the end on the calling thread. */
    fun run(key: Pair<String, String>, keepKey: Boolean) {
        try {
            val dir = work.dir()
            val liveMs = work.viewReadyMs()
            if (liveMs == null) {
                report("error", "There's no picture to work from yet. Check your camera, then try again.")
                return
            }
            // The first seconds of a new camera are still settling, and the app needs them to tell day from night
            if (liveMs < SETTLE_MS) work.pause(SETTLE_MS - liveMs)
            val frame = work.captureFrame()
            if (frame == null || work.viewReadyMs() == null || work.dir() != dir) {
                report("error", "There's no picture to work from yet. Check your camera, then try again.")
                return
            }
            val slot = work.slotNow()
            val snowy = work.makeSnowy(frame, slot, key)
            replaceView(dir, slot, frame, snowy)
            work.onPicture(slot, key, keepKey)

            var detail = ""
            report("depth", "Nearly done. Working out which trees and roofs are close.")
            try {
                save(dir, DEPTH, work.makeDepth(if (work.isVeryDark()) snowy else frame, key))
            } catch (e: Exception) {
                // The snow still looks right without it, so this is not worth a warning
                detail = "Depth picture failed: " + SecretUtils.scrubSecrets(e.message)
            }
            work.onFinished()
            report("done", "It's snowing.", detail)
        } catch (e: Exception) {
            val raw = SecretUtils.scrubSecrets(e.message ?: e.javaClass.simpleName)
            report("error", PlainWords.picture(raw), raw)
        } finally {
            busy.set(false)
        }
    }

    private fun replaceView(dir: File, slot: String, frame: ByteArray, snowy: ByteArray) {
        val night = slot == "night"
        save(dir, if (night) BASE_NIGHT else BASE_DAY, frame)
        save(dir, if (night) SNOWY_NIGHT else SNOWY_DAY, snowy)
        for (old in listOf(if (night) BASE_DAY else BASE_NIGHT, if (night) SNOWY_DAY else SNOWY_NIGHT, DEPTH)) {
            File(dir, old).delete()
        }
    }

    private fun save(dir: File, name: String, bytes: ByteArray) {
        val tmp = File(dir, "$name.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(File(dir, name))) throw java.io.IOException("Could not save $name")
    }

    companion object {
        const val SETTLE_MS = 12_000L
        const val SNOWY_DAY = "snow-twin.img"
        const val SNOWY_NIGHT = "snow-twin-night.img"
        const val BASE_DAY = "base-snapshot.img"
        const val BASE_NIGHT = "base-snapshot-night.img"
        const val DEPTH = "depth-map.img"
        val ALL_FILES = listOf(SNOWY_DAY, SNOWY_NIGHT, BASE_DAY, BASE_NIGHT, DEPTH)
    }
}
