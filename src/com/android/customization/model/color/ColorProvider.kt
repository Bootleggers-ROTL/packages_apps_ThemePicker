/*
 * Copyright (C) 2022 The Android Open Source Project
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
package com.android.customization.model.color

import android.app.WallpaperColors
import android.content.Context
import android.content.res.Resources
import android.content.res.Resources.NotFoundException
import android.content.theming.ThemeStyle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.android.customization.model.CustomizationManager.OptionsFetchedListener
import com.android.customization.model.ResourceConstants.COLOR_BUNDLES_ARRAY_NAME
import com.android.customization.model.ResourceConstants.COLOR_BUNDLE_MAIN_COLOR_PREFIX
import com.android.customization.model.ResourceConstants.COLOR_BUNDLE_NAME_PREFIX
import com.android.customization.model.ResourceConstants.COLOR_BUNDLE_STYLE_PREFIX
import com.android.customization.model.ResourcesApkProvider
import com.android.customization.model.color.ColorProviderUtil.COLOR_SOURCE_HOME
import com.android.customization.model.color.ColorProviderUtil.COLOR_SOURCE_PRESET
import com.android.customization.model.color.ColorProviderUtil.PureColorPreset
import com.android.customization.model.color.ColorUtils.toColorString
import com.android.customization.picker.color.shared.model.ColorType
import com.android.systemui.monet.ColorScheme
import com.google.ux.material.libmonet.hct.Hct
import com.android.wallpaper.config.BaseFlags
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Creates dynamic and preset color options. Reads preset colors from a stub APK. TODO
 * (b/311212666): Make [ColorProvider] and [ColorCustomizationManager] injectable
 */
open class ColorProvider(private val context: Context, stubPackageName: String) {

    private fun getItemStringOrNull(prefix: String, bundleName: String): String? = try {
        resourcesApkProvider.getItemStringFromStub(prefix, bundleName)
    } catch (e: NotFoundException) {
        null
    }

    private fun getItemColorOrNull(prefix: String, bundleName: String): Int? = try {
        resourcesApkProvider.getItemColorFromStub(prefix, bundleName)
    } catch (e: NotFoundException) {
        null
    }


    internal open val resourcesApkProvider = ResourcesApkProvider(context, stubPackageName)

    private var loaderJob: Job? = null
    internal open val monetEnabled = ColorUtils.isMonetEnabled(context)

    private var monochromeBundleName: String? = null

    private val scope =
        if (context is LifecycleOwner) {
            context.lifecycleScope
        } else {
            CoroutineScope(Dispatchers.Default + SupervisorJob())
        }

    private val isColorPickerUpdateEnabled = BaseFlags.get(context).isColorPickerUpdateEnabled()
    private val isThemeServiceEnabled = BaseFlags.get(context).isThemeServiceEnabled()

    private var colorsAvailable = true
    private var presetColorBundles: List<ColorOption>? = null
    private var wallpaperColorBundles: List<ColorOption>? = null
    private var homeWallpaperColors: WallpaperColors? = null

    @ThemeStyle.Type
    val styleList: List<Int> = ColorProviderUtil.getStyleList(isColorPickerUpdateEnabled)

    fun isAvailable(): Boolean {
        return monetEnabled && resourcesApkProvider.isAvailable && colorsAvailable
    }

    suspend fun fetchThemeServiceCompatibleOptions(
        homeWallpaperColors: WallpaperColors?
    ): List<ColorOption> {
        if (!isThemeServiceEnabled)
            throw IllegalStateException(
                "fetchThemeServiceCompatibleOptions should not be used when theme service flag is off"
            )
        val wallpaperColorsChanged = this.homeWallpaperColors != homeWallpaperColors
        if (wallpaperColorsChanged) {
            loadWallpaperOptions(
                homeWallpaperColors = homeWallpaperColors,
                isUsingThemeService = true,
            )
            this.homeWallpaperColors = homeWallpaperColors
        }

        loaderJob?.join()
        if (presetColorBundles == null) {
            loaderJob = scope.launch { loadPresetOptions(isUsingThemeService = true) }
        }
        loaderJob?.join()
        return buildFinalList()
    }

