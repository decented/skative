package dev.forgesworn.skative.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable

private val SkativeDarkColorScheme = darkColorScheme(
    primary = Accent,
    onPrimary = Ink,
    primaryContainer = Accent,
    onPrimaryContainer = Ink,
    secondary = Accent,
    onSecondary = Ink,
    secondaryContainer = Accent,
    onSecondaryContainer = Ink,
    tertiary = Accent,
    onTertiary = Ink,
    background = Ink,
    onBackground = Bone,
    surface = InkElevated,
    onSurface = Bone,
    surfaceVariant = InkOutline,
    onSurfaceVariant = BoneMuted,
    outline = InkOutline,
)

private val SkativeLightColorScheme = lightColorScheme(
    primary = Ink,
    onPrimary = Bone,
    primaryContainer = Ink,
    onPrimaryContainer = Bone,
    secondary = Ink,
    onSecondary = Bone,
    secondaryContainer = Ink,
    onSecondaryContainer = Bone,
    tertiary = Ink,
    onTertiary = Bone,
    background = Bone,
    onBackground = Ink,
    surface = Bone,
    onSurface = Ink,
    surfaceVariant = BoneDim,
    onSurfaceVariant = InkMuted,
    outline = BoneOutline,
)

/**
 * Dark, always (docs/decisions-v0.2.md §10).
 *
 * Not "dark by default": the app does not follow the system's day/night mode
 * and there is no toggle for it, because dark is the product's look rather
 * than a preference. [SkativeLightColorScheme] is kept as the definition of
 * what the palette would be the other way round -- previews and any future
 * light surface read it -- and [darkTheme] is a parameter only so a preview
 * can ask for it. Nothing in the app passes false.
 */
@Composable
fun SkativeTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) SkativeDarkColorScheme else SkativeLightColorScheme
    MaterialTheme(
        colorScheme = colorScheme,
        typography = SkativeTypography,
        content = content,
    )
}
