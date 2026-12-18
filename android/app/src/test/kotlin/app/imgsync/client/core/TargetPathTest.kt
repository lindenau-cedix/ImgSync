package app.imgsync.client.core

import org.junit.Assert.assertEquals
import org.junit.Test

class TargetPathTest {

    @Test
    fun dcim_folder_is_used_as_is_for_images_and_videos() {
        assertEquals("DCIM/Camera", TargetPaths.relativePathFor("DCIM/Camera", "image/jpeg"))
        assertEquals("DCIM/Camera", TargetPaths.relativePathFor("DCIM/Camera", "video/mp4"))
    }

    @Test
    fun non_dcim_folder_splits_images_and_videos() {
        assertEquals("Pictures/ImgSync", TargetPaths.relativePathFor("Pictures/ImgSync", "image/jpeg"))
        assertEquals("Movies/ImgSync", TargetPaths.relativePathFor("Pictures/ImgSync", "video/mp4"))
    }

    @Test
    fun blank_or_unsafe_folder_falls_back_to_the_default() {
        assertEquals("DCIM/Camera", TargetPaths.relativePathFor("", "image/jpeg"))
        assertEquals("DCIM/Camera", TargetPaths.relativePathFor("   ", "image/jpeg"))
        assertEquals("DCIM/Camera", TargetPaths.relativePathFor("..", "video/mp4"))
        assertEquals("DCIM/Camera", TargetPaths.relativePathFor("../etc", "image/jpeg"))
        assertEquals("DCIM/Camera", TargetPaths.relativePathFor("DCIM/../../etc", "image/jpeg"))
    }

    @Test
    fun slashes_and_case_are_normalised() {
        assertEquals("DCIM/Camera", TargetPaths.relativePathFor("/dcim/camera/", "image/jpeg"))
        assertEquals("DCIM", TargetPaths.relativePathFor("DCIM", "image/jpeg"))
        assertEquals("Pictures/ImgSync", TargetPaths.relativePathFor("pictures", "image/jpeg"))
    }

    @Test
    fun unknown_top_level_folder_is_moved_under_pictures_or_movies() {
        assertEquals("Pictures/backup/phone", TargetPaths.relativePathFor("backup/phone", "image/jpeg"))
        assertEquals("Movies/backup/phone", TargetPaths.relativePathFor("backup/phone", "video/mp4"))
    }

    @Test
    fun videos_are_routed_by_mime_type() {
        assertEquals("Movies/ImgSync", TargetPaths.relativePathFor("Pictures", "video/quicktime"))
        assertEquals("Pictures/ImgSync", TargetPaths.relativePathFor("Movies", "image/png"))
    }
}
