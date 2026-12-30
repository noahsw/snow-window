package com.snowwindow.tv

import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypted local store (AES-256-GCM) inside app-private filesDir plus plain state.json persistence.
 */
class LocalVault(private val dir: File) {
    private val keyFile = File(dir, ".vault-key")
    private val storeFile = File(dir, "vault.enc.json")
    private val stateFile = File(dir, "state.json")
    private val lock = Any()

    init {
        dir.mkdirs()
    }

    private fun masterKey(): SecretKeySpec {
        if (keyFile.exists()) {
            val bytes = Base64.decode(keyFile.readText().trim(), Base64.NO_WRAP)
            if (bytes.size == 32) return SecretKeySpec(bytes, "AES")
        }
        val raw = ByteArray(32)
        SecureRandom().nextBytes(raw)
        keyFile.writeText(Base64.encodeToString(raw, Base64.NO_WRAP))
        return SecretKeySpec(raw, "AES")
    }

    private fun readAll(): MutableMap<String, String> {
        val out = mutableMapOf<String, String>()
        if (!storeFile.exists()) return out
        return try {
            val json = JSONObject(storeFile.readText())
            val key = masterKey()
            val keys = json.keys()
            while (keys.hasNext()) {
                val name = keys.next()
                val obj = json.optJSONObject(name) ?: continue
                val iv = Base64.decode(obj.getString("iv"), Base64.NO_WRAP)
                val ct = Base64.decode(obj.getString("ct"), Base64.NO_WRAP)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                out[name] = String(cipher.doFinal(ct), Charsets.UTF_8)
            }
            out
        } catch (_: Exception) {
            out
        }
    }

    private fun writeAll(map: Map<String, String>) {
        if (map.isEmpty()) {
            if (storeFile.exists()) storeFile.delete()
            return
        }
        val key = masterKey()
        val rng = SecureRandom()
        val json = JSONObject()
        for ((name, value) in map) {
            val iv = ByteArray(12).also { rng.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            val ct = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            json.put(
                name,
                JSONObject()
                    .put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
                    .put("ct", Base64.encodeToString(ct, Base64.NO_WRAP)),
            )
        }
        val tmp = File(dir, "vault.enc.json.tmp")
        tmp.writeText(json.toString())
        tmp.renameTo(storeFile)
    }

    fun get(name: String): String? = synchronized(lock) { readAll()[name] }

    fun put(name: String, value: String) = synchronized(lock) {
        val m = readAll()
        m[name] = value
        writeAll(m)
    }

    fun remove(vararg names: String) = synchronized(lock) {
        val m = readAll()
        for (n in names) m.remove(n)
        writeAll(m)
    }

    fun saveState(state: SnowState) = synchronized(lock) {
        try {
            val tmp = File(dir, "state.json.tmp")
            tmp.writeText(state.toJson().put("schemaVersion", SnowState.CURRENT_SCHEMA_VERSION).toString())
            tmp.renameTo(stateFile)
        } catch (_: Exception) {}
    }

    fun loadState(): SnowState = synchronized(lock) {
        if (!stateFile.exists()) return SnowState()
        return try {
            val raw = JSONObject(stateFile.readText())
            val loaded = SnowState().applyJsonPatch(raw)
            val schemaVersion = raw.optInt("schemaVersion", 1)
            if (schemaVersion < SnowState.CURRENT_SCHEMA_VERSION) {
                val hasCustomTwin = File(dir, "snow-twin.img").exists() || File(dir, "snow-twin-night.img").exists()
                val migrated = SnowState.migrateLegacyState(loaded, schemaVersion, hasCustomTwin, readAll().containsKey(CAMERA))
                saveState(migrated)
                migrated
            } else {
                loaded
            }
        } catch (_: Exception) {
            SnowState()
        }
    }

    fun getOrCreatePairingPin(): String = synchronized(lock) {
        val existing = readAll()["pairing_pin"]
        if (!existing.isNullOrBlank() && existing.length == 4) return existing
        return rotatePairingPinLocked()
    }

    fun rotatePairingPin(): String = synchronized(lock) {
        rotatePairingPinLocked()
    }

    private fun rotatePairingPinLocked(): String {
        val pin = (1000 + SecureRandom().nextInt(9000)).toString()
        val m = readAll()
        m["pairing_pin"] = pin
        writeAll(m)
        return pin
    }

    fun saveApiKey(provider: String, apiKey: String) {
        put("ai_key_${provider.lowercase()}", apiKey.trim())
    }

    fun clearApiKeys() {
        remove("ai_key_gemini", "ai_key_openai")
    }

    fun resolveApiKey(preferred: String = "auto"): Pair<String, String>? {
        val g = get("ai_key_gemini")?.takeIf { it.isNotBlank() }
        val o = get("ai_key_openai")?.takeIf { it.isNotBlank() }
        return when (preferred.lowercase()) {
            "gemini" -> g?.let { "gemini" to it }
            "openai" -> o?.let { "openai" to it }
            else -> g?.let { "gemini" to it } ?: o?.let { "openai" to it }
        }
    }

    fun getAiSecretSummary(): JSONObject {
        val g = get("ai_key_gemini")?.takeIf { it.isNotBlank() }
        val o = get("ai_key_openai")?.takeIf { it.isNotBlank() }
        val defaultProvider = when {
            g != null -> "gemini"
            o != null -> "openai"
            else -> JSONObject.NULL
        }
        return JSONObject().apply {
            put(
                "gemini",
                JSONObject()
                    .put("configured", g != null)
                    .put("source", if (g != null) "vault" else "none")
                    .put("hint", if (g != null) SecretUtils.maskKey(g) else JSONObject.NULL),
            )
            put(
                "openai",
                JSONObject()
                    .put("configured", o != null)
                    .put("source", if (o != null) "vault" else "none")
                    .put("hint", if (o != null) SecretUtils.maskKey(o) else JSONObject.NULL),
            )
            put("anyConfigured", g != null || o != null)
            put("defaultProvider", defaultProvider)
        }
    }

    fun saveCamera(cfg: CameraConfig) {
        val obj = JSONObject()
            .put("host", cfg.host)
            .put("port", cfg.port)
            .put("username", cfg.username)
            .put("password", cfg.password)
            .put("path", cfg.path)
            .put("stream", if (cfg.lowQuality) "stream2" else "stream1")
            .put("autoFallbackSubstream", cfg.autoFallback)
        put(CAMERA, obj.toString())
    }

    fun loadCamera(): CameraConfig? {
        val raw = get(CAMERA) ?: return null
        return try {
            val obj = JSONObject(raw)
            CameraConfig(
                host = obj.optString("host", ""),
                port = obj.optInt("port", 554),
                username = obj.optString("username", ""),
                password = obj.optString("password", ""),
                // Cameras saved before other makes were supported have no path, and all used this one
                path = obj.optString("path", CameraConfig.DEFAULT_PATH),
                lowQuality = obj.optString("stream") == "stream2",
                autoFallback = obj.optBoolean("autoFallbackSubstream", true),
            )
        } catch (_: Exception) {
            null
        }
    }

    private companion object {
        // Named for the first make supported. Renaming it would lose the camera on TVs already set up.
        const val CAMERA = "tapo_cfg"
    }
}
