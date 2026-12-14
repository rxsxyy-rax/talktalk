package org.rax.talktalk.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.DeviceFontFamilyName
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** The system's narrow sans (Roboto Condensed), the nearest it has to the cover's Arial Narrow. */
val Narrow = FontFamily(Font(DeviceFontFamilyName("sans-serif-condensed")))

/** Every style in the narrow face at regular weight with no tracking: the cover never uses bold. */
private fun TextStyle.narrow() = copy(fontFamily = Narrow, fontWeight = FontWeight.Normal, letterSpacing = 0.sp)

val Typography = Typography().run {
    copy(
        displayLarge = displayLarge.narrow(),
        displayMedium = displayMedium.narrow(),
        displaySmall = displaySmall.narrow(),
        headlineLarge = headlineLarge.narrow(),
        headlineMedium = headlineMedium.narrow(),
        headlineSmall = headlineSmall.narrow(),
        titleLarge = titleLarge.narrow(),
        titleMedium = titleMedium.narrow(),
        titleSmall = titleSmall.narrow(),
        bodyLarge = bodyLarge.narrow(),
        bodyMedium = bodyMedium.narrow(),
        bodySmall = bodySmall.narrow(),
        labelLarge = labelLarge.narrow(),
        labelMedium = labelMedium.narrow(),
        labelSmall = labelSmall.narrow(),
    )
}
