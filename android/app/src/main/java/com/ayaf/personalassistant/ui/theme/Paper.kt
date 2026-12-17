package com.ayaf.personalassistant.ui.theme

import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import kotlin.random.Random

// One small, repeatable tile for the whole app. No work per frame beyond drawing the shader.
private val grain by lazy {
    val random = Random(41)
    val pixels = IntArray(192 * 192) {
        val alpha = random.nextInt(14)
        (alpha shl 24) or if (random.nextBoolean()) 0xFFFDF2 else 0x674E2E
    }
    val tile = Bitmap.createBitmap(pixels, 192, 192, Bitmap.Config.ARGB_8888).asImageBitmap()
    ShaderBrush(ImageShader(tile, TileMode.Repeated, TileMode.Repeated))
}

@Composable
internal fun Modifier.paper(color: Color = MaterialTheme.colorScheme.background): Modifier {
    val opacity = if (LocalDarkMode.current) 0.52f else 1f
    return drawBehind {
        drawRect(color)
        drawRect(grain, alpha = opacity)
    }
}
