package org.rax.talktalk.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable

/**
 * Black on lime and nothing else, as on the cover. One scheme for light and dark mode alike, and
 * no dynamic color: the lime is the identity, so the wallpaper doesn't get to change it.
 */
private val BratColors = lightColorScheme(
    primary = Ink,
    onPrimary = Brat,
    primaryContainer = Ink,
    onPrimaryContainer = Brat,
    inversePrimary = Brat,
    secondary = Ink,
    onSecondary = Brat,
    secondaryContainer = BratShade,
    onSecondaryContainer = Ink,
    tertiary = Ink,
    onTertiary = Brat,
    tertiaryContainer = BratShade,
    onTertiaryContainer = Ink,
    background = Brat,
    onBackground = Ink,
    surface = Brat,
    onSurface = Ink,
    surfaceVariant = BratShade,
    onSurfaceVariant = Ink,
    surfaceTint = Brat, // no tonal tint on raised surfaces: the lime stays flat
    inverseSurface = Ink,
    inverseOnSurface = Brat,
    outline = Ink,
    outlineVariant = Ink,
    surfaceBright = Brat,
    surfaceDim = BratShade,
    surfaceContainerLowest = Brat,
    surfaceContainerLow = Brat,
    surfaceContainer = Brat,
    surfaceContainerHigh = BratShade,
    surfaceContainerHighest = BratShade,
)

/** Square corners everywhere: the cover is a flat square. */
private val Square = RoundedCornerShape(0)
private val BratShapes = Shapes(
    extraSmall = Square,
    small = Square,
    medium = Square,
    large = Square,
    extraLarge = Square,
)

@Composable
fun TalktalkTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = BratColors,
        typography = Typography,
        shapes = BratShapes,
        content = content,
    )
}