    fun fetch(
        callback: OptionsFetchedListener<ColorOption>?,
        reload: Boolean,
        homeWallpaperColors: WallpaperColors?,
    ) {
        val wallpaperColorsChanged = this.homeWallpaperColors != homeWallpaperColors
        if (wallpaperColorsChanged || reload) {
            loadWallpaperOptions(homeWallpaperColors)
            this.homeWallpaperColors = homeWallpaperColors
        }

        scope.launch {
            // Wait for the previous preset color loading job to finish before evaluating whether to
            // start a new one
            loaderJob?.join()
            if (presetColorBundles == null || reload) {
                loaderJob = launch {
                    try {
                        loadPresetOptions()
                        callback?.onOptionsLoaded(buildFinalList())
                    } catch (e: Throwable) {
                        colorsAvailable = false
                        callback?.onError(e)
                    }
                }
            } else {
                callback?.onOptionsLoaded(buildFinalList())
            }
        }
    }

    private fun loadWallpaperOptions(
        homeWallpaperColors: WallpaperColors?,
        isUsingThemeService: Boolean = false,
    ) {
        if (homeWallpaperColors == null) return

        wallpaperColorBundles =
            if (isColorPickerUpdateEnabled) {
                buildColorSeedOptions(
                    wallpaperColors = homeWallpaperColors,
                    isUsingThemeService = isUsingThemeService,
                )
            } else {
                buildColorAndStyleOptions(wallpaperColors = homeWallpaperColors)
            }
    }

    private fun buildColorAndStyleOptions(
        wallpaperColors: WallpaperColors
    ): MutableList<ColorOption> {
        val bundles: MutableList<ColorOption> = ArrayList()
        val seedColors = wallpaperSeedColors(wallpaperColors)
        for ((i, colorInt) in seedColors.withIndex()) {
            // TODO(b/202145216): Measure time cost in the loop.
            for (style in styleList) {
                val colorOption =
                    ColorProviderUtil.buildBundle(
                        context = context,
                        colorInt = colorInt,
                        // Color option index value starts from 1.
                        index = i + 1,
                        style = style,
                        // The first seed color is the default.
                        isDefault = i == 0,
                        isColorPickerUpdateEnabled = isColorPickerUpdateEnabled,
                        isThemeServiceEnabled = isThemeServiceEnabled,
                    )
                bundles.add(colorOption)
            }
        }
        return bundles
    }

