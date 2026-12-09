package dev.forgesworn.skative.ui.theme

import androidx.compose.ui.graphics.Color

// Skative v2 brand palette (guidelines §40, branding/svg/*.svg): Ink, Bone,
// Slate and Accent. Ink is the mark's own colour and this app's background;
// Bone is the reversed mark's colour and this app's foreground; Slate is UI
// surfaces; Accent (highlights and buttons only, per §40) is this app's one
// primary colour, replacing the old lime.
val Ink = Color(0xFF000000)
val Accent = Color(0xFFE4573F)
val Bone = Color(0xFFF8F8F6)
val Slate = Color(0xFF2A2A2A)

/**
 * The dimmed foreground: captions, timestamps, the line under a name.
 *
 * Material's `onSurfaceVariant` is meant to be quieter than `onSurface`, and
 * setting both to the same ink flattens every screen into one weight -- a
 * supporting line reads as loud as the title above it.
 */
val BoneMuted = Bone.copy(alpha = 0.72f)

/** The same distinction on the light scheme, for the same reason. */
val InkMuted = Ink.copy(alpha = 0.68f)

val InkElevated = Color(0xFF141414)
val InkOutline = Slate
val BoneDim = Color(0xFFE8E8E4)
val BoneOutline = Color(0xFFD6D6D2)

/**
 * A sport as a colour, for the dots on the month grid (decisions-v0.2 §18d).
 *
 * Defined here, once, rather than in the calendar: a colour that means
 * "scooter" on one screen and something else on another is worse than no
 * colour at all, and the map's pins will want the same three.
 *
 * Skate takes the brand accent, because it is the sport the app is named
 * after and the one the palette was drawn for. The other two are picked to
 * stay apart on both schemes and to stay apart for the commonest colour
 * blindness: a blue and a yellow, rather than the red and green a dot grid
 * usually reaches for -- and away from the accent's own red-orange, which
 * bmx's old orange collided with.
 */
val SkateDot = Accent
val ScooterDot = Color(0xFF4FB3F6)
val BmxDot = Color(0xFFF2C94C)

/** A sport nobody named, or one this build has never heard of. */
val UnknownSportDot = Color(0xFF9AA0A6)

/**
 * A spot the rider has not filmed at yet, on the Bag's map (§39, §35 session
 * 3).
 *
 * The owner's first thought was blue, but scooter already has it
 * ([ScooterDot]); this is the same neutral grey as [UnknownSportDot], its own
 * token because the two mean different things and a future change to one
 * must not silently move the other.
 */
val NotYetFilmedDot = Color(0xFF9AA0A6)

/**
 * Sketchy's own badge tint (decisions-v0.2 §30): amber, distinct from the
 * shared `tertiaryContainer` tint Bail and Fail keep.
 *
 * A real token rather than an inline `Color(0x…)` at the badge's call site,
 * for the same reason [SkateDot] and friends are: a colour that means
 * "sketchy" is worth being able to find and reuse, not redefine wherever it
 * is drawn.
 *
 * Two of each, one per scheme, for the reason [InkMuted]/[BoneMuted] are: the
 * app only ever renders the dark scheme today, but the light scheme is kept
 * as the definition of what the token would be the other way round -- the
 * same thing `Theme.kt`'s `SkativeLightColorScheme` already does for the rest
 * of the palette.
 */
val SketchyAmberDark = Color(0xFFFFB74D)
val OnSketchyAmberDark = Ink
val SketchyAmberLight = Color(0xFF9A5B00)
val OnSketchyAmberLight = Bone

fun sportColour(sport: String?): Color = when (sport?.lowercase()) {
    "skate" -> SkateDot
    "scooter" -> ScooterDot
    "bmx" -> BmxDot
    else -> UnknownSportDot
}
