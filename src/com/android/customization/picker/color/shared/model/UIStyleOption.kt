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
 *
 */
package com.android.customization.picker.color.shared.model

import androidx.annotation.ColorInt
import com.android.customization.model.ResourceConstants

/**
 *
 * UIStyleOption is set on the base on UI Styles: Overlays that have a base palette seed,
 * then the system does the rest. With the addition of custom things (like icons, other colors)
 * to make it more than a basic surface tinting.
 *
 * The three package fields mirror the three overlay targets (android, Settings and SystemUI). A
 * style does not need to provide all of them.
 */
data class UIStyleOption(
    val androidPackage: String?,
    val settingsPackage: String? = null,
    val systemUiPackage: String? = null,
    val label: String,
    @ColorInt val lightColor: Int,
    @ColorInt val darkColor: Int,
    /** One of [PROFILE_NONE], [PROFILE_LIGHT], [PROFILE_DARK] or [PROFILE_BOTH]. */
    val profile: Int,
    /** Surface opacity, 0..255. Text colors are never made transparent. */
    val surfaceAlpha: Int,
) {
    /** True for the synthetic entry that removes the current UI style. */
    val isNone: Boolean
        get() = androidPackage == null

    /** Whether this style affects surfaces in [isDark] mode. */
    fun appliesInDark(isDark: Boolean): Boolean =
        when (profile) {
            PROFILE_LIGHT -> !isDark
            PROFILE_DARK -> isDark
            PROFILE_BOTH -> true
            else -> false
        }
    /**
     * Whether the surface alpha applies in [isDark] mode. Mirrors ThemeOverlayController: a style
     * with profile DISABLED but alpha below opaque still applies its alpha in both modes.
     */
    fun alphaAppliesInDark(isDark: Boolean): Boolean =
        appliesInDark(isDark) || (profile == PROFILE_NONE && surfaceAlpha < OPAQUE_ALPHA)

    /** Seed color to preview in [isDark] mode, or null when the style does not apply. */
    @ColorInt
    fun previewSeedColor(isDark: Boolean): Int? =
        if (appliesInDark(isDark)) {
            (if (isDark) darkColor else lightColor).takeIf { it != 0 }
        } else {
            null
        }

    /** Surface opacity as a 0..1 fraction. */
    val surfaceAlphaFraction: Float
        get() = surfaceAlpha.coerceIn(0, OPAQUE_ALPHA) / OPAQUE_ALPHA.toFloat()

    /**
     * The three UI Style overlay categories to write in the theme settings. A package that this
     * style does not provide maps to an empty string so the writer removes that category.
     */
    fun toOverlayPackages(): Map<String, String> =
        mapOf(
            ResourceConstants.OVERLAY_CATEGORY_UI_STYLE_ANDROID to (androidPackage ?: ""),
            ResourceConstants.OVERLAY_CATEGORY_UI_STYLE_SETTINGS to (settingsPackage ?: ""),
            ResourceConstants.OVERLAY_CATEGORY_UI_STYLE_SYSUI to (systemUiPackage ?: ""),
        )


    companion object {
        const val PROFILE_NONE = 0
        const val PROFILE_LIGHT = 1
        const val PROFILE_DARK = 2
        const val PROFILE_BOTH = 3
        const val OPAQUE_ALPHA = 255

        /** Synthetic entry that clears the current UI style. */
        val NONE =
            UIStyleOption(
                androidPackage = null,
                label = "",
                lightColor = 0,
                darkColor = 0,
                profile = PROFILE_NONE,
                surfaceAlpha = OPAQUE_ALPHA,
            )
    }
}
