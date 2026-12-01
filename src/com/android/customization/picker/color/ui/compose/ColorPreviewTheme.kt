/*
 * Copyright (C) 2025 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.customization.picker.color.ui.compose

import androidx.compose.animation.animateColor
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import com.android.systemui.monet.SchemePureColor
import com.android.wallpaper.picker.customization.ui.viewmodel.ColorUpdateViewModel
import com.google.ux.material.libmonet.dynamiccolor.DynamicScheme
import com.google.ux.material.libmonet.dynamiccolor.MaterialDynamicColors

@Immutable
interface CustomColorScheme {
    val primary: Color
    val primaryContainer: Color
    val onPrimary: Color
    val onPrimaryFixedVariant: Color
    val secondaryFixedDim: Color
    val secondaryContainer: Color
    val onSecondaryContainer: Color
    val tertiary: Color
    val tertiaryFixed: Color
    val surfaceBright: Color
    val surfaceDim: Color
    val onSurface: Color
    val onSurfaceVariant: Color
}

val defaultCustomColorScheme =
    object : CustomColorScheme {
        override val primary: Color = Color.Transparent
        override val primaryContainer: Color = Color.Transparent
        override val onPrimary: Color = Color.Transparent
        override val onPrimaryFixedVariant: Color = Color.Transparent
        override val secondaryFixedDim: Color = Color.Transparent
        override val secondaryContainer: Color = Color.Transparent
        override val onSecondaryContainer: Color = Color.Transparent
        override val tertiary: Color = Color.Transparent
        override val tertiaryFixed: Color = Color.Transparent
        override val surfaceBright: Color = Color.Transparent
        override val surfaceDim: Color = Color.Transparent
        override val onSurface: Color = Color.Transparent
        override val onSurfaceVariant: Color = Color.Transparent
    }

val LocalAnimatedColorScheme = compositionLocalOf { defaultCustomColorScheme }

@Composable
fun ColorPreviewTheme(
    schemes: PreviewSchemes?,
    surfaceAlpha: Float = 1f,
    content: @Composable () -> Unit,
) {
    if (schemes == null) {
        return content()
    }
    val colorScheme = remember(schemes, surfaceAlpha) {
        getColorScheme(schemes.accent)
            .withUIStyleSurfaces(schemes.uiStyleSurfaces ?: schemes.accent)
            .withSurfaceAlpha(surfaceAlpha)
    }
    val colorTransitionData = updateTransitionData(colorScheme)

    // Done at the root so that the whole content tree will receive the LocalAnimatedColorScheme.
    MaterialTheme(colorScheme = colorScheme) {
        CompositionLocalProvider(
            value = LocalAnimatedColorScheme provides colorTransitionData,
            content = content,
        )
    }
}

/**
 * Reproduces the surfaces that [SchemeBoals.surfaceToneFor] resolves for ESTAILO. Compose reads
 * [MaterialDynamicColors], which only sees the neutral palette used for typography, so the colored
 * ESTAILO ramp has to be copied in by hand. Only surfaces are touched: text roles and accents stay
 * as BOALS generated them.
 */
private fun ColorScheme.withUIStyleSurfaces(scheme: DynamicScheme): ColorScheme {
    val pureColor = scheme as? SchemePureColor ?: return this
    if (!pureColor.hasUIStyleSurfaces()) {
        return this
    }
    fun role(name: String): Color {
        val tone = pureColor.surfaceToneFor(name)
        return Color(pureColor.surfacePaletteFor(name).tone(kotlin.math.round(tone).toInt()))
    }
    val surface = role("surface")
    return copy(
        background = surface,
        surface = surface,
        surfaceVariant = role("surface_variant"),
        surfaceBright = role("surface_bright"),
        surfaceDim = role("surface_dim"),
        surfaceContainerLowest = role("surface_container_lowest"),
        surfaceContainerLow = role("surface_container_low"),
        surfaceContainer = role("surface_container"),
        surfaceContainerHigh = role("surface_container_high"),
        surfaceContainerHighest = role("surface_container_highest"),
    )
}

