package com.snowwindow.tv

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SnowMakerTest {
    @get:Rule val tmp = TemporaryFolder()
    private val key = "gemini" to "AIzaSyFakeKeyValue1234567890"

    private open class FakeWork(var folder: File) : SnowMaker.Work {
        override fun dir() = folder
        val steps = mutableListOf<String>()
        var slot = "day"
        var live: Long? = 60_000L
        var paused = 0L
        var pictures = 0
        override fun viewReadyMs(): Long? = live
        override fun captureFrame(): ByteArray? = byteArrayOf(1)
        override fun slotNow() = slot
        override fun isVeryDark() = false
        override fun makeSnowy(frame: ByteArray, slot: String, key: Pair<String, String>) = byteArrayOf(2)
        override fun makeDepth(frame: ByteArray, key: Pair<String, String>) = byteArrayOf(3)
        override fun onProgress(status: JSONObject) { steps += status.getString("step") }
        override fun onPicture(slot: String, key: Pair<String, String>, keepKey: Boolean) { pictures++ }
        override fun onFinished() {}
        override fun pause(ms: Long) { paused = ms }
    }

    private fun file(name: String) = File(tmp.root, name)
    private fun run(work: FakeWork) = SnowMaker(work).also { assertTrue(it.begin()); it.run(key, true) }

    @Test
    fun makesBothPicturesAndClearsTheOldView() {
        file(SnowMaker.SNOWY_NIGHT).writeBytes(byteArrayOf(9))
        file(SnowMaker.BASE_NIGHT).writeBytes(byteArrayOf(9))
        val work = FakeWork(tmp.root)
        run(work)
        assertEquals(listOf("picture", "depth", "done"), work.steps)
        assertArrayEquals(byteArrayOf(1), file(SnowMaker.BASE_DAY).readBytes())
        assertArrayEquals(byteArrayOf(2), file(SnowMaker.SNOWY_DAY).readBytes())
        assertArrayEquals(byteArrayOf(3), file(SnowMaker.DEPTH).readBytes())
        assertFalse(file(SnowMaker.SNOWY_NIGHT).exists())
        assertFalse(file(SnowMaker.BASE_NIGHT).exists())
    }

    @Test
    fun aFailureKeepsTheOldPicturesAndHidesTheKey() {
        for (n in listOf(SnowMaker.SNOWY_DAY, SnowMaker.SNOWY_NIGHT, SnowMaker.DEPTH)) file(n).writeBytes(byteArrayOf(9))
        val work = object : FakeWork(tmp.root) {
            override fun makeSnowy(frame: ByteArray, slot: String, key: Pair<String, String>): ByteArray =
                throw RuntimeException("API key not valid: ${key.second}")
        }
        val maker = run(work)
        assertEquals("error", maker.status.getString("step"))
        assertTrue(maker.status.getString("message").startsWith("That key didn't work"))
        assertFalse(maker.status.toString().contains(key.second))
        assertEquals(0, work.pictures)
        for (n in listOf(SnowMaker.SNOWY_DAY, SnowMaker.SNOWY_NIGHT, SnowMaker.DEPTH)) assertArrayEquals(byteArrayOf(9), file(n).readBytes())
        assertTrue("can try again", maker.begin())
    }

    @Test
    fun aMissingDepthPictureDoesNotSpoilTheSnow() {
        file(SnowMaker.DEPTH).writeBytes(byteArrayOf(9))
        val maker = run(object : FakeWork(tmp.root) {
            override fun makeDepth(frame: ByteArray, key: Pair<String, String>): ByteArray = throw RuntimeException("busy")
        })
        assertEquals("done", maker.status.getString("step"))
        assertTrue(maker.status.getString("detail").contains("busy"))
        assertFalse("the old view's depth no longer fits", file(SnowMaker.DEPTH).exists())
    }

    @Test
    fun neverPaysWithoutACameraPictureOrTwiceAtOnce() {
        val off = FakeWork(tmp.root).apply { live = null }
        assertEquals("error", run(off).status.getString("step"))
        assertEquals(0, off.pictures)

        val fresh = FakeWork(tmp.root).apply { live = 2_000L }
        run(fresh)
        assertEquals(SnowMaker.SETTLE_MS - 2_000L, fresh.paused)

        val maker = SnowMaker(FakeWork(tmp.root))
        assertTrue(maker.begin())
        assertFalse(maker.begin())
    }

    @Test
    fun cameraProblemsReadLikeAPersonWroteThem() {
        assertTrue(PlainWords.camera("reconnecting", "RtspPlaybackException: DESCRIBE 401").contains("password"))
        assertTrue(PlainWords.camera("reconnecting", "SocketTimeoutException").contains("plugged in"))
        assertEquals("Your camera is connected.", PlainWords.camera("live", ""))
    }
}