    /**
     * Returns the distinct tones present in [wallpaperColors].
     *
     * [ColorScheme.getSeedColors] ranks the colors Material considers the best seeds, but stops at
     * four. The picker offers more seeds, so the remaining quantized colors are appended when they
     * are chromatic and far enough in hue from the ones already picked. The first entry stays the
     * Material default.
     */
    private fun wallpaperSeedColors(wallpaperColors: WallpaperColors): List<Int> {
        val seeds = ColorScheme.getSeedColors(wallpaperColors).toMutableList()
        val candidates = buildList {
            if (wallpaperColors.allColors.isNotEmpty()) {
                addAll(
                    wallpaperColors.allColors.entries
                        .sortedByDescending { it.value }
                        .map { it.key }
                )
            }
            // Always append mainColors as fallback in case allColors was sparse or filtered out.
            addAll(wallpaperColors.mainColors.map { it.toArgb() })
        }.distinct()

        val seedHcts = seeds.map { Hct.fromInt(it) }.toMutableList()

        fun tryAddCandidates(
            minChroma: Double,
            minHueDistance: Double,
            minToneDistance: Double,
            minChromaDistance: Double,
            targetCount: Int,
        ) {
            for (colorInt in candidates) {
                if (seeds.size >= targetCount) break
                val hct = Hct.fromInt(colorInt)
                if (hct.chroma < minChroma) continue

                val isTooSimilar = seedHcts.any { existing ->
                    val hueClose = hueDistance(hct.hue, existing.hue) < minHueDistance
                    val toneClose = kotlin.math.abs(hct.tone - existing.tone) < minToneDistance
                    val chromaClose = kotlin.math.abs(hct.chroma - existing.chroma) < minChromaDistance
                    hueClose && toneClose && chromaClose
                }
                if (isTooSimilar) continue

                seeds.add(colorInt)
                seedHcts.add(hct)
            }
        }
        // Pass 1: Distinct hues across the full wallpaper palette.
        tryAddCandidates(
            minChroma = MIN_SEED_CHROMA,
            minHueDistance = MIN_SEED_HUE_DISTANCE,
            minToneDistance = Double.MAX_VALUE,
            minChromaDistance = Double.MAX_VALUE,
            targetCount = MAX_WALLPAPER_SEED_COLORS,
        )

        // Pass 2: Same hue family (monochromatic/analogous wallpapers), but distinct tone or chroma.
        if (seeds.size < MIN_WALLPAPER_SEED_COLORS) {
            tryAddCandidates(
                minChroma = MIN_SEED_CHROMA,
                minHueDistance = 4.0,
                minToneDistance = 18.0,
                minChromaDistance = 14.0,
                targetCount = MIN_WALLPAPER_SEED_COLORS,
            )
        }

        // Pass 3: Very muted / near-grayscale wallpapers fallback.
        if (seeds.size < MIN_WALLPAPER_SEED_COLORS) {
            tryAddCandidates(
                minChroma = 0.0,
                minHueDistance = 4.0,
                minToneDistance = 14.0,
                minChromaDistance = 6.0,
                targetCount = MIN_WALLPAPER_SEED_COLORS,
            )
        }
        return seeds
    }

    private fun hueDistance(first: Double, second: Double): Double {
        val difference = kotlin.math.abs(first - second)
        return kotlin.math.min(difference, 360.0 - difference)
    }


    private fun buildColorSeedOptions(
        wallpaperColors: WallpaperColors,
        isUsingThemeService: Boolean,
    ): MutableList<ColorOption> {
        val bundles: MutableList<ColorOption> = ArrayList()
        val seedColors = wallpaperSeedColors(wallpaperColors)
        for ((i, colorInt) in seedColors.withIndex()) {
            // TODO (b/441279631): enable updating color titles
            val colorOption =
                if (isUsingThemeService) {
                    ColorOptionImpl.buildSimplifiedSeedOption(
                        title = "",
                        source = COLOR_SOURCE_HOME,
                        seedColor = colorInt,
                        defaultStyle = ThemeStyle.TONAL_SPOT,
                    )
                } else {
                    ColorProviderUtil.buildBundle(
                        context = context,
                        colorInt = colorInt,
                        // Color option index value starts from 1.
                        index = i + 1,
                        style = ThemeStyle.TONAL_SPOT,
                        // The first seed color is the default.
                        isDefault = i == 0,
                        isColorPickerUpdateEnabled = isColorPickerUpdateEnabled,
                        isThemeServiceEnabled = isThemeServiceEnabled,
                    )
                }
            bundles.add(colorOption)
        }
        return bundles
    }

