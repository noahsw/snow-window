package com.snowwindow.tv

import java.net.URLDecoder
import java.net.URLEncoder

/** Where a camera's video is. [path] is everything after the port, without the leading slash. */
data class CameraConfig(
    val host: String = "",
    val port: Int = DEFAULT_PORT,
    val username: String = "",
    val password: String = "",
    val path: String = DEFAULT_PATH,
    val lowQuality: Boolean = false,
    val autoFallback: Boolean = true,
) {
    /** The same view as a smaller video, for the makes whose address for it is known. */
    val lowPath: String? get() = lowPathFor(path)

    fun pathFor(low: Boolean): String = if (low) lowPath ?: path else path

    fun buildRtspUrl(low: Boolean = lowQuality): String {
        val auth = if (username.isNotBlank()) "${encode(username.trim())}:${encode(password)}@" else ""
        return "rtsp://$auth${address()}/${pathFor(low)}"
    }

    /** Safe for logs. Some cameras carry a password or access key inside the path, so an unfamiliar one is left out. */
    fun redactedUrl(low: Boolean = lowQuality): String {
        if (host.isBlank()) return ""
        val auth = if (username.isNotBlank()) "${username.trim()}:***@" else ""
        val shown = pathFor(low).let { if (path in CameraFinder.KNOWN_PATHS) it else "(own path)" }
        return "rtsp://$auth${address()}/$shown"
    }

    /** Tells one view from another, including two cameras behind one recorder, without giving away the path. */
    fun viewId(): String = if (host.isBlank()) "" else Integer.toHexString("${host.lowercase()}:$port/$path".hashCode())

    private fun address() = "${host.trim()}:$port"

    private fun encode(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /** What someone typed: an address on its own ([path] and [port] null), or as much as they know. */
    data class Typed(val host: String, val port: Int?, val path: String?, val username: String?, val password: String?)

    /** A problem the person can fix, in words meant for them. */
    class Problem(message: String) : Exception(message)

    companion object {
        const val DEFAULT_PORT = 554
        const val DEFAULT_PATH = "stream1"
        private val SCHEME = Regex("^([a-z][a-z0-9+.-]*)://", RegexOption.IGNORE_CASE)
        private val HOST = Regex("^(\\[[0-9a-fA-F:.]+]|[A-Za-z0-9._-]+)$")
        private val HIKVISION_MAIN = Regex("^(Streaming/channels/\\d*0)1", RegexOption.IGNORE_CASE)
        private val REOLINK_MAIN = Regex("^((?:h26[45])?Preview_\\d+)_main$", RegexOption.IGNORE_CASE)
        private val UNIVIEW_MAIN = Regex("^(unicast/c\\d+)/s0/live$", RegexOption.IGNORE_CASE)

        /** Reads "192.168.1.20", "192.168.1.20:8554/yard" or a whole rtsp:// address with or without a login. */
        fun parse(text: String): Typed {
            var rest = text.trim()
            if (rest.isEmpty()) throw Problem("Type your camera's address first.")
            SCHEME.find(rest)?.let { m ->
                when (m.groupValues[1].lowercase()) {
                    "rtsp" -> rest = rest.substring(m.range.last + 1)
                    "rtsps", "rtspx" -> throw Problem("This app can't open encrypted (${m.groupValues[1].lowercase()}) camera addresses. Look for one that starts with rtsp://")
                    else -> throw Problem("That's a web address. The camera's video address starts with rtsp://")
                }
            }
            val end = rest.indexOfFirst { it == '/' || it == '?' }.let { if (it < 0) rest.length else it }
            val authority = rest.substring(0, end)
            val path = rest.substring(end).removePrefix("/").trim()
            val at = authority.lastIndexOf('@')
            val login = if (at >= 0) authority.substring(0, at) else null
            val hostPort = authority.substring(at + 1)
            val colon = hostPort.lastIndexOf(':').takeIf { it > hostPort.lastIndexOf(']') } ?: -1
            val host = if (colon >= 0) hostPort.substring(0, colon) else hostPort
            val port = if (colon >= 0) {
                hostPort.substring(colon + 1).toIntOrNull()?.takeIf { it in 1..65535 } ?: throw Problem(BAD_ADDRESS)
            } else null
            if (!HOST.matches(host) || path.any { it.isWhitespace() || it.isISOControl() }) throw Problem(BAD_ADDRESS)
            return Typed(
                host = host,
                port = port,
                path = path.ifEmpty { null },
                username = login?.substringBefore(':')?.let(::decode)?.ifEmpty { null },
                password = login?.substringAfter(':', "")?.let(::decode),
            )
        }

        private const val BAD_ADDRESS = "That address doesn't look right. It should be like 192.168.1.120, or start with rtsp://"

        private fun decode(s: String): String = try {
            URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
        } catch (_: IllegalArgumentException) {
            s // a plain password with a percent sign in it
        }

        fun lowPathFor(path: String): String? = when {
            path == "stream1" -> "stream2"
            path == "videoMain" -> "videoSub"
            path == "media/video1" -> "media/video2"
            path == "ch1/main" -> "ch1/sub"
            path.startsWith("cam/realmonitor") && "subtype=0" in path -> path.replace("subtype=0", "subtype=1")
            HIKVISION_MAIN.containsMatchIn(path) -> HIKVISION_MAIN.replace(path, "$12")
            REOLINK_MAIN.matches(path) -> REOLINK_MAIN.replace(path, "$1_sub")
            UNIVIEW_MAIN.matches(path) -> UNIVIEW_MAIN.replace(path, "$1/s1/live")
            else -> null
        }

        /** Returns what is wrong with a camera's details, or null. */
        fun validate(config: CameraConfig): String? = when {
            config.host.isBlank() -> "Type your camera's address first."
            // The video library splits the login from the address at the first @
            "@" in config.username ->
                "Use the camera's own user name, not an email address. Many cameras have you create one in their app, often under “camera account” or “RTSP”."
            "@" in config.password -> "This app can't use a camera password with an @ in it. Change the camera's password, then try again."
            else -> null
        }
    }
}
