package com.snowwindow.tv

/** Turns technical failures into something a person can act on. The original text stays under Advanced. */
object PlainWords {
    fun camera(status: String, lastError: String): String = when (status) {
        "live" -> "Your camera is connected."
        "connecting" -> "Connecting to your camera…"
        "disconnected" -> "No camera connected."
        else -> {
            val e = lastError.lowercase()
            when {
                e.isBlank() -> "Connecting to your camera…"
                // Problems with what was typed are already explained in full sentences
                status == "error" -> lastError
                "401" in e || "unauthorized" in e || "authentic" in e ->
                    "Your camera didn't accept that user name and password."
                "404" in e || "not found" in e -> "Your camera answered, but its video isn't at that address. Check the part after the slash."
                else -> "Can't reach your camera. Is it plugged in and on the same Wi-Fi? Still trying."
            }
        }
    }

    fun picture(error: String): String {
        val e = error.lowercase()
        return when {
            AiSnowClient.isAuthError(0, error) || "api key" in e || "expected gemini" in e ->
                "That key didn't work. Check that you copied all of it."
            "quota" in e || "billing" in e || "http 429" in e || "exceeded" in e ->
                "The AI service refused. The account behind this key probably needs billing turned on."
            "unable to resolve host" in e || "failed to connect" in e || "timeout" in e || "timed out" in e ->
                "The TV couldn't reach the AI service. Check that it's online, then try again."
            else -> "The snowy picture didn't come out this time. Try again."
        }
    }
}