/**
 * ESTAILO only makes surfaces translucent. Text and accent colors (onSurface, primary, ...) are
 * left untouched so a UI style never tints text.
 */
private fun ColorScheme.withSurfaceAlpha(alpha: Float): ColorScheme {
    if (alpha >= 1f) {
        return this
    }
    val clampedAlpha = alpha.coerceIn(0f, 1f)
    return copy(
        background = background.copy(alpha = clampedAlpha),
        surface = surface.copy(alpha = clampedAlpha),
        surfaceVariant = surfaceVariant.copy(alpha = clampedAlpha),
        surfaceBright = surfaceBright.copy(alpha = clampedAlpha),
        surfaceDim = surfaceDim.copy(alpha = clampedAlpha),
        surfaceContainer = surfaceContainer.copy(alpha = clampedAlpha),
        surfaceContainerHigh = surfaceContainerHigh.copy(alpha = clampedAlpha),
        surfaceContainerHighest = surfaceContainerHighest.copy(alpha = clampedAlpha),
        surfaceContainerLow = surfaceContainerLow.copy(alpha = clampedAlpha),
        surfaceContainerLowest = surfaceContainerLowest.copy(alpha = clampedAlpha),
    )
}

@Composable
fun updateTransitionData(colorScheme: ColorScheme): CustomColorScheme {
    val transition = updateTransition(colorScheme)
    val primary = transition.animateThemeColor { state -> state.primary }
    val primaryContainer = transition.animateThemeColor { state -> state.primaryContainer }
    val onPrimary = transition.animateThemeColor { state -> state.onPrimary }
    val onPrimaryFixedVariant =
        transition.animateThemeColor { state -> state.onPrimaryFixedVariant }
    val secondaryFixedDim = transition.animateThemeColor { state -> state.secondaryFixedDim }
    val secondaryContainer = transition.animateThemeColor { state -> state.secondaryContainer }
    val tertiary = transition.animateThemeColor { state -> state.tertiary }
    val tertiaryFixed = transition.animateThemeColor { state -> state.tertiaryFixed }
    val onSecondaryContainer = transition.animateThemeColor { state -> state.onSecondaryContainer }
    val surfaceBright = transition.animateThemeColor { state -> state.surfaceBright }
    val surfaceDim = transition.animateThemeColor { state -> state.surfaceDim }
    val onSurface = transition.animateThemeColor { state -> state.onSurface }
    val onSurfaceVariant = transition.animateThemeColor { state -> state.onSurfaceVariant }
    return remember(transition) {
        object : CustomColorScheme {
            override val primary: Color by primary
            override val primaryContainer: Color by primaryContainer
            override val onPrimary: Color by onPrimary
            override val onPrimaryFixedVariant: Color by onPrimaryFixedVariant
            override val secondaryFixedDim: Color by secondaryFixedDim
            override val secondaryContainer: Color by secondaryContainer
            override val onSecondaryContainer: Color by onSecondaryContainer
            override val tertiary: Color by tertiary
            override val tertiaryFixed: Color by tertiaryFixed
            override val surfaceBright: Color by surfaceBright
            override val surfaceDim: Color by surfaceDim
            override val onSurface: Color by onSurface
            override val onSurfaceVariant: Color by onSurfaceVariant
        }
    }
}

@Composable
fun Transition<ColorScheme>.animateThemeColor(
    targetValueByState: @Composable (state: ColorScheme) -> Color
): State<Color> {
    return animateColor(
        transitionSpec = {
            tween(
                durationMillis = ColorUpdateViewModel.COLOR_ANIMATION_DURATION_MILLIS.toInt(),
                easing = LinearEasing,
            )
        },
        targetValueByState = targetValueByState,
    )
}

