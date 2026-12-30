package com.snowwindow.tv

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraConfigTest {
    private fun problem(address: String) = assertThrows(CameraConfig.Problem::class.java) { CameraConfig.parse(address) }.message!!

    @Test
    fun readsWhatPeopleType() {
        assertEquals(CameraConfig.Typed("192.168.1.20", null, null, null, null), CameraConfig.parse(" 192.168.1.20 "))
        assertEquals(CameraConfig.Typed("camera.local", 8554, "yard", null, null), CameraConfig.parse("camera.local:8554/yard"))
        assertEquals(
            CameraConfig.Typed("10.0.0.5", 554, "cam/realmonitor?channel=1&subtype=0", "admin", "p@ss/1"),
            CameraConfig.parse("RTSP://admin:p%40ss%2F1@10.0.0.5:554/cam/realmonitor?channel=1&subtype=0"),
        )
        // A login pasted without encoding
        assertEquals("a@b%c+d", CameraConfig.parse("rtsp://me:a@b%c+d@10.0.0.5/live").password)
        assertEquals("[fe80::1]", CameraConfig.parse("rtsp://[fe80::1]:8554/live").host)
        assertNull(CameraConfig.parse("rtsp://[fe80::1]").port)
    }

    @Test
    fun explainsAddressesThatCannotWork() {
        assertTrue("web address" in problem("http://192.168.1.20/video"))
        assertTrue("encrypted" in problem("rtsps://192.168.1.1:7441/abc"))
        for (bad in listOf("my camera", "192.168.1.20:99999", "10.0.0.5/a\r\nb", "")) assertTrue(problem(bad).isNotBlank())
    }

    @Test
    fun validatesLogin() {
        val ok = CameraConfig(host = "192.168.86.90", username = "yard", password = "good_password_123")
        assertNull(CameraConfig.validate(ok))
        assertNull(CameraConfig.validate(ok.copy(username = "", password = "")))
        assertTrue("email" in CameraConfig.validate(ok.copy(username = "user@example.com"))!!)
        assertTrue("@" in CameraConfig.validate(ok.copy(password = "bad@password"))!!)
        assertTrue(CameraConfig.validate(ok.copy(host = "  "))!!.isNotBlank())
    }

    @Test
    fun knowsTheSmallerVideoOfCommonMakes() {
        val pairs = mapOf(
            "stream1" to "stream2",
            "Preview_01_main" to "Preview_01_sub",
            "h264Preview_02_main" to "h264Preview_02_sub",
            "Streaming/Channels/101" to "Streaming/Channels/102",
            "Streaming/channels/1601" to "Streaming/channels/1602",
            "cam/realmonitor?channel=3&subtype=0" to "cam/realmonitor?channel=3&subtype=1",
            "unicast/c2/s0/live" to "unicast/c2/s1/live",
        )
        for ((full, low) in pairs) assertEquals(low, CameraConfig(path = full).lowPath)
        for (path in listOf("stream2", "live", "", "Streaming/Channels/102")) assertNull(path, CameraConfig(path = path).lowPath)
        val odd = CameraConfig(host = "10.0.0.5", path = "live", lowQuality = true)
        assertEquals("rtsp://10.0.0.5:554/live", odd.buildRtspUrl())
    }

    @Test
    fun keepsSecretsInUnfamiliarPathsOutOfLogs() {
        val cfg = CameraConfig(host = "10.0.0.5", username = "me", password = "hunter2", path = "user=me_password=hunter2_channel=1.sdp")
        assertFalse("hunter2" in cfg.redactedUrl())
        assertTrue("hunter2" in cfg.buildRtspUrl())
    }

    @Test
    fun tellsViewsApart() {
        val first = CameraConfig(host = "10.0.0.5", path = "Streaming/Channels/101")
        assertEquals(first.viewId(), first.copy(username = "other", lowQuality = true).viewId())
        assertNotEquals(first.viewId(), first.copy(path = "Streaming/Channels/201").viewId())
    }

    @Test
    fun aCameraSavedByAnOlderVersionStillOpensTheSameVideo() {
        val old = SnowState().applyJsonPatch(JSONObject().put("source", "tapo"))
        assertEquals("camera", old.source)
        assertEquals("rtsp://u:p@10.0.0.5:554/stream1", CameraConfig(host = "10.0.0.5", username = "u", password = "p").buildRtspUrl())
        assertEquals("photo", SnowState().applyJsonPatch(JSONObject().put("source", "photo")).source)
        assertEquals("demo", SnowState().applyJsonPatch(JSONObject().put("source", "nonsense")).source)
    }
}
