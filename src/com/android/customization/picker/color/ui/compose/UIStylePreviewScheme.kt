/*
 * Copyright (C) 2026 The Android Open Source Project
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

import android.content.theming.ThemeStyle
import com.android.customization.picker.color.shared.model.UIStyleOption
import com.android.systemui.monet.PureColorPaletteSpec
import com.android.systemui.monet.ColorScheme
import com.google.ux.material.libmonet.dynamiccolor.DynamicScheme
import com.google.ux.material.libmonet.hct.Hct

/**
 * The schemes used by the color picker preview.
 *
 * [accent] always follows the selected Monet style. [uiStyleSurfaces], when present, is a PURE_COLOR
 * scheme built with the UI_STYLE neutral seed: only its surfaces are copied over [accent], so the
 * accent stays untouched.
 */
data class PreviewSchemes(
    val accent: DynamicScheme,
    val uiStyleSurfaces: DynamicScheme?,
)

/**
 * Builds the dynamic scheme used by the color picker preview.
 *
 * UI Style only replaces the neutral/surface seed. The accent seed always comes from the color the
 * user picked, generated with the selected Monet style (PURE_COLOR or any other variant). That keeps
 * the accent (and the freeform color picker preview) untouched while the surfaces follow the
 * selected UI style.
 */
fun buildPreviewScheme(
    accentSeed: Int,
    isDark: Boolean,
    style: Int,
    uiStyle: UIStyleOption,
): PreviewSchemes {
    val accent = ColorScheme(accentSeed, isDark, style).materialScheme
    val neutral =
        uiStyle.previewSeedColor(isDark) ?: return PreviewSchemes(accent, uiStyleSurfaces = null)
    val spec =
        PureColorPaletteSpec.fromSeed(accentSeed)
            .withNeutralSeed(neutral, Hct.fromInt(neutral).chroma, neutral)
    // Contrast 0.0 matches the level SystemUI resolves for estailo_contrast_level=3.
    val uiStylePureColor = ColorScheme(accentSeed, isDark, ThemeStyle.PURE_COLOR, 0.0, spec).materialScheme
    return if (style == ThemeStyle.PURE_COLOR) {
        // The BOALS accent already carries the ESTAILO neutral.
        PreviewSchemes(accent = uiStylePureColor, uiStyleSurfaces = null)
    } else {
        PreviewSchemes(accent = accent, uiStyleSurfaces = uiStylePureColor)
    }
}
