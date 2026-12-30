package com.snowwindow.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SnowSecurityTest {
    @Test
    fun detectProviderRecognizesGeminiAndOpenAi() {
        assertEquals("gemini", SecretUtils.detectProvider("AIzaSyFakeKeyValue1234567890"))
        assertEquals("openai", SecretUtils.detectProvider("sk-projFakeOpenAiValue98765432"))
        assertNull(SecretUtils.detectProvider("invalid"))
        assertNull(SecretUtils.detectProvider(""))
    }

    @Test
    fun maskAndScrubProtectKeysAndRtspPasswords() {
        assertEquals("AIza••••7890", SecretUtils.maskKey("AIzaSyFakeKeyValue1234567890"))
        assertEquals("••••", SecretUtils.maskKey("tiny"))

        val raw = "Error AIzaSyFakeKeyValue1234567890 sk-projFakeOpenAiValue98765432 rtsp://tapo:MySecret@192.168.1.5:554/stream1"
        val clean = SecretUtils.scrubSecrets(raw)
        assertFalse(clean.contains("AIzaSyFakeKeyValue1234567890"))
        assertFalse(clean.contains("sk-projFakeOpenAiValue98765432"))
        assertFalse(clean.contains("MySecret"))
        assertTrue(clean.contains("[REDACTED]"))
    }

    @Test
    fun tapoConfigEncodesAndRedactsSafely() {
        val cfg = TapoConfig(host = "192.168.1.25", username = "snowcam", password = "p@ss word!", stream = "stream1")
        assertTrue(cfg.buildRtspUrl().startsWith("rtsp://snowcam:"))
        assertFalse(cfg.redactedUrl().contains("p@ss"))
        assertTrue(cfg.redactedUrl().contains("***@192.168.1.25:554/stream1"))
    }

    @Test
    fun presetsProduceValidBoundedStates() {
        val base = SnowState()
        for (p in SnowPresets.ALL) {
            val s = p.apply(base)
            assertTrue(s.groundSnow in 0f..1f)
            assertTrue(s.snowfall in 0f..1f)
            assertTrue(s.wind in -1f..1f)
            assertTrue(s.frost in 0f..1f)
            assertTrue(s.haze in 0f..1f)
        }
    }

    @Test
    fun migrateLegacyStateHealsShaderFallbackAndResetsLegacyLightingAdapt() {
        val legacy = SnowState(engineMode = "shader", autoNudgeFallback = true, lightingAdapt = 0.75f)
        val healed = SnowState.migrateLegacyState(legacy, schemaVersion = 1, hasCustomTwin = true)
        assertEquals("twin", healed.engineMode)
        assertFalse(healed.autoNudgeFallback)
        assertEquals(0.45f, healed.lightingAdapt, 0.001f)

        val currentCustom = SnowState(engineMode = "twin", autoNudgeFallback = false, lightingAdapt = 0.60f)
        val preserved = SnowState.migrateLegacyState(currentCustom, schemaVersion = SnowState.CURRENT_SCHEMA_VERSION, hasCustomTwin = true)
        assertEquals("twin", preserved.engineMode)
        assertFalse(preserved.autoNudgeFallback)
        assertEquals(0.60f, preserved.lightingAdapt, 0.001f)

        val noTwin = SnowState.migrateLegacyState(legacy, schemaVersion = 1, hasCustomTwin = false)
        assertEquals("twin", noTwin.engineMode)
        assertFalse(noTwin.autoNudgeFallback)
        assertEquals(0.45f, noTwin.lightingAdapt, 0.001f)
    }
}
