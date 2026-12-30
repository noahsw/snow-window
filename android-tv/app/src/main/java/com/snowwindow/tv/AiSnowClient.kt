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
 * Calls Google Gemini (gemini-2.5-flash-image) or OpenAI (gpt-image-1) via standard HttpsURLConnection.
 * Supports both Day and Night camera-locked Snow Twin prompts.
 */
object AiSnowClient {
    data class TwinResult(val bytes: ByteArray, val mimeType: String, val provider: String)

    private val DAY_PROMPTS = mapOf(
        "light" to "Exact pixel-aligned winter transformation of the attached photo from the identical camera angle, lens, and object positions. Add a light, fresh dusting of natural white snow across the lawn, walkway, deck railing tops, roof surfaces, fence tops, and upper tree branches, letting bits of grass and dark wood still peek through. Keep all structures, sky, and camera framing identical. Cool soft overcast winter lighting. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.",
        "cozy" to "Exact pixel-aligned winter transformation of the attached photo from the identical camera angle, lens, and object positions. Cover the ground, lawn, walkway, deck railing tops, fence top edge, roofs, and tree branches in cozy, natural, softly drifted white snow with cool slate-blue shadows. Keep every structure, window, tree trunk, and object in its exact original pixel position. Soft overcast winter daylight. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.",
        "deep" to "Exact pixel-aligned winter transformation of the attached photo from the identical camera angle, lens, and object positions. Cover the ground, lawn, walkway, patio, deck railings, fence top, roofs, evergreens, and tree branches in thick, deep, freshly drifted winter snow several inches deep with natural pillowy curves and cool slate-blue shadows. Keep every structure, fence post, wall, and camera position pixel-aligned. Soft overcast winter sky. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.",
    )

    private val NIGHT_PROMPTS = mapOf(
        "light" to "Exact pixel-aligned nighttime winter transformation of the attached photo from the identical camera angle, lens, and object positions. Add a light dusting of snow on the ground, walkway, deck railings, fence tops, roofs, and upper branches. Transform the lighting to serene winter night: deep twilight-blue overcast night sky, subtle warm golden porch light glow near structures, soft warm lit neighboring windows if visible, and cool moonlit slate-blue shadows. Realistic low-light photography with rich dark blacks. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.",
        "cozy" to "Exact pixel-aligned nighttime winter transformation of the attached photo from the identical camera angle, lens, and object positions. Cover the ground, lawn, walkway, deck railing tops, fence top edge, roofs, and tree branches in cozy drifted snow under serene winter night lighting: deep twilight-blue night sky, subtle warm golden amber porch light spilling onto nearby snow and railings, soft warm lit windows in neighboring buildings if visible, and cool moonlit slate-blue shadows across the yard. Realistic low-light photography with rich OLED blacks. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.",
        "deep" to "Exact pixel-aligned nighttime winter transformation of the attached photo from the identical camera angle, lens, and object positions. Cover the ground, lawn, walkway, deck railings, fence top, roofs, evergreens, and branches in thick, deep freshly drifted snow under serene winter night lighting: deep dark twilight-blue sky, warm golden amber porch light spilling across deep snowy contours, subtle warm lit neighboring windows if visible, and cool moonlit slate-blue shadows. Realistic low-light photography with rich dark blacks. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.",
    )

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
        val bank = if (timeOfDay == "night") NIGHT_PROMPTS else DAY_PROMPTS
        val prompt = bank[intensity] ?: bank["cozy"]!!
        return try {
            if (provider == "openai") {
                generateWithOpenAi(imageBytes, mimeType, prompt, cleanKey)
            } else {
                generateWithGemini(imageBytes, mimeType, prompt, cleanKey)
            }
        } catch (e: Exception) {
            throw RuntimeException(SecretUtils.scrubSecrets(e.message ?: "Image generation failed"))
        }
    }

    private fun generateWithGemini(
        imageBytes: ByteArray,
        mimeType: String,
        prompt: String,
        apiKey: String,
    ): TwinResult {
        val model = "gemini-2.5-flash-image"
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/${URLEncoder.encode(model, "UTF-8")}:generateContent")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 60_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("x-goog-api-key", apiKey)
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
            put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("IMAGE").put("TEXT")))
        }

        conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
        val json = runCatching { JSONObject(text) }.getOrNull()

        if (code !in 200..299) {
            val msg = json?.optJSONObject("error")?.optString("message") ?: "HTTP $code"
            throw RuntimeException("Gemini image generation failed: ${SecretUtils.scrubSecrets(msg)}")
        }

        val parts = json?.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
            ?: throw RuntimeException("Gemini did not return any parts.")

        for (i in 0 until parts.length()) {
            val p = parts.optJSONObject(i) ?: continue
            val inline = p.optJSONObject("inlineData") ?: p.optJSONObject("inline_data") ?: continue
            val b64 = inline.optString("data", "")
            if (b64.isNotBlank()) {
                val outMime = inline.optString("mimeType", inline.optString("mime_type", "image/png"))
                return TwinResult(Base64.decode(b64, Base64.DEFAULT), outMime, "gemini")
            }
        }
        throw RuntimeException("Gemini did not return an image.")
    }

    private fun generateWithOpenAi(
        imageBytes: ByteArray,
        mimeType: String,
        prompt: String,
        apiKey: String,
    ): TwinResult {
        val boundary = "----SnowWindow${UUID.randomUUID()}"
        val url = URL("https://api.openai.com/v1/images/edits")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 75_000
            doOutput = true
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }

        val ext = if (mimeType.contains("png")) "png" else "jpg"
        DataOutputStream(conn.outputStream).use { out ->
            fun field(name: String, value: String) {
                out.writeBytes("--$boundary\r\n")
                out.writeBytes("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
                out.write(value.toByteArray(Charsets.UTF_8))
                out.writeBytes("\r\n")
            }
            field("model", "gpt-image-1")
            field("prompt", prompt)
            field("size", "1536x1024")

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
            throw RuntimeException("OpenAI image generation failed: ${SecretUtils.scrubSecrets(msg)}")
        }

        val first = json?.optJSONArray("data")?.optJSONObject(0)
            ?: throw RuntimeException("OpenAI did not return an image.")
        val b64 = first.optString("b64_json", "")
        if (b64.isNotBlank()) {
            return TwinResult(Base64.decode(b64, Base64.DEFAULT), "image/png", "openai")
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
            return TwinResult(bytes, imgConn.contentType ?: "image/png", "openai")
        }
        throw RuntimeException("OpenAI response had no image payload.")
    }
}
