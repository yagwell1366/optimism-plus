package com.ayaf.personalassistant.ui.theme

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.res.vectorResource

// These flat vectors share named ink, paper and seal layers. Keep the same
// geometry in both palettes so the cutouts and small red details stay legible.
@Composable
internal fun InkIcon(@DrawableRes id: Int, modifier: Modifier, description: String? = null) {
    val source = ImageVector.vectorResource(id)
    val colors = MaterialTheme.colorScheme
    val dark = LocalDarkMode.current
    val vector = remember(source, dark) {
        if (!dark) return@remember source
        val builder = ImageVector.Builder(
            source.name, source.defaultWidth, source.defaultHeight,
            source.viewportWidth, source.viewportHeight
        )
        for (node in source.root) {
            val path = node as? VectorPath ?: return@remember source
            val fill = when (path.name) {
                "ink" -> colors.onSurface
                "paper" -> colors.primaryContainer
                "seal" -> colors.primary
                "stamp" -> colors.onPrimary
                else -> return@remember source
            }
            builder.addPath(pathData = path.pathData, fill = SolidColor(fill))
        }
        builder.build()
    }
    Image(vector, description, modifier)
}
