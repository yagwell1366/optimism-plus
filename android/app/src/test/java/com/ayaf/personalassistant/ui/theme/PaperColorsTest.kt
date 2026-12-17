package com.ayaf.personalassistant.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertTrue
import org.junit.Test

class PaperColorsTest {
    @Test fun daylightContrast() = verifyPalette(dark = false)
    @Test fun nightContrast() = verifyPalette(dark = true)

    private fun verifyPalette(dark: Boolean) = with(paperColors(dark)) {
        assertTrue((background.luminance() < onBackground.luminance()) == dark)
        // Captions and labels appear on the chat header, settings cards and composer.
        for (base in listOf(background, surface, primaryContainer, secondaryContainer)) {
            readable(onSurface, base)
            readable(onSurfaceVariant, base)
        }
        readable(primary, background)
        readable(primary, surface)
        readable(onPrimary, primary)
        readable(onError, error)
        readable(error, surface)
    }

    private fun readable(text: Color, base: Color) {
        val a = text.luminance()
        val b = base.luminance()
        val ratio = (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)
        assertTrue("Contrast $ratio for $text on $base", ratio >= 4.5f)
    }
}
