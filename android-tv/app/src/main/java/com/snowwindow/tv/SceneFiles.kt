package com.snowwindow.tv

import java.io.File

/**
 * Where each view keeps its snowy pictures. A photo has its own folder, so trying one leaves the pictures made for
 * the camera exactly as they were.
 */
object SceneFiles {
    fun dir(filesDir: File, source: String): File = if (source == "photo") File(filesDir, "photo") else filesDir

    fun photo(filesDir: File): File = File(dir(filesDir, "photo"), "photo.jpg")

    /** Snowy pictures of the old photo don't fit the new one, so they go first. */
    fun replacePhoto(filesDir: File, jpeg: ByteArray) {
        val folder = dir(filesDir, "photo").apply { mkdirs() }
        val tmp = File(folder, "photo.jpg.tmp")
        tmp.writeBytes(jpeg)
        for (old in SnowMaker.ALL_FILES) File(folder, old).delete()
        if (!tmp.renameTo(photo(filesDir))) {
            tmp.delete()
            throw java.io.IOException("Could not save the photo")
        }
    }
}
