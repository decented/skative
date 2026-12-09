package dev.forgesworn.skative.ui.common

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics

/** Separate windows (dialogs/sheets) in public destinations must obey this visibility too. */
internal val LocalRetainedContentVisible = staticCompositionLocalOf { true }

/** Keep directory state and launchers alive during first run, without drawing or hit-testing them. */
@Composable
internal fun RetainedContent(visible: Boolean, content: @Composable () -> Unit) {
    val semantics = if (visible) Modifier else Modifier.clearAndSetSemantics { }
    Box(semantics.layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height) {
            if (visible) placeable.placeRelative(0, 0)
        }
    }) {
        CompositionLocalProvider(LocalRetainedContentVisible provides visible) { content() }
    }
}
