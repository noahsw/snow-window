package com.snowwindow.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiSnowClientTest {
    @Test
    fun `model chains prioritize Nano Banana 3 and GPT Image 2_6 Sunburst`() {
        assertEquals("gemini-nano-banana-3", AiSnowClient.GEMINI_MODELS.first())
        assertTrue(AiSnowClient.GEMINI_MODELS.contains("gemini-nano-banana-2.1"))
        assertTrue(AiSnowClient.GEMINI_MODELS.contains("gemini-2.5-flash-image"))

        assertEquals("gpt-image-2.6-sunburst", AiSnowClient.OPENAI_MODELS.first())
        assertTrue(AiSnowClient.OPENAI_MODELS.contains("gpt-image-2.6-flare"))
    }

    @Test
    fun `supportsImageConfig skips legacy gemini-2_5 models`() {
        assertTrue(AiSnowClient.supportsImageConfig("gemini-nano-banana-3"))
        assertTrue(AiSnowClient.supportsImageConfig("gemini-nano-banana-2.1"))
        assertFalse(AiSnowClient.supportsImageConfig("gemini-2.5-flash-image"))
    }

    @Test
    fun `shouldFallback retries on availability codes but never on invalid auth keys`() {
        assertTrue(AiSnowClient.shouldFallback(404, "Model not found"))
        assertTrue(AiSnowClient.shouldFallback(403, "Permission denied"))
        assertTrue(AiSnowClient.shouldFallback(429, "Quota exceeded"))
        assertFalse(AiSnowClient.shouldFallback(401, "Unauthorized"))
        assertFalse(AiSnowClient.shouldFallback(400, "API key not valid. Please pass a valid API key."))
        assertFalse(AiSnowClient.shouldFallback(403, "API_KEY_INVALID"))
    }

    @Test
    fun `day and night prompts cover houses roofs and trees without OLED jargon`() {
        for (tod in listOf("day", "night")) {
            for (intensity in listOf("cozy", "deep")) {
                val p = AiSnowClient.promptFor(intensity, tod).lowercase()
                assertTrue("Expected house and roof in $tod/$intensity", p.contains("house") && p.contains("roof"))
                assertTrue("Expected tree and branch in $tod/$intensity", p.contains("tree") && p.contains("branch"))
                assertFalse("Did not expect OLED jargon in $tod/$intensity", p.contains("oled"))
                if (tod == "night") {
                    assertTrue("Expected dark night sky in night/$intensity", p.contains("night sky") && p.contains("dark"))
                    assertFalse("Did not expect luminous overcast in night/$intensity", p.contains("luminous overcast"))
                }
            }
        }
    }

    @Test
    fun `depth map prompt specifies grayscale depth output and SnowState defaults depthOcclusion true`() {
        val dp = AiSnowClient.DEPTH_MAP_PROMPT.lowercase()
        assertTrue("Expected grayscale depth map guidance", dp.contains("grayscale") && dp.contains("depth map"))
        assertTrue("Expected white foreground mapping", dp.contains("#ffffff") || dp.contains("pure white"))
        assertTrue("Expected flat black clouds (#000000) guidance", dp.contains("#000000") && dp.contains("cloud"))

        val s0 = SnowState()
        assertTrue(s0.depthOcclusion)
        val sOff = s0.copy(depthOcclusion = false)
        assertFalse(sOff.depthOcclusion)
        for (p in SnowPresets.ALL) {
            assertFalse("Preset ${p.id} should preserve depthOcclusion", p.apply(sOff).depthOcclusion)
        }
    }

    @Test
    fun `picture switches default on, survive presets and round trip through JSON`() {
        assertTrue(SnowState().sceneDetail && SnowState().naturalDrift)
        val off = SnowState().applyJsonPatch(org.json.JSONObject("""{"sceneDetail":false,"naturalDrift":false}"""))
        assertFalse(off.sceneDetail || off.naturalDrift)
        for (p in SnowPresets.ALL) {
            val s = p.apply(off)
            assertFalse("Preset ${p.id} should keep the picture switches", s.sceneDetail || s.naturalDrift)
        }
        val loaded = SnowState().applyJsonPatch(off.toJson())
        assertFalse(loaded.sceneDetail || loaded.naturalDrift)
    }
}
