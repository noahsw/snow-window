package com.snowwindow.tv

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TapoValidationTest {
    @Test
    fun validatesLocalCameraAccountCredentials() {
        val blankHost = TapoConfig(host = "   ", username = "taposnow", password = "secret")
        assertNotNull(TapoRtspPlayer.validateCredentials(blankHost))

        val emailUser = TapoConfig(host = "192.168.86.90", username = "user@example.com", password = "secret")
        val emailErr = TapoRtspPlayer.validateCredentials(emailUser)
        assertNotNull(emailErr)
        assertTrue(emailErr!!.contains("Camera Account"))

        val atPassword = TapoConfig(host = "192.168.86.90", username = "taposnow", password = "bad@password")
        val passErr = TapoRtspPlayer.validateCredentials(atPassword)
        assertNotNull(passErr)
        assertTrue(passErr!!.contains("@"))

        val valid = TapoConfig(host = "192.168.86.90", username = "taposnow", password = "good_password_123")
        assertNull(TapoRtspPlayer.validateCredentials(valid))
    }
}
