package com.ayaf.personalassistant.ui.chat

import com.ayaf.personalassistant.network.ProviderModel
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AttachmentsTest {
    @Test fun sampleAlwaysStartsAtOneAndScalesCameraImages() {
        assertEquals(1, previewSampleSize(1, 1))
        assertEquals(1, previewSampleSize(640, 240))
        assertEquals(2, previewSampleSize(240, 641))
        assertEquals(8, previewSampleSize(3000, 4000))
        assertEquals(8, previewSampleSize(4032, 3024))
        for (width in 1..32768) {
            val sample = previewSampleSize(width, 1)
            assertTrue(sample > 0 && sample and (sample - 1) == 0)
            assertTrue(width <= PREVIEW_EDGE * sample)
        }
    }

    @Test fun invalidAndExcessiveDimensionsAreRejectedWithoutOverflow() {
        for ((w, h) in listOf(1 to 0, -1 to 32, 32769 to 1, 30000 to 30000, Int.MAX_VALUE to Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { previewSampleSize(w, h) }
        }
    }

    @Test fun copyStopsAtTheSizeLimit() {
        val bytes = ByteArray(8193)
        val out = ByteArrayOutputStream()
        bytes.inputStream().copyBounded(out, bytes.size, "too big")
        assertEquals(bytes.size, out.size())
        out.reset()
        assertThrows(IllegalArgumentException::class.java) {
            bytes.inputStream().copyBounded(out, bytes.size - 1, "too big")
        }
        assertTrue(out.size() < bytes.size)
    }

    @Test fun combinedImageBudget() {
        checkImageBatch(8, 32L * 1024 * 1024)
        assertThrows(IllegalArgumentException::class.java) { checkImageBatch(9, 100) }
        assertThrows(IllegalArgumentException::class.java) { checkImageBatch(5, 32L * 1024 * 1024 + 1) }
    }

    @Test fun modelMustAdvertiseBothTextAndImages() {
        val model = ProviderModel("model", "Model", supportsText = true, supportsImages = false)
        assertEquals(listOf("text/plain", "text/markdown"), model.attachmentTypes())
        assertTrue(model.copy(supportsImages = true).attachmentTypes().contains("image/jpeg"))
        assertTrue(model.copy(supportsText = false, supportsImages = true).attachmentTypes().isEmpty())
    }
}