    private suspend fun loadPresetOptions(isUsingThemeService: Boolean = false) =
        withContext(Dispatchers.IO) {
            val bundles: MutableList<ColorOption> = ArrayList()

            val bundleNames =
                if (isAvailable()) resourcesApkProvider.getItemsFromStub(COLOR_BUNDLES_ARRAY_NAME)
                else emptyArray()

            // keep track of whether monochrome is included in preset colors to determine
            // inclusion in wallpaper colors
            var hasMonochrome = false
            for ((i, bundleName) in bundleNames.withIndex()) {
                val title =
                    resourcesApkProvider.getItemStringFromStub(COLOR_BUNDLE_NAME_PREFIX, bundleName)
                val color =
                    resourcesApkProvider.getItemColorFromStub(
                        COLOR_BUNDLE_MAIN_COLOR_PREFIX,
                        bundleName,
                    )
                val styleName =
                    try {
                        resourcesApkProvider.getItemStringFromStub(
                            COLOR_BUNDLE_STYLE_PREFIX,
                            bundleName,
                        )
                    } catch (e: Resources.NotFoundException) {
                        null
                    }
                @ThemeStyle.Type
                val style =
                    try {
                        if (styleName != null) ThemeStyle.valueOf(styleName)
                        else ThemeStyle.TONAL_SPOT
                    } catch (e: IllegalArgumentException) {
                        ThemeStyle.TONAL_SPOT
                    }
                val pureColorPreset = if (style == ThemeStyle.PURE_COLOR) {
                    PureColorPreset(
                        pureColorAccent = toColorString(color),
                        pureColorPurity = getItemStringOrNull("pure_color_pure_", bundleName),
                        pureColorTertiary = getItemColorOrNull(
                                "pure_color_tertiary_seed_", bundleName)?.let { toColorString(it) },
                        pureColorTertiaryPurity =
                                getItemStringOrNull("pure_color_tertiary_pure_", bundleName),
                        pureColorAccentSource = ColorOption.PureColorAccentSource.PURE_COLOR_BUNDLE,
                        pureColorTonalGain = getItemStringOrNull("pure_color_tonal_gain_", bundleName),
                        pureColorTonalDrop = getItemStringOrNull("pure_color_tonal_drop_", bundleName),
                        pureColorTonalLift = getItemStringOrNull("pure_color_tonal_lift_", bundleName),
                        pureColorTonalHueShift =
                                getItemStringOrNull("pure_color_tonal_hue_shift_", bundleName),
                    )
                } else null
                if (style == ThemeStyle.MONOCHROMATIC) {
                    hasMonochrome = true
                    monochromeBundleName = bundleName
                }
                bundles.add(
                    if (isUsingThemeService) {
                        ColorOptionImpl.buildSimplifiedSeedOption(
                            title = title,
                            source = COLOR_SOURCE_PRESET,
                            seedColor = color,
                            defaultStyle = style,
                        )
                    } else {
                        ColorProviderUtil.buildPreset(
                            title = title,
                            color = color,
                            // Color option index value starts from 1.
                            index = i + 1,
                            style = style,
                            pureColorPreset = pureColorPreset,
                            isColorPickerUpdateEnabled = isColorPickerUpdateEnabled,
                        )
                    }
                )
            }
            if (!hasMonochrome) {
                monochromeBundleName = null
            }

            presetColorBundles = bundles
            loaderJob = null
        }

    private fun buildFinalList(): List<ColorOption> {
        val presetColors = presetColorBundles ?: emptyList()
        val wallpaperColors = wallpaperColorBundles?.toMutableList() ?: mutableListOf()
        if (!isColorPickerUpdateEnabled) {
            insertMonochrome(wallpaperColors)
        }
        return wallpaperColors + presetColors
    }

    private fun insertMonochrome(colorList: MutableList<ColorOption>) {
        // Insert monochrome in the second position if it is enabled and included in preset
        // colors
        monochromeBundleName?.let {
            val title = resourcesApkProvider.getItemStringFromStub(COLOR_BUNDLE_NAME_PREFIX, it)
            val color =
                resourcesApkProvider.getItemColorFromStub(COLOR_BUNDLE_MAIN_COLOR_PREFIX, it)
            if (colorList.isNotEmpty()) {
                colorList.add(
                    1,
                    ColorProviderUtil.buildPreset(
                        title = title,
                        color = color,
                        index = -1,
                        style = ThemeStyle.MONOCHROMATIC,
                        type = ColorType.WALLPAPER_COLOR,
                        isColorPickerUpdateEnabled = isColorPickerUpdateEnabled,
                    ),
                )
            }
        }
    }

    companion object {
        private const val TAG = "ColorProvider"
        // The picker can offer more seeds than the four Material ranks by default.
        private const val MIN_WALLPAPER_SEED_COLORS = 2
        private const val MAX_WALLPAPER_SEED_COLORS = 8
        private const val MIN_SEED_CHROMA = 4.0
        private const val MIN_SEED_HUE_DISTANCE = 14.0
    }
}
