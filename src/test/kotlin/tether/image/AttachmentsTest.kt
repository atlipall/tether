package tether.image

import tether.testutil.TestImages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AttachmentsTest {
    private val image = Image(ImageType.PNG, TestImages.bytes(TestImages.BLUE_PNG_BASE64), 4, 4)
    private fun att(id: String) = ImageAttachment(id, "$id.png", image, "")
    private fun file(id: String) = FileAttachment(id, "$id.txt", "/tmp/$id.txt")

    @Test fun takeReturnsTheRequestedOnesInOrderAndRemovesThem() {
        val pending = PendingAttachments()
        listOf("a", "b", "c").forEach { assertTrue(pending.add(att(it))) }
        assertEquals(listOf("c", "a"), pending.take(listOf("c", "x", "a", "c")).map { it.id })
        assertEquals(1, pending.size)
        assertEquals(emptyList<String>(), pending.take(listOf("a")).map { it.id })
    }

    @Test fun atMostMaxImagesAreKept() {
        val pending = PendingAttachments(maxImages = 2)
        assertTrue(pending.add(att("a")))
        assertTrue(pending.add(att("b")))
        assertFalse(pending.add(att("c")))
        assertTrue("replacing one is not adding one", pending.add(att("a")))
        pending.remove("a")
        assertTrue(pending.add(att("c")))
        pending.clear()
        assertEquals(0, pending.size)
    }

    @Test fun theDefaultLimitIsTenImages() {
        val pending = PendingAttachments()
        repeat(10) { assertTrue(pending.add(att("i$it"))) }
        assertFalse(pending.add(att("eleventh")))
    }

    @Test fun filesAreCountedApartFromImages() {
        val pending = PendingAttachments(maxImages = 1, maxFiles = 2)
        assertTrue(pending.add(att("a")))
        assertTrue(pending.add(file("f1")))
        assertTrue(pending.add(file("f2")))
        assertFalse(pending.add(file("f3")))
        assertFalse(pending.add(att("b")))
        assertEquals(1, pending.imageCount)
        assertTrue(pending.hasFile("/tmp/f1.txt"))
        assertFalse(pending.hasFile("/tmp/f3.txt"))
    }

    @Test fun imageNamesAreKnownByExtension() {
        assertTrue(Images.isImageName("Shot.PNG"))
        assertTrue(Images.isImageName("photo.heic"))
        assertFalse(Images.isImageName("report.pdf"))
        assertFalse(Images.isImageName("Makefile"))
        assertFalse(Images.isImageName("png"))
    }
}
