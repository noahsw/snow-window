package com.snowwindow.tv

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest

/**
 * Finds the video on a camera when only its address is known, by asking it for the paths that common makes use.
 * It stops at the first refused login, because some cameras lock the account after a few.
 */
class CameraFinder(
    private val timeoutMs: Int = 3_000,
    private val totalMs: Long = 20_000L,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private sealed interface Reply {
        object Video : Reply
        object NoVideo : Reply
        object LoginRefused : Reply
    }

    private class Challenge(val scheme: String, val realm: String, val nonce: String, val opaque: String?)

    private class Response(val code: Int, val headers: List<Pair<String, String>>, val body: String)

    /**
     * Returns [wanted] with the port and path that work. [port] is null when the person did not give one.
     * [tryFirst] is a path that worked before at this address.
     */
    fun find(wanted: CameraConfig, port: Int?, tryFirst: String? = null): CameraConfig {
        val deadline = clock() + totalMs
        val paths = (listOfNotNull(tryFirst) + KNOWN_PATHS).distinct()
        var answered = false
        for (p in if (port != null) listOf(port) else COMMON_PORTS) {
            for (path in paths) {
                if (clock() > deadline) break
                val candidate = wanted.copy(port = p, path = path)
                val reply = try {
                    ask(candidate)
                } catch (_: java.net.ConnectException) {
                    break // nothing is listening here, so no other path will do better
                } catch (_: java.net.UnknownHostException) {
                    throw CameraConfig.Problem(UNREACHABLE)
                } catch (e: IOException) {
                    // Some cameras hang up instead of saying a path is wrong; one that never connected won't start to
                    if (!answered && e !is AnsweredThenFailed) break
                    Reply.NoVideo
                }
                answered = true
                when (reply) {
                    Reply.Video -> return candidate
                    Reply.LoginRefused -> throw CameraConfig.Problem(
                        if (wanted.username.isBlank()) "Your camera needs a user name and password."
                        else "Your camera didn't accept that user name and password.",
                    )
                    Reply.NoVideo -> {}
                }
            }
        }
        throw CameraConfig.Problem(if (answered) NEEDS_FULL_ADDRESS else UNREACHABLE)
    }

    private class AnsweredThenFailed(cause: IOException) : IOException(cause)

    private fun ask(c: CameraConfig): Reply {
        val url = c.copy(username = "", password = "").buildRtspUrl(low = false)
        var line = Line(c)
        try {
            var response = line.describe(url, null)
            if (response.code == 401) {
                val challenge = challengeIn(response)
                if (c.username.isBlank() || challenge == null) return Reply.LoginRefused
                val login = authorization(challenge, c, url)
                response = try {
                    // Many cameras accept the answer only on the connection that asked for it
                    line.describe(url, login)
                } catch (_: AnsweredThenFailed) {
                    line.close()
                    line = Line(c)
                    line.describe(url, login)
                }
            }
            return when {
                response.code == 401 -> Reply.LoginRefused
                response.code == 200 && Regex("^m=video ", RegexOption.MULTILINE).containsMatchIn(response.body) -> Reply.Video
                else -> Reply.NoVideo
            }
        } finally {
            line.close()
        }
    }

    private inner class Line(c: CameraConfig) {
        private val socket = Socket()
        private val input: BufferedInputStream
        private var cseq = 0

        init {
            try {
                socket.connect(InetSocketAddress(c.host.removeSurrounding("[", "]"), c.port), timeoutMs)
                socket.soTimeout = timeoutMs
                input = BufferedInputStream(socket.getInputStream())
            } catch (e: IOException) {
                close()
                throw e
            }
        }

        fun describe(url: String, authorization: String?): Response = try {
            val request = buildString {
                append("DESCRIBE $url RTSP/1.0\r\nCSeq: ${++cseq}\r\nAccept: application/sdp\r\nUser-Agent: SnowWindow\r\n")
                if (authorization != null) append("Authorization: $authorization\r\n")
                append("\r\n")
            }
            socket.getOutputStream().apply { write(request.toByteArray()); flush() }
            read(input)
        } catch (e: IOException) {
            throw AnsweredThenFailed(e)
        }

        fun close() {
            try { socket.close() } catch (_: IOException) {}
        }
    }

    private fun read(input: BufferedInputStream): Response {
        val status = line(input).split(' ', limit = 3)
        if (!status[0].startsWith("RTSP/")) throw IOException("Not a camera")
        val headers = mutableListOf<Pair<String, String>>()
        while (headers.size < 100) {
            val l = line(input)
            if (l.isEmpty()) break
            headers += l.substringBefore(':').trim().lowercase() to l.substringAfter(':', "").trim()
        }
        val length = headers.firstOrNull { it.first == "content-length" }?.second?.toIntOrNull()?.coerceIn(0, 64 * 1024) ?: 0
        val body = ByteArray(length)
        var got = 0
        while (got < length) {
            val n = input.read(body, got, length - got)
            if (n < 0) break
            got += n
        }
        return Response(status.getOrNull(1)?.toIntOrNull() ?: 0, headers, String(body, 0, got, Charsets.UTF_8))
    }

    private fun line(input: BufferedInputStream): String {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) throw IOException("Connection closed")
            if (b == '\n'.code) return out.toString("UTF-8").trimEnd('\r')
            if (out.size() > 8 * 1024) throw IOException("Line too long")
            out.write(b)
        }
    }

    /** Digest when the camera offers it, because Basic sends the password as it is. */
    private fun challengeIn(r: Response): Challenge? {
        val offers = r.headers.filter { it.first == "www-authenticate" }.map { it.second }
        fun field(offer: String, name: String) = Regex("$name=\"([^\"]*)\"", RegexOption.IGNORE_CASE).find(offer)?.groupValues?.get(1)
        offers.firstOrNull { it.startsWith("Digest", true) }?.let {
            return Challenge("Digest", field(it, "realm") ?: return null, field(it, "nonce") ?: return null, field(it, "opaque"))
        }
        return offers.firstOrNull { it.startsWith("Basic", true) }?.let { Challenge("Basic", "", "", null) }
    }

    private fun authorization(ch: Challenge, c: CameraConfig, url: String): String {
        val user = c.username.trim()
        if (ch.scheme == "Basic") {
            return "Basic " + java.util.Base64.getEncoder().encodeToString("$user:${c.password}".toByteArray())
        }
        val response = md5("${md5("$user:${ch.realm}:${c.password}")}:${ch.nonce}:${md5("DESCRIBE:$url")}")
        return "Digest username=\"$user\", realm=\"${ch.realm}\", nonce=\"${ch.nonce}\", uri=\"$url\", response=\"$response\"" +
            (ch.opaque?.let { ", opaque=\"$it\"" } ?: "")
    }

    private fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    companion object {
        /** 8554 is what phone camera apps and bridges for other cameras usually use. */
        val COMMON_PORTS = listOf(554, 8554)

        /** Main video of each make. Tapo comes first, as it is the one this app was built with. */
        val KNOWN_PATHS = listOf(
            "stream1",                                  // Tapo, Kasa
            "Preview_01_main",                          // Reolink
            "h264Preview_01_main",                      // Reolink, older
            "Streaming/Channels/101",                   // Hikvision and its many rebrands
            "cam/realmonitor?channel=1&subtype=0",      // Dahua, Amcrest, Lorex
            "axis-media/media.amp",                     // Axis
            "unicast/c1/s0/live",                       // Uniview
            "media/video1",                             // Uniview, newer
            "profile2/media.smp",                       // Hanwha
            "videoMain",                                // Foscam
            "ch1/main",                                 // Ezviz
            "live0",                                    // Eufy
            "live",
            "h264_ulaw.sdp",                            // IP Webcam on Android phones
            "",
        )

        private const val UNREACHABLE =
            "No camera answered at that address. Check the address, and that the camera is on and on the same network as your TV."
        private const val NEEDS_FULL_ADDRESS =
            "Your camera answered, but its video isn't in any of the usual places. Look for “RTSP” in the camera's app or manual, and paste the whole address here. It starts with rtsp://"
    }
}