// Convert DynamicScheme to Compose ColorScheme
// TODO (b/450071500): use dynamiccolors library to get Compose ColorScheme when it is ready
fun getColorScheme(scheme: DynamicScheme): ColorScheme {
    val materialColors = MaterialDynamicColors()
    return ColorScheme(
        primary = Color(materialColors.primary().getArgb(scheme)),
        onPrimary = Color(materialColors.onPrimary().getArgb(scheme)),
        primaryContainer = Color(materialColors.primaryContainer().getArgb(scheme)),
        onPrimaryContainer = Color(materialColors.onPrimaryContainer().getArgb(scheme)),
        inversePrimary = Color(materialColors.inversePrimary().getArgb(scheme)),
        secondary = Color(materialColors.secondary().getArgb(scheme)),
        onSecondary = Color(materialColors.onSecondary().getArgb(scheme)),
        secondaryContainer = Color(materialColors.secondaryContainer().getArgb(scheme)),
        onSecondaryContainer = Color(materialColors.onSecondaryContainer().getArgb(scheme)),
        tertiary = Color(materialColors.tertiary().getArgb(scheme)),
        onTertiary = Color(materialColors.onTertiary().getArgb(scheme)),
        tertiaryContainer = Color(materialColors.tertiaryContainer().getArgb(scheme)),
        onTertiaryContainer = Color(materialColors.onTertiaryContainer().getArgb(scheme)),
        background = Color(materialColors.background().getArgb(scheme)),
        onBackground = Color(materialColors.onBackground().getArgb(scheme)),
        surface = Color(materialColors.surface().getArgb(scheme)),
        onSurface = Color(materialColors.onSurface().getArgb(scheme)),
        surfaceVariant = Color(materialColors.surfaceVariant().getArgb(scheme)),
        onSurfaceVariant = Color(materialColors.onSurfaceVariant().getArgb(scheme)),
        surfaceTint = Color(materialColors.surfaceTint().getArgb(scheme)),
        inverseSurface = Color(materialColors.inverseSurface().getArgb(scheme)),
        inverseOnSurface = Color(materialColors.inverseOnSurface().getArgb(scheme)),
        error = Color(materialColors.error().getArgb(scheme)),
        onError = Color(materialColors.onError().getArgb(scheme)),
        errorContainer = Color(materialColors.errorContainer().getArgb(scheme)),
        onErrorContainer = Color(materialColors.onErrorContainer().getArgb(scheme)),
        outline = Color(materialColors.outline().getArgb(scheme)),
        outlineVariant = Color(materialColors.outlineVariant().getArgb(scheme)),
        scrim = Color(materialColors.scrim().getArgb(scheme)),
        surfaceBright = Color(materialColors.surfaceBright().getArgb(scheme)),
        surfaceDim = Color(materialColors.surfaceDim().getArgb(scheme)),
        surfaceContainer = Color(materialColors.surfaceContainer().getArgb(scheme)),
        surfaceContainerHigh = Color(materialColors.surfaceContainerHigh().getArgb(scheme)),
        surfaceContainerHighest = Color(materialColors.surfaceContainerHighest().getArgb(scheme)),
        surfaceContainerLow = Color(materialColors.surfaceContainerLow().getArgb(scheme)),
        surfaceContainerLowest = Color(materialColors.surfaceContainerLowest().getArgb(scheme)),
        primaryFixed = Color(materialColors.primaryFixed().getArgb(scheme)),
        primaryFixedDim = Color(materialColors.primaryFixedDim().getArgb(scheme)),
        onPrimaryFixed = Color(materialColors.onPrimaryFixed().getArgb(scheme)),
        onPrimaryFixedVariant = Color(materialColors.onPrimaryFixedVariant().getArgb(scheme)),
        secondaryFixed = Color(materialColors.secondaryFixed().getArgb(scheme)),
        secondaryFixedDim = Color(materialColors.secondaryFixedDim().getArgb(scheme)),
        onSecondaryFixed = Color(materialColors.onSecondaryFixed().getArgb(scheme)),
        onSecondaryFixedVariant = Color(materialColors.onSecondaryFixedVariant().getArgb(scheme)),
        tertiaryFixed = Color(materialColors.tertiaryFixed().getArgb(scheme)),
        tertiaryFixedDim = Color(materialColors.tertiaryFixedDim().getArgb(scheme)),
        onTertiaryFixed = Color(materialColors.onTertiaryFixed().getArgb(scheme)),
        onTertiaryFixedVariant = Color(materialColors.onTertiaryFixedVariant().getArgb(scheme)),
    )
}
