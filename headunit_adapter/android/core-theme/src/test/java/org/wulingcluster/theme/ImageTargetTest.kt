package org.wulingcluster.theme

import org.junit.Assert.*
import org.junit.Test

class ImageTargetTest {
    @Test
    fun sharedImagesUseTheLargestSlotOnBothAxes() {
        val image = ImageTarget()
        image.include(64, 64)
        assertEquals(8, image.sample(1024, 1024))
        assertEquals(1, image.sample(128, 128))
        image.include(320, 120)
        assertEquals(2, image.sample(1600, 1024))
        image.include(80, 320)
        assertEquals(1, image.sample(1600, 1024))
        assertEquals(1, image.sample(-1, -1))
        image.include(1280, 480)
        assertFalse(image.needsBounds)
    }
}
