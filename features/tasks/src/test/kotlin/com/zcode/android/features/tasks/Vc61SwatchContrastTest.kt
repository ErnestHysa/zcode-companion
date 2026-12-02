package com.zcode.android.features.tasks

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import com.zcode.android.features.tasks.ui.GroupSwatchColors
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min

class Vc61SwatchContrastTest {

    private fun contrastRatio(a: Color, b: Color): Float {
        val la = a.luminance()
        val lb = b.luminance()
        return (max(la, lb) + 0.05f) / (min(la, lb) + 0.05f)
    }

    @Test
    fun `group swatch light and dark tokens meet 3 to 1 contrast against their theme surfaces`() {
        val lightSurface = Color.White
        val darkSurface = Color(0xFF121212)

        for ((name, color) in listOf(
            "orangeLight" to GroupSwatchColors.orange(isDark = false),
            "yellowLight" to GroupSwatchColors.yellow(isDark = false),
            "greenLight" to GroupSwatchColors.green(isDark = false),
        )) {
            val ratio = contrastRatio(color, lightSurface)
            assertTrue("$name contrast against light surface must be >= 3.0, was $ratio", ratio >= 3.0f)
        }
        for ((name, color) in listOf(
            "orangeDark" to GroupSwatchColors.orange(isDark = true),
            "yellowDark" to GroupSwatchColors.yellow(isDark = true),
            "greenDark" to GroupSwatchColors.green(isDark = true),
        )) {
            val ratio = contrastRatio(color, darkSurface)
            assertTrue("$name contrast against dark surface must be >= 3.0, was $ratio", ratio >= 3.0f)
        }
    }
}
