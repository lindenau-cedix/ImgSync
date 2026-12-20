package app.imgsync.client.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourcePathTest {

    @Test
    fun camera_and_gallery_folders_are_uploaded() {
        assertTrue(SourcePaths.isUserMedia("DCIM/Camera/"))
        assertTrue(SourcePaths.isUserMedia("Pictures/Screenshots/"))
        assertTrue(SourcePaths.isUserMedia("Movies/"))
        assertTrue(SourcePaths.isUserMedia("Download/"))
    }

    @Test
    fun shared_app_media_folders_are_uploaded() {
        assertTrue(SourcePaths.isUserMedia("Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/"))
        assertTrue(SourcePaths.isUserMedia("Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Video/"))
    }

    @Test
    fun app_private_folders_are_skipped() {
        assertFalse(SourcePaths.isUserMedia("Android/data/com.example/"))
        assertFalse(SourcePaths.isUserMedia("Android/obb/com.example/"))
        assertFalse(SourcePaths.isUserMedia("Android/data"))
    }

    @Test
    fun only_the_top_of_the_path_decides() {
        assertTrue(SourcePaths.isUserMedia("Pictures/Android/data/"))
        assertTrue(SourcePaths.isUserMedia("Android/"))
        assertTrue(SourcePaths.isUserMedia("Android/media/"))
    }

    @Test
    fun case_and_stray_slashes_do_not_change_the_verdict() {
        assertFalse(SourcePaths.isUserMedia("android/DATA/com.example"))
        assertFalse(SourcePaths.isUserMedia("/Android/obb/"))
        assertTrue(SourcePaths.isUserMedia("android/media/com.example/"))
    }

    @Test
    fun a_row_without_a_path_is_uploaded() {
        assertTrue(SourcePaths.isUserMedia(""))
    }
}
