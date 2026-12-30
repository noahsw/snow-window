package com.snowwindow.tv

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class CameraFinderTest {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val requests = CopyOnWriteArrayList<String>()

    @After fun stop() = server.close()

    /**
     * A small camera: [video] is its only path, behind [auth] ("Digest", "Basic" or null) for yard / s3cret. Like real
     * ones, it accepts a digest answer only on the connection that asked. [hangsUp] closes after every reply instead.
     */
    private fun camera(video: String, auth: String? = null, sdp: String = "v=0\r\nm=video 0 RTP/AVP 96\r\n", hangsUp: Boolean = false) {
        thread(isDaemon = true) {
            var connection = 0
            while (true) {
                val s = try { server.accept() } catch (_: Exception) { return@thread }
                val nonce = if (hangsUp) "n0nce" else "n0nce${connection++}"
                try {
                    s.use { serve(it, video, auth, sdp, nonce, hangsUp) }
                } catch (_: java.io.IOException) {}
            }
        }
    }

    private fun serve(s: java.net.Socket, video: String, auth: String?, sdp: String, nonce: String, hangsUp: Boolean) {
        val input = s.getInputStream().bufferedReader()
        do {
            val lines = generateSequence(input::readLine).takeWhile { it.isNotEmpty() }.toList()
            if (lines.isEmpty()) return
            val url = lines[0].split(' ')[1]
            requests += url.substringAfter("127.0.0.1:${server.localPort}/")
            val login = lines.firstOrNull { it.startsWith("Authorization: ") }?.substringAfter(": ")
            val good = when (auth) {
                null -> true
                "Basic" -> login == "Basic " + java.util.Base64.getEncoder().encodeToString("yard:s3cret".toByteArray())
                else -> login != null && "response=\"${md5("${md5("yard:cam:s3cret")}:$nonce:${md5("DESCRIBE:$url")}")}\"" in login
            }
            val reply = when {
                !good && auth == "Digest" ->
                    "RTSP/1.0 401 Unauthorized\r\nWWW-Authenticate: Basic realm=\"cam\"\r\nWWW-Authenticate: Digest realm=\"cam\", nonce=\"$nonce\"\r\n\r\n"
                !good -> "RTSP/1.0 401 Unauthorized\r\nWWW-Authenticate: Basic realm=\"cam\"\r\n\r\n"
                requests.last() == video -> "RTSP/1.0 200 OK\r\nContent-Length: ${sdp.length}\r\n\r\n$sdp"
                else -> "RTSP/1.0 404 Not Found\r\n\r\n"
            }
            s.getOutputStream().write(reply.toByteArray())
        } while (!hangsUp)
    }

    private fun md5(s: String) = MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun body(address: String = "127.0.0.1:${server.localPort}", user: String = "", password: String = "") =
        JSONObject().put("address", address).put("username", user).put("password", password)

    private fun connect(body: JSONObject, saved: CameraConfig? = null) = TvWebServer.cameraFrom(body, saved, CameraFinder(timeoutMs = 500))
    private fun problem(body: JSONObject) = assertThrows(CameraConfig.Problem::class.java) { connect(body) }.message!!

    @Test
    fun findsTheVideoFromAnAddressAndLogin() {
        camera("cam/realmonitor?channel=1&subtype=0", auth = "Digest")
        val found = connect(body(user = "yard", password = "s3cret"))
        assertEquals("cam/realmonitor?channel=1&subtype=0", found.path)
        assertEquals(server.localPort, found.port)
    }

    @Test
    fun logsInToCamerasThatHangUpAfterEveryReply() {
        camera("live0", auth = "Digest", hangsUp = true)
        assertEquals("live0", connect(body(user = "yard", password = "s3cret")).path)
    }

    @Test
    fun worksWithBasicLoginsAndWithNone() {
        camera("videoMain", auth = "Basic")
        assertEquals("videoMain", connect(body(user = "yard", password = "s3cret")).path)
    }

    @Test
    fun findsVideoServedFromTheBareAddress() {
        camera("")
        assertEquals("", connect(body()).path)
    }

    @Test
    fun aWrongPasswordIsTriedOnlyOnce() {
        camera("live", auth = "Digest")
        assertTrue("didn't accept" in problem(body(user = "yard", password = "wrong")))
        assertEquals("one request to learn the challenge, one with the login", 2, requests.size)
        assertTrue("needs a user name" in problem(body()))
    }

    @Test
    fun asksForTheWholeAddressWhenTheVideoIsSomewhereElse() {
        camera("some/odd/place")
        assertTrue("whole address" in problem(body()))
        // and that address is then used as it is, without asking around
        requests.clear()
        assertEquals("some/odd/place", connect(body("rtsp://127.0.0.1:${server.localPort}/some/odd/place")).path)
        assertEquals(0, requests.size)
    }

    @Test
    fun soundWithoutVideoDoesNotCount() {
        camera("stream1", sdp = "v=0\r\nm=audio 0 RTP/AVP 0\r\n")
        assertTrue("whole address" in problem(body()))
    }

    @Test
    fun saysSoWhenNothingIsThere() {
        val port = server.localPort
        server.close()
        assertTrue("No camera answered" in problem(body("127.0.0.1:$port")))
    }

    @Test
    fun theSameCameraKeepsItsPasswordAndPath() {
        camera("some/odd/place", auth = "Digest")
        val saved = CameraConfig("127.0.0.1", server.localPort, "yard", "s3cret", "some/odd/place")
        assertEquals(saved, connect(body("127.0.0.1", user = "yard"), saved))
        assertEquals("some/odd/place", requests.first())
        assertEquals(saved.copy(lowQuality = true), connect(JSONObject().put("reconnect", true).put("lowQuality", true), saved))
    }
}
