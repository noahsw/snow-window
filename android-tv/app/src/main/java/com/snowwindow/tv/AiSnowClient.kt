package com.snowwindow.tv

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

/**
 * Calls Google Gemini (gemini-nano-banana-3 at 2K, falling back to gemini-nano-banana-2.1 / gemini-2.5-flash-image)
 * or OpenAI (gpt-image-2.6-sunburst, falling back to gpt-image-2.6-flare) via standard HttpURLConnection.
 * Supports both Day and Night camera-locked Snow Twin prompts.
 */
object AiSnowClient {
    data class TwinResult(val bytes: ByteArray, val mimeType: String, val provider: String, val model: String)

    val GEMINI_MODELS = listOf("gemini-nano-banana-3", "gemini-nano-banana-2.1", "gemini-2.5-flash-image")
    val OPENAI_MODELS = listOf("gpt-image-2.6-sunburst", "gpt-image-2.6-flare")

    fun supportsImageConfig(model: String): Boolean = !model.startsWith("gemini-2.5")

    fun isAuthError(httpCode: Int, message: String): Boolean {
        if (httpCode == 401) return true
        val lower = message.lowercase()
        return lower.contains("api_key_invalid") ||
            lower.contains("api key not valid") ||
            lower.contains("invalid api key") ||
            lower.contains("incorrect api key")
    }

    fun shouldFallback(httpCode: Int, message: String): Boolean =
        !isAuthError(httpCode, message) && httpCode in listOf(400, 403, 404, 429, 500, 503)

    private val DAY_PROMPTS = mapOf(
        "light" to "Exact pixel-aligned winter transformation of the attached photo from the identical camera angle, lens, and object positions. Add a fresh, clearly visible dusting of white snow across every visible house roof, pitched roofline, gable, eaves, porch roof, chimney cap, window ledge/sill, shed roof, fence top, deck railing, lawn, and walkway, as well as upper tree canopies, evergreen boughs, shrubs, and tree branches, letting bits of dark wood, shingles, and grass peek through. Keep every structure, window, tree trunk, and object in its exact original pixel position. Cool soft overcast winter daylight. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.",
        "cozy" to "Exact pixel-aligned winter transformation of the attached photo from the identical camera angle, lens, and object positions. Heavily blanket every visible house roof, pitched roofline, gable, eaves, porch roof, chimney cap, window ledge/sill, shed roof, fence top, deck railing, lawn, and walkway in cozy, thick, softly drifted white snow with cool slate-blue shadows. Load every tree canopy, evergreen bough, shrub, hedge, and tree branch with generous clings of natural white snow. Keep every structure, window, tree trunk, and object in its exact original pixel position. Soft overcast winter daylight. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.",
        "deep" to "Exact pixel-aligned winter transformation of the attached photo from the identical camera angle, lens, and object positions. Bury every visible house roof, pitched roofline, gable, eaves, porch roof, chimney cap, window ledge/sill, shed roof, patio, deck railing, fence top, lawn, and walkway under thick, deep, pillowy drifts of fresh white winter snow several inches deep with cool slate-blue shadows. Weigh down every tree canopy, evergreen bough, shrub, hedge, and tree branch with heavy, thick caps of freshly fallen snow. Keep every structure, window, fence post, wall, tree trunk, and camera position strictly pixel-aligned. Soft overcast winter sky. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.",
    )

    private val NIGHT_PROMPTS = mapOf(
        "light" to "Exact pixel-aligned nighttime winter transformation of the attached photo from the identical camera angle, lens, and object positions. Keep the open night sky strictly dark (deep midnight black/dark navy matching a true late-night sky — NEVER bright daytime or bright white overcast clouds) and keep unlit asphalt naturally dark. Add a clearly visible dusting of crisp moonlight-caught white snow across every visible house roof, pitched roofline, gable, eaves, porch roof, chimney cap, window ledge/sill, shed roof, fence top, deck railing, lawn, walkway, and across every tree canopy, evergreen bough, shrub, and tree branch. Let subtle winter moonlight catch the pale silvery-blue snow on rooftops and trees with gentle warm golden amber porch light or streetlamp reflections nearby and soft warm lit neighboring windows if visible. Realistic dark low-light winter photography. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.",
        "cozy" to "Exact pixel-aligned nighttime winter transformation of the attached photo from the identical camera angle, lens, and object positions. Keep the open night sky strictly dark (deep midnight black/dark navy matching a true late-night sky — NEVER bright daytime or bright white overcast clouds) and keep unlit asphalt naturally dark. Even where the source frame is dark, thickly blanket every visible house roof, pitched roofline, gable, eaves, porch roof, chimney cap, window ledge/sill, shed roof, fence top, deck railing, lawn, and walkway in cozy drifted snow, and load every tree canopy, evergreen bough, shrub, hedge, and tree branch with generous visible white snow. Let subtle cool winter moonlight illuminate the snow-covered roofs, houses, and trees as crisp silvery-white and slate-blue snow (while the night sky above stays genuinely dark), accented by gentle warm amber porch light and streetlamp glow spilling onto nearby snow and soft warm lit windows if visible. Realistic dark low-light winter photography. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.",
        "deep" to "Exact pixel-aligned nighttime winter transformation of the attached photo from the identical camera angle, lens, and object positions. Keep the open night sky strictly dark (deep midnight black/dark navy matching a true late-night sky — NEVER bright daytime or bright white overcast clouds) and keep unlit asphalt naturally dark. Even where the source frame is very dark, bury every visible house roof, pitched roofline, gable, eaves, porch roof, chimney cap, window ledge/sill, shed roof, patio, deck railing, fence top, lawn, and walkway under thick, deep, pillowy drifts of fresh winter snow, and weigh down every tree canopy, evergreen bough, shrub, hedge, and tree branch with heavy caps of freshly fallen snow. Let cool winter moonlight catch every snow-covered roofline, house, evergreen, and tree in crisp silvery-white and slate-blue snow while the night sky above remains deep dark midnight, with warm golden amber porch light and streetlamp reflections across snowy contours and soft warm lit windows if visible. Realistic dark low-light winter photography. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.",
    )

