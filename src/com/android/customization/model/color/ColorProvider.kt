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
import android.util.Log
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
            runCatching {
                    loadWallpaperOptions(
                        homeWallpaperColors = homeWallpaperColors,
                        isUsingThemeService = true,
                    )
                }
                .onFailure { Log.w(TAG, "Failed to load wallpaper color options", it) }
            this.homeWallpaperColors = homeWallpaperColors
        }

        if (presetColorBundles == null) {
            val job = scope.launch { loadPresetOptions(isUsingThemeService = true) }
            loaderJob = job
            job.join()
        } else {
            loaderJob?.join()
        }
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
        if (homeWallpaperColors == null) {
            wallpaperColorBundles = mutableListOf()
            return
        }

        wallpaperColorBundles =
            runCatching {
                    if (isColorPickerUpdateEnabled) {
                        buildColorSeedOptions(
                            wallpaperColors = homeWallpaperColors,
                            isUsingThemeService = isUsingThemeService,
                        )
                    } else {
                        buildColorAndStyleOptions(wallpaperColors = homeWallpaperColors)
                    }
                }
                .onFailure { Log.w(TAG, "Failed to build wallpaper color options", it) }
                .getOrDefault(mutableListOf())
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
     * Chromatic wallpaper colors, grouped by hue and ordered by the area each group covers.
     * Blacks, whites and grays are only used when the wallpaper has nothing else.
     */
    private fun wallpaperSeedColors(wallpaperColors: WallpaperColors): List<Int> {
        val population = wallpaperColors.allColors
        val total = population.values.sum()
        val chromatic =
            population.entries
                .filter {
                    val hct = Hct.fromInt(it.key)
                    hct.chroma >= MIN_SEED_CHROMA && hct.tone in MIN_SEED_TONE..MAX_SEED_TONE
                }
                .sortedByDescending { it.value }

        // Each group holds shades of one hue; the first member is its most common shade.
        val groups = mutableListOf<MutableList<Map.Entry<Int, Int>>>()
        for (entry in chromatic) {
            val hue = Hct.fromInt(entry.key).hue
            val group =
                groups.firstOrNull {
                    val difference = kotlin.math.abs(Hct.fromInt(it.first().key).hue - hue)
                    kotlin.math.min(difference, 360.0 - difference) < SAME_HUE_DISTANCE
                }
            if (group != null) group.add(entry) else groups.add(mutableListOf(entry))
        }

        val seeds =
            groups
                .filter { group -> group.sumOf { it.value } >= total * MIN_SEED_SHARE }
                .sortedByDescending { group -> group.sumOf { it.value } }
                .take(MAX_WALLPAPER_SEED_COLORS)
                // Represent the group with its most vivid shade that still covers some area.
                .map { group ->
                    group.maxByOrNull { it.value * Hct.fromInt(it.key).chroma }!!.key
                }
                .toMutableList()

        // Single-hue wallpapers: offer a second shade of that hue.
        if (seeds.size == 1) {
            chromatic
                .firstOrNull { labDistance(it.key, seeds[0]) >= MIN_SEED_DISTANCE }
                ?.let { seeds.add(it.key) }
        }

        // Grayscale wallpapers, or no population data.
        return seeds.ifEmpty {
            population.entries
                .sortedByDescending { it.value }
                .map { it.key }
                .take(MIN_WALLPAPER_SEED_COLORS)
                .ifEmpty { wallpaperColors.mainColors.map { it.toArgb() } }
        }
    }

    private fun labDistance(first: Int, second: Int): Double {
        val a = DoubleArray(3)
        val b = DoubleArray(3)
        androidx.core.graphics.ColorUtils.colorToLAB(first, a)
        androidx.core.graphics.ColorUtils.colorToLAB(second, b)
        return androidx.core.graphics.ColorUtils.distanceEuclidean(a, b)
    }

    /**
     * Builds the default wallpaper seed option (seed 1) for [wallpaperColors] using [style].
     *
     * Used when the wallpaper changes while the active color came from a wallpaper seed: the
     * stored color has to follow the new wallpaper instead of staying pinned to the old seed.
     * The option mirrors the first entry of [buildColorSeedOptions], including its index and
     * default flags, so applying it is equivalent to picking seed 1 in the picker with the same
     * style the user had selected.    
     */
    fun buildFirstWallpaperSeedOption(
        wallpaperColors: WallpaperColors,
        @ThemeStyle.Type style: Int,
    ): ColorOption? {
        val colorInt = wallpaperSeedColors(wallpaperColors).firstOrNull() ?: return null
        return if (isColorPickerUpdateEnabled) {
            ColorOptionImpl.buildSimplifiedSeedOption(
                title = "",
                source = COLOR_SOURCE_HOME,
                seedColor = colorInt,
                defaultStyle = style,
            )
        } else {
            ColorProviderUtil.buildBundle(
                context = context,
                colorInt = colorInt,
                // Seed 1 is the first entry; option indexes start at 1.
                index = 1,
                style = style,
                isDefault = true,
                isColorPickerUpdateEnabled = isColorPickerUpdateEnabled,
                isThemeServiceEnabled = isThemeServiceEnabled,
            )
        }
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
            try {
                val bundles: MutableList<ColorOption> = ArrayList()

                val bundleNames =
                    if (isAvailable()) {
                        runCatching {
                            resourcesApkProvider.getItemsFromStub(COLOR_BUNDLES_ARRAY_NAME)
                        }.onFailure { Log.w(TAG, "Failed to load preset color bundle names", it) }
                            .getOrDefault(emptyArray())
                    } else {
                        emptyArray()
                    }

                // keep track of whether monochrome is included in preset colors to determine
                // inclusion in wallpaper colors
                var hasMonochrome = false
                for ((i, bundleName) in bundleNames.withIndex()) {
                    try {
                    val title =
                        resourcesApkProvider.getItemStringFromStub(
                            COLOR_BUNDLE_NAME_PREFIX,
                            bundleName,
                        )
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
                            pureColorPurity = getItemStringOrNull("pure_color_accent_affinity_", bundleName),
                            pureColorTertiary = getItemColorOrNull(
                                "pure_color_tertiary_color_", bundleName
                            )?.let { toColorString(it) },
                            pureColorTertiaryPurity =
                                getItemStringOrNull("pure_color_tertiary_affinity_", bundleName),
                            pureColorAccentSource =
                                ColorOption.PureColorAccentSource.PURE_COLOR_BUNDLE,
                            pureColorTonalGain =
                                getItemStringOrNull("pure_color_tonal_gain_", bundleName),
                            pureColorTonalDrop =
                                getItemStringOrNull("pure_color_tonal_drop_", bundleName),
                            pureColorTonalLift =
                                getItemStringOrNull("pure_color_tonal_lift_", bundleName),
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
                } catch (e: Throwable) {
                    Log.w(TAG, "Failed to load preset color bundle: $bundleName", e)
                }
            }
                if (!hasMonochrome) {
                    monochromeBundleName = null
                }

                if (isAvailable() || bundleNames.isNotEmpty() || bundles.isNotEmpty()) {
                    presetColorBundles = bundles
                } else if (presetColorBundles == null) {
                    presetColorBundles = emptyList()
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to load preset color options", e)
                if (presetColorBundles == null) {
                    presetColorBundles = emptyList()
                }
            } finally {
                loaderJob = null
            }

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
        private const val MAX_WALLPAPER_SEED_COLORS = 6
        private const val MIN_SEED_SHARE = 0.05 // ignora colores que cubren menos del 1%
        private const val MIN_SEED_CHROMA = 16.0 // debajo de esto se considera gris
        private const val MIN_SEED_TONE = 15.0 // debajo de esto se considera negro
        private const val MAX_SEED_TONE = 90.0 // encima de esto se considera blanco
        private const val SAME_HUE_DISTANCE = 20.0
        private const val MIN_SEED_DISTANCE = 15.0 // más bajo: admite tonos más parecidos
    }
}
