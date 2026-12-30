package com.snowwindow.tv

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SceneFilesTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun aNewPhotoDropsOldPhotoPicturesAndLeavesTheCamerasAlone() {
        for (name in SnowMaker.ALL_FILES) File(tmp.root, name).writeBytes(byteArrayOf(1))
        SceneFiles.replacePhoto(tmp.root, byteArrayOf(5))
        val folder = SceneFiles.dir(tmp.root, "photo")
        File(folder, SnowMaker.SNOWY_DAY).writeBytes(byteArrayOf(6))
        SceneFiles.replacePhoto(tmp.root, byteArrayOf(7))

        assertArrayEquals(byteArrayOf(7), SceneFiles.photo(tmp.root).readBytes())
        assertFalse(File(folder, SnowMaker.SNOWY_DAY).exists())
        for (name in SnowMaker.ALL_FILES) assertTrue(name, File(tmp.root, name).exists())
        assertEquals(tmp.root, SceneFiles.dir(tmp.root, "camera"))
        assertEquals(tmp.root, SceneFiles.dir(tmp.root, "demo"))
    }
}