    const val DEPTH_MAP_PROMPT =
        "Generate a pixel-aligned grayscale relative depth map aligned 1:1 with every pixel of this photo. Encode closeness to the camera strictly as smooth linear brightness: pure white (#FFFFFF) for the closest foreground objects nearest the camera (porch railings, nearby pillars, overhangs, closest trees), smooth mid-gray (#999999 to #555555) for middle-distance yard, driveway, fences, shrubs, and nearby houses, clearly distinct dark-mid gray (#383838 to #242424) for distant houses and distant trees, and flat solid pure black (#000000) for ALL open sky, clouds, haze, and skyglow with zero cloud shapes. Strip away ALL original colors, textures, lighting, shadows, and window reflections — output ONLY a clean, smooth, anti-aliased grayscale depth map where brighter is closer and darker is farther. No text, no borders, no watermarks."

    fun promptFor(intensity: String = "cozy", timeOfDay: String = "day"): String {
        val bank = if (timeOfDay == "night") NIGHT_PROMPTS else DAY_PROMPTS
        return bank[intensity] ?: bank["cozy"]!!
    }

    fun generateSnowTwin(
        imageBytes: ByteArray,
        mimeType: String = "image/jpeg",
        intensity: String = "cozy",
        timeOfDay: String = "day",
        apiKey: String,
        preferredProvider: String = "auto",
    ): TwinResult {
        val cleanKey = apiKey.trim()
        val provider = when {
            preferredProvider == "gemini" || preferredProvider == "openai" -> preferredProvider
            else -> SecretUtils.detectProvider(cleanKey) ?: "gemini"
        }
        val prompt = promptFor(intensity, timeOfDay)
        return try {
            if (provider == "openai") {
                generateWithOpenAi(imageBytes, mimeType, prompt, cleanKey, quality = "high")
            } else {
                generateWithGemini(imageBytes, mimeType, prompt, cleanKey, imageSize = "2K")
            }
        } catch (e: Exception) {
            throw RuntimeException(SecretUtils.scrubSecrets(e.message ?: "Image generation failed"))
        }
    }

    fun generateDepthMap(
        imageBytes: ByteArray,
        mimeType: String = "image/jpeg",
        apiKey: String,
        preferredProvider: String = "auto",
    ): TwinResult {
        val cleanKey = apiKey.trim()
        val provider = when {
            preferredProvider == "gemini" || preferredProvider == "openai" -> preferredProvider
            else -> SecretUtils.detectProvider(cleanKey) ?: "gemini"
        }
        return try {
            if (provider == "openai") {
                generateWithOpenAi(imageBytes, mimeType, DEPTH_MAP_PROMPT, cleanKey, quality = "medium")
            } else {
                generateWithGemini(imageBytes, mimeType, DEPTH_MAP_PROMPT, cleanKey, imageSize = "1K")
            }
        } catch (e: Exception) {
            throw RuntimeException(SecretUtils.scrubSecrets(e.message ?: "Depth map generation failed"))
        }
    }

    private fun generateWithGemini(
        imageBytes: ByteArray,
        mimeType: String,
        prompt: String,
        apiKey: String,
        imageSize: String = "2K",
    ): TwinResult {
        var lastError = "Gemini image generation failed."
        for ((idx, model) in GEMINI_MODELS.withIndex()) {
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/${URLEncoder.encode(model, "UTF-8")}:generateContent")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 90_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("x-goog-api-key", apiKey)
            }

            val genConfig = JSONObject().put("responseModalities", JSONArray().put("IMAGE").put("TEXT"))
            if (supportsImageConfig(model)) {
                genConfig.put(
                    "imageConfig",
                    JSONObject()
                        .put("aspectRatio", "16:9")
                        .put("imageSize", imageSize),
                )
            }

            val payload = JSONObject().apply {
                put(
                    "contents",
                    JSONArray().put(
                        JSONObject().put(
                            "parts",
                            JSONArray()
                                .put(JSONObject().put("text", prompt))
                                .put(
                                    JSONObject().put(
                                        "inline_data",
                                        JSONObject()
                                            .put("mime_type", mimeType)
                                            .put("data", Base64.encodeToString(imageBytes, Base64.NO_WRAP)),
                                    ),
                                ),
                        ),
                    ),
                )
                put("generationConfig", genConfig)
            }

            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrNull()

            if (code !in 200..299) {
                val msg = json?.optJSONObject("error")?.optString("message") ?: "HTTP $code"
                lastError = "Gemini image generation failed ($model): ${SecretUtils.scrubSecrets(msg)}"
                if (idx < GEMINI_MODELS.lastIndex && shouldFallback(code, msg)) {
                    continue
                }
                throw RuntimeException(lastError)
            }

            val parts = json?.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val p = parts.optJSONObject(i) ?: continue
                    val inline = p.optJSONObject("inlineData") ?: p.optJSONObject("inline_data") ?: continue
                    val b64 = inline.optString("data", "")
                    if (b64.isNotBlank()) {
                        val outMime = inline.optString("mimeType", inline.optString("mime_type", "image/png"))
                        return TwinResult(Base64.decode(b64, Base64.DEFAULT), outMime, "gemini", model)
                    }
                }
            }
            lastError = "Gemini ($model) did not return an image."
            if (idx < GEMINI_MODELS.lastIndex) continue
        }
        throw RuntimeException(lastError)
    }

    private fun generateWithOpenAi(
        imageBytes: ByteArray,
        mimeType: String,
        prompt: String,
        apiKey: String,
        quality: String = "high",
    ): TwinResult {
        val ext = if (mimeType.contains("png")) "png" else "jpg"
        var lastError = "OpenAI image generation failed."
        for ((idx, model) in OPENAI_MODELS.withIndex()) {
            val boundary = "----SnowWindow${UUID.randomUUID()}"
            val url = URL("https://api.openai.com/v1/images/edits")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 90_000
                doOutput = true
                setRequestProperty("Authorization", "Bearer $apiKey")
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            }

            DataOutputStream(conn.outputStream).use { out ->
                fun field(name: String, value: String) {
                    out.writeBytes("--$boundary\r\n")
                    out.writeBytes("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
                    out.write(value.toByteArray(Charsets.UTF_8))
                    out.writeBytes("\r\n")
                }
                field("model", model)
                field("prompt", prompt)
                field("size", "1536x1024")
                field("quality", quality)

                out.writeBytes("--$boundary\r\n")
                out.writeBytes("Content-Disposition: form-data; name=\"image\"; filename=\"snapshot.$ext\"\r\n")
                out.writeBytes("Content-Type: $mimeType\r\n\r\n")
                out.write(imageBytes)
                out.writeBytes("\r\n--$boundary--\r\n")
            }

            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrNull()

            if (code !in 200..299) {
                val msg = json?.optJSONObject("error")?.optString("message") ?: "HTTP $code"
                lastError = "OpenAI image generation failed ($model): ${SecretUtils.scrubSecrets(msg)}"
                if (idx < OPENAI_MODELS.lastIndex && shouldFallback(code, msg)) {
                    continue
                }
                throw RuntimeException(lastError)
            }

            val first = json?.optJSONArray("data")?.optJSONObject(0)
            if (first != null) {
                val b64 = first.optString("b64_json", "")
                if (b64.isNotBlank()) {
                    return TwinResult(Base64.decode(b64, Base64.DEFAULT), "image/png", "openai", model)
                }
                val imgUrl = first.optString("url", "")
                if (imgUrl.isNotBlank()) {
                    val imgConn = (URL(imgUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 10_000
                        readTimeout = 20_000
                    }
                    val bytes = imgConn.inputStream.use { input ->
                        val baos = ByteArrayOutputStream()
                        input.copyTo(baos)
                        baos.toByteArray()
                    }
                    return TwinResult(bytes, imgConn.contentType ?: "image/png", "openai", model)
                }
            }
            lastError = "OpenAI ($model) response had no image payload."
            if (idx < OPENAI_MODELS.lastIndex) continue
        }
        throw RuntimeException(lastError)
    }
}
