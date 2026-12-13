/*
 * Copyright (C) 2024 The Android Open Source Project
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
package com.android.customization.picker.color.data.repository

import android.Manifest.permission
import android.app.ThemeManager
import android.app.WallpaperColors
import android.app.WallpaperManager
import android.content.Context
import android.content.om.OverlayIdentifier
import android.content.om.OverlayInfo
import android.content.om.OverlayManager
import android.content.pm.PackageManager
import android.content.theming.IThemeSettingsCallback
import android.content.theming.ThemeSettings
import android.content.theming.ThemeStyle
import android.database.ContentObserver
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import androidx.core.graphics.toColorInt
import com.android.customization.model.CustomizationManager
import com.android.customization.model.ResourceConstants
import com.android.customization.model.color.ColorCustomizationManager
import com.android.customization.model.color.ColorOption
import com.android.customization.model.color.ColorOptionImpl
import com.android.customization.model.color.ColorProvider
import com.android.customization.model.color.ColorProviderUtil
import com.android.customization.model.color.ColorProviderUtil.hueToColorOption
import com.android.customization.module.CustomizationPreferences
import com.android.customization.picker.color.shared.model.ColorType
import com.android.customization.picker.color.shared.model.UIStyleOption
import com.android.systemui.monet.ColorScheme
import com.android.themepicker.R
import com.android.wallpaper.config.BaseFlags
import com.android.wallpaper.model.Screen
import com.android.wallpaper.module.WallpaperPreferences
import com.android.wallpaper.picker.customization.data.content.WallpaperClient
import com.android.wallpaper.picker.di.modules.BackgroundDispatcher
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Singleton
class ColorPickerRepositoryImpl
@Inject
constructor(
    @ApplicationContext private val appContext: Context,
    @BackgroundDispatcher scope: CoroutineScope,
    @BackgroundDispatcher backgroundDispatcher: CoroutineDispatcher,
    private val colorManager: ColorCustomizationManager,
    private val themeManager: ThemeManager?,
    private val wallpaperPreferences: WallpaperPreferences,
    client: WallpaperClient,
    private val baseFlags: BaseFlags,
) : ColorPickerRepository {

    // ThemeManager is only non-null when theme service flag is enabled
    private val shouldUseThemeService =
        baseFlags.isColorPickerUpdateEnabled() &&
            themeManager != null &&
            appContext.checkSelfPermission(permission.UPDATE_THEME_SETTINGS) ==
                PackageManager.PERMISSION_GRANTED
    private val colorProvider =
        ColorProvider(appContext, appContext.getString(R.string.themes_stub_package))
    private val overlayManager: OverlayManager? =
        appContext.getSystemService(OverlayManager::class.java)
    // Constructor parameters without `val` are not visible from member functions.
    private val ioDispatcher: CoroutineDispatcher = backgroundDispatcher

    init {
        if (shouldUseThemeService) {
            Log.d(TAG, "Using theme service")
        }
    }

    private val wallpaperColorsCallback: Flow<Pair<Screen, WallpaperColors?>> =
        callbackFlow {
                trySend(Pair(Screen.HOME_SCREEN, client.getWallpaperColors(Screen.HOME_SCREEN)))
                trySend(Pair(Screen.LOCK_SCREEN, client.getWallpaperColors(Screen.LOCK_SCREEN)))
                val listener = { colors: WallpaperColors?, which: Int ->
                    if (which and WallpaperManager.FLAG_SYSTEM != 0) {
                        trySend(Pair(Screen.HOME_SCREEN, colors))
                    }
                    if (which and WallpaperManager.FLAG_LOCK != 0) {
                        trySend(Pair(Screen.LOCK_SCREEN, colors))
                    }
                }
                client.addOnColorsChangedListener(listener, Handler(Looper.getMainLooper()))
                awaitClose { client.removeOnColorsChangedListener(listener) }
            }
            .flowOn(backgroundDispatcher)
            // Make this a shared flow to make sure only one listener is added.
            .shareIn(scope = scope, started = SharingStarted.WhileSubscribed(), replay = 1)
    // BOALS is applied through ColorCustomizationManager, so ThemeSettings never sees its seed.
    // Track the last style written by this repository to read the overlay setting back instead.
    // Initialize from the stored overlay style so a BOALS selection survives process restarts.
    private val lastAppliedStyle =
        MutableStateFlow<Int?>(
            colorManager.currentStyle?.let { runCatching { ThemeStyle.valueOf(it) }.getOrNull() }
        )

    private val storedUIStylePackage: Flow<String?> =
        callbackFlow {
                fun readCurrent(): String? =
                    runCatching {
                            val stored =
                                Settings.Secure.getString(
                                    appContext.contentResolver,
                                    ResourceConstants.THEME_SETTING,
                                )
                            if (TextUtils.isEmpty(stored)) {
                                null
                            } else {
                                val raw =
                                    JSONObject(stored)
                                        .optString(
                                            ResourceConstants.OVERLAY_CATEGORY_UI_STYLE_ANDROID,
                                            "",
                                        )
                                if (raw.isEmpty()) null
                                else
                                    OverlayIdentifier.fromString(raw).packageName?.takeIf {
                                        it.isNotEmpty()
                                    }
                            }
                        }
                        .getOrNull()

                val observer =
                    object : ContentObserver(Handler(Looper.getMainLooper())) {
                        override fun onChange(selfChange: Boolean, uri: Uri?) {
                            trySend(readCurrent())
                        }
                    }
                appContext.contentResolver.registerContentObserver(
                    Settings.Secure.getUriFor(ResourceConstants.THEME_SETTING),
                    false,
                    observer,
                )
                trySend(readCurrent())
                awaitClose { appContext.contentResolver.unregisterContentObserver(observer) }
            }
            .flowOn(backgroundDispatcher)
            .shareIn(scope = scope, started = SharingStarted.WhileSubscribed(), replay = 1)

    private val settingsChanged =
        callbackFlow {
                trySend(Unit)
                colorManager.setListener { trySend(Unit) }
                awaitClose { colorManager.setListener(null) }
            }
            // Make this a shared flow to prevent colorManager.setListener from being called
            // every time this flow is collected, since colorManager is a singleton.
            .shareIn(scope = scope, started = SharingStarted.WhileSubscribed(), replay = 1)
    /**
     * UI styles (ESTAILO) installed on the device. The list is read once: installing or removing an
     * overlay package already requires an overlay refresh.
     */
    private val installedUIStyles: Flow<List<UIStyleOption>> =
        flow {
                fun overlaysFor(target: String, category: String): Map<String, String> =
                    runCatching { overlayManager?.getOverlayInfosForTarget(target, appContext.user) }
                        .onFailure { Log.w(TAG, "UI_STYLE: list failed", it) }
                        .getOrNull()
                        .orEmpty()
                        .filter { it.category == category }
                        .distinctBy { it.packageName }
                        .mapNotNull { info ->
                            resolveAppLabel(info.packageName)?.let { label -> label to info.packageName }
                        }
                        .toMap()
                val candidates =
                    runCatching {
                            overlayManager?.getOverlayInfosForTarget(
                                ResourceConstants.ANDROID_PACKAGE,
                                appContext.user,
                            )
                        }
                        .onFailure { Log.w(TAG, "UI_STYLE: list failed", it) }
                        .getOrNull()
                        .orEmpty()
                        .filter { it.category == ResourceConstants.OVERLAY_CATEGORY_UI_STYLE_ANDROID }
                        .distinctBy { it.packageName }
                val settingsByLabel =
                    overlaysFor(
                        ResourceConstants.SETTINGS_PACKAGE,
                        ResourceConstants.OVERLAY_CATEGORY_UI_STYLE_SETTINGS,
                    )
                val sysuiByLabel =
                    overlaysFor(
                        ResourceConstants.SYSUI_PACKAGE,
                        ResourceConstants.OVERLAY_CATEGORY_UI_STYLE_SYSUI,
                    )
                val options = mutableListOf(UIStyleOption.NONE)
                candidates.forEach { info ->
                    // The user may have installed a broken package; skip it, don't crash.
                    val option =
                        runCatching { readUIStyleOption(info, settingsByLabel, sysuiByLabel) }
                            .onFailure {
                                Log.w(TAG, "UI_STYLE: read failed for ${info.packageName}", it)
                            }
                            .getOrNull()
                    option?.let(options::add)
                }
                emit(options)
            }
            .flowOn(backgroundDispatcher)
            .shareIn(scope = scope, started = SharingStarted.Lazily, replay = 1)

    override val uiStyleOptions: Flow<List<UIStyleOption>> = installedUIStyles

    override val selectedUIStyle: Flow<UIStyleOption> =
        combine(installedUIStyles, storedUIStylePackage) { options, selectedPackage ->
            options.firstOrNull { it.androidPackage == selectedPackage } ?: UIStyleOption.NONE
        }

    private val homeWallpaperColors: Flow<WallpaperColors?> =
        wallpaperColorsCallback
            .filter { (screen, _) -> screen == Screen.HOME_SCREEN }
            .map { (_, colors) -> colors }
    private val lockWallpaperColors: Flow<WallpaperColors?> =
        wallpaperColorsCallback
            .filter { (screen, _) -> screen == Screen.LOCK_SCREEN }
            .map { (_, colors) -> colors }

    private val _colorOptions: Flow<List<Pair<ColorType, List<ColorOption>>>> =
        if (shouldUseThemeService) {
            homeWallpaperColors
                .map { homeColors ->
                    runCatching {
                            val optionMap =
                                colorProvider
                                    .fetchThemeServiceCompatibleOptions(homeColors)
                                    .groupBy { option ->
                                        when (option.source) {
                                            ColorProviderUtil.COLOR_SOURCE_HOME ->
                                                ColorType.WALLPAPER_COLOR
                                            else -> ColorType.PRESET_COLOR
                                        }
                                    }
                            listOf(
                                ColorType.WALLPAPER_COLOR to
                                    (optionMap[ColorType.WALLPAPER_COLOR] ?: emptyList()),
                                ColorType.PRESET_COLOR to
                                    (optionMap[ColorType.PRESET_COLOR] ?: emptyList()),
                            )
                        }
                        .onFailure { Log.w(TAG, "Failed to load color options", it) }
                        .getOrDefault(
                            listOf(
                                ColorType.WALLPAPER_COLOR to emptyList(),
                                ColorType.PRESET_COLOR to emptyList(),
                            )
                        )
                }
                // Fetching from color provider is time consuming. Start collecting Lazily to make
                // sure color options are pre-populated and not re-fetched each time when entering
                // the color floating sheet.
                .shareIn(scope = scope, started = SharingStarted.Lazily, replay = 1)
        } else {
            combine(homeWallpaperColors, lockWallpaperColors) { homeColors, lockColors ->
                    suspendCancellableCoroutine { continuation ->
                        colorManager.setWallpaperColors(homeColors, lockColors)
                        colorManager.fetchOptions(
                            object : CustomizationManager.OptionsFetchedListener<ColorOption> {
                                override fun onOptionsLoaded(options: MutableList<ColorOption>?) {
                                    val wallpaperColorOptions: MutableList<ColorOption> =
                                        mutableListOf()
                                    val presetColorOptions: MutableList<ColorOption> =
                                        mutableListOf()
                                    options?.forEach { option ->
                                        when (val colorType = (option as ColorOptionImpl).type) {
                                            ColorType.WALLPAPER_COLOR ->
                                                wallpaperColorOptions.add(option)
                                            ColorType.PRESET_COLOR -> presetColorOptions.add(option)
                                            else ->
                                                Log.e(
                                                    TAG,
                                                    "This color type should not be in the CustomizationManager list: $colorType",
                                                )
                                        }
                                    }
                                    continuation.resumeWith(
                                        Result.success(
                                            listOf(
                                                ColorType.WALLPAPER_COLOR to wallpaperColorOptions,
                                                ColorType.PRESET_COLOR to presetColorOptions,
                                            )
                                        )
                                    )
                                }

                                override fun onError(throwable: Throwable?) {
                                    Log.e(TAG, "Error loading theme bundles", throwable)
                                    continuation.resumeWith(
                                        Result.failure(
                                            throwable ?: Throwable("Error loading theme bundles")
                                        )
                                    )
                                }
                            },
                            /* reload= */ false,
                        )
                    }
                }
                .shareIn(scope = scope, started = SharingStarted.WhileSubscribed(), replay = 1)
        }

    private val _freeformColorHue =
        MutableStateFlow((wallpaperPreferences as CustomizationPreferences).getFreeformColorHue())
    override val freeformColorHue = _freeformColorHue.asStateFlow()

    override val colorOptions: Flow<List<Pair<ColorType, List<ColorOption>>>> =
        if (baseFlags.isColorPickerComposeEnabled()) {
            combine(_colorOptions, _freeformColorHue) { options, hue ->
                hue?.let {
                    options.toMutableList().apply {
                        add(
                            index = 0,
                            element = ColorType.FREEFORM_COLOR to listOf(hueToColorOption(hue)),
                        )
                    }
                } ?: options
            }
        } else {
            _colorOptions
        }

    private val selectedThemeSettings =
        callbackFlow {
                trySend(themeManager?.themeSettingsOrDefault)
                val callback =
                    object : IThemeSettingsCallback.Stub() {
                        override fun onSettingsChanged(
                            oldSettings: ThemeSettings?,
                            newSettings: ThemeSettings?,
                        ) {
                            newSettings?.let { trySend(it) }
                        }
                    }
                themeManager?.registerThemeSettingsCallback(callback)
                awaitClose { themeManager?.unregisterThemeSettingsCallback(callback) }
            }
            .shareIn(scope = scope, started = SharingStarted.WhileSubscribed(), replay = 1)

    override val selectedColorOption =
        if (shouldUseThemeService) {
                combine(selectedThemeSettings, settingsChanged, lastAppliedStyle) {
                        themeSettings,
                        _,
                        appliedStyle,
                    ->
                    val storedStyle =
                        colorManager.currentStyle?.let { name ->
                            runCatching { ThemeStyle.valueOf(name) }.getOrNull()
                        }
                    val effectiveAppliedStyle = appliedStyle ?: storedStyle
                    val themeSeed = themeSettings?.seedColors()?.firstOrNull()?.toArgb()
                    if (effectiveAppliedStyle == ThemeStyle.PURE_COLOR) {
                        getSettingsColorOption()
                    } else if (themeSettings != null && themeSeed != null) {
                        ColorOptionImpl.buildSimplifiedSeedOption(
                            title = null,
                            source = themeSettings.colorSource(),
                            seedColor = themeSeed,
                            defaultStyle = themeSettings.themeStyle(),
                        )
                    } else {
                        // Theme service can have no usable seed on fresh/overlay-owned states.
                        getSettingsColorOption()
                    }
                }
            } else {
                combine(colorOptions, settingsChanged) { options, _ ->
                    options.forEach { (_, optionsByType) ->
                        optionsByType.forEach {
                            if (it.isActive(colorManager)) {
                                return@combine it
                            }
                        }
                    }
                    return@combine getSettingsColorOption()
                }
            }
            .shareIn(scope = scope, started = SharingStarted.WhileSubscribed(), replay = 1)

    override val styleList: List<Int> = colorProvider.styleList

    private fun getSettingsColorOption(): ColorOption {
        return runCatching {
                val overlays: Map<String, String> = colorManager.currentOverlays
                val style: Int =
                    colorManager.currentStyle?.let { name ->
                        runCatching { ThemeStyle.valueOf(name) }.getOrNull()
                    } ?: ThemeStyle.TONAL_SPOT
                val source: String? = colorManager.currentColorSource
                val builder = ColorOptionImpl.Builder()
                builder.source = source
                builder.style = style
                for (overlay in overlays) {
                    builder.addOverlayPackage(overlay.key, overlay.value)
                }
                val seedColorInt =
                    overlays[ResourceConstants.OVERLAY_CATEGORY_SYSTEM_PALETTE]
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { value ->
                            runCatching {
                                    if (!value.startsWith("#")) "#$value".toColorInt()
                                    else value.toColorInt()
                                }
                                .getOrNull()
                        }
                if (seedColorInt != null) {
                    builder.seedColor = seedColorInt
                    builder.lightColors =
                        ColorProviderUtil.getColorPreview(
                            ColorScheme(seedColorInt, /* darkTheme= */ false, style),
                            source,
                            /* darkTheme= */ false,
                        )
                    builder.darkColors =
                        ColorProviderUtil.getColorPreview(
                            ColorScheme(seedColorInt, /* darkTheme= */ true, style),
                            source,
                            /* darkTheme= */ true,
                        )
                } else {
                    builder.lightColors =
                        intArrayOf(
                            Color.TRANSPARENT,
                            Color.TRANSPARENT,
                            Color.TRANSPARENT,
                            Color.TRANSPARENT,
                        )
                    builder.darkColors =
                        intArrayOf(
                            Color.TRANSPARENT,
                            Color.TRANSPARENT,
                            Color.TRANSPARENT,
                            Color.TRANSPARENT,
                        )
                }
                builder.build()
            }
            .getOrElse { e ->
                Log.w(TAG, "Failed to build settings color option", e)
                ColorOptionImpl.Builder()
                    .apply {
                        source = null
                        style = ThemeStyle.TONAL_SPOT
                        lightColors =
                            intArrayOf(
                                Color.TRANSPARENT,
                                Color.TRANSPARENT,
                                Color.TRANSPARENT,
                                Color.TRANSPARENT,
                            )
                        darkColors =
                            intArrayOf(
                                Color.TRANSPARENT,
                                Color.TRANSPARENT,
                                Color.TRANSPARENT,
                                Color.TRANSPARENT,
                            )
                    }
                    .build()
            }
    }

    override val selectedStyle: Flow<Int?> =
        if (shouldUseThemeService) {
            combine(selectedThemeSettings, settingsChanged, lastAppliedStyle) { settings, _, appliedStyle ->
                val storedStyle =
                    colorManager.currentStyle?.let { name ->
                        runCatching { ThemeStyle.valueOf(name) }.getOrNull()
                    }
                val effectiveAppliedStyle = appliedStyle ?: storedStyle
                if (effectiveAppliedStyle == ThemeStyle.PURE_COLOR) {
                    ThemeStyle.PURE_COLOR
                } else {
                    settings?.themeStyle() ?: storedStyle
                }
            }
        } else {
            settingsChanged.map {
                colorManager.currentStyle?.let { ThemeStyle.valueOf(it) } ?: ThemeStyle.TONAL_SPOT
            }
        }

    // A color that came from a wallpaper seed must follow the wallpaper. Watch wallpaper color
    // changes and reapply the color built from the new seed 1 while keeping the current style and
    // ESTAILO selection. Preset, user and BOALS-bundle colors are left untouched.
    init {
        scope.launch {
            homeWallpaperColors
                .distinctUntilChanged()
                // The first emission is the wallpaper that is already applied at startup.
                .drop(1)
                .collect { colors ->
                    runCatching {
                            if (colors == null) return@runCatching
                            val previous = selectedColorOption.firstOrNull() ?: return@runCatching
                            val storedStyle =
                                colorManager.currentStyle?.let { name ->
                                    runCatching { ThemeStyle.valueOf(name) }.getOrNull()
                                }
                            val selected = selectedStyle.firstOrNull()
                            // BOALS is applied through ColorCustomizationManager, so ThemeSettings can
                            // still report the previous style. Use the overlay setting in that case.
                            val style =
                                if (storedStyle == ThemeStyle.PURE_COLOR &&
                                    (selected == null || selected == ThemeStyle.TONAL_SPOT)
                                ) {
                                    ThemeStyle.PURE_COLOR
                                } else {
                                    selected ?: storedStyle ?: previous.style
                                }
                            val previousSource: String?
                            val previousSeed: Int
                            if (style == ThemeStyle.PURE_COLOR) {
                                // BOALS never reaches ThemeSettings: the seed and the color source live
                                // in the overlay setting written by ColorCustomizationManager. Reading
                                // them from `previous` would see a stale source and skip every refresh.
                                previousSource = colorManager.currentColorSource
                                previousSeed =
                                    colorManager.currentOverlays[
                                        ResourceConstants.OVERLAY_CATEGORY_SYSTEM_PALETTE
                                    ]?.let { value ->
                                        runCatching {
                                            if (value.startsWith("#")) value.toColorInt()
                                            else "#$value".toColorInt()
                                        }.getOrNull()
                                    } ?: previous.seedColor
                            } else {
                                previousSource = previous.source
                                previousSeed = previous.seedColor
                            }
                            if (previousSource != ColorProviderUtil.COLOR_SOURCE_HOME)
                                return@runCatching
                            val seed =
                                colorProvider.buildFirstWallpaperSeedOption(colors, style)
                                    ?: return@runCatching
                            if (seed.seedColor == previousSeed) return@runCatching
                            val uiStyle = selectedUIStyle.firstOrNull()?.takeUnless { it.isNone }
                            apply(seed, style, uiStyle)
                        }
                        .onFailure { Log.w(TAG, "Failed to refresh wallpaper color seed", it) }
                }
        }
    }

    override suspend fun apply(colorOption: ColorOption): Boolean {
        @Suppress("NAME_SHADOWING")
        val colorOption =
            if (colorOption.style == ThemeStyle.PURE_COLOR) {
                colorOptionForStyle(colorOption, ThemeStyle.PURE_COLOR)
            } else {
                colorOption
            }
        lastAppliedStyle.value = colorOption.style
        if (shouldUseThemeService && colorOption.style != ThemeStyle.PURE_COLOR) {
            val settings =
                ThemeSettings.Builder()
                    .setSeedColors(Color.valueOf(colorOption.seedColor))
                    .setThemeStyle(colorOption.style)
                    .setColorSource(colorOption.source)
                    .setAppliedTimestamp(Instant.now())
                    .build()
            Log.d(TAG, "Applying theme using theme service: $settings")
            val success = themeManager!!.updateThemeSettings(settings)
            if (!success) {
                Log.w(TAG, "Failed to apply theme using theme service")
            }
            return success
        } else {
            return suspendCancellableCoroutine { continuation ->
                colorManager.apply(
                    colorOption,
                    object : CustomizationManager.Callback {
                        override fun onSuccess() {
                            continuation.resumeWith(Result.success(true))
                        }

                        override fun onError(throwable: Throwable?) {
                            Log.w(TAG, "Apply theme with error", throwable)
                            continuation.resumeWith(Result.success(false))
                        }
                    },
                )
            }
        }
    }

    /** Selects a color option and style and returns whether the operation was successful */
    override suspend fun apply(colorOption: ColorOption, @ThemeStyle.Type style: Int): Boolean =
        apply(colorOptionForStyle(colorOption, style))

    /**
     * Selects a color option, style and ESTAILO UI style.
     *
     * With ThemeService and a non-BOALS style, the service owns the color settings, so the color
     * is written through it and the ESTAILO categories are written afterwards without touching the
     * rest of the JSON. BOALS and the legacy path still write color and ESTAILO together in one
     * [ColorCustomizationManager] write.
     */
    override suspend fun apply(
        colorOption: ColorOption,
        @ThemeStyle.Type style: Int,
        uiStyle: UIStyleOption?,
    ): Boolean {
        val colorOptionForApply = colorOptionForStyle(colorOption, style)
        if (uiStyle == null) {
            return apply(colorOptionForApply)
        }
        if (shouldUseThemeService && style != ThemeStyle.PURE_COLOR) {
            // Write UIStyle keys first so ThemeStateManager reads and preserves them when
            // applying the Monet settings, avoiding a read-modify-write race on THEME_SETTING.
            if (!applyUIStyle(uiStyle)) {
                return false
            }
            return apply(colorOptionForApply)
        }
        return suspendCancellableCoroutine { continuation ->
            colorManager.apply(
                colorOptionForApply,
                uiStyle.toOverlayPackages(),
                object : CustomizationManager.Callback {
                    override fun onSuccess() {
                        continuation.resumeWith(Result.success(true))
                    }

                    override fun onError(throwable: Throwable?) {
                        Log.w(TAG, "Apply theme with error", throwable)
                        continuation.resumeWith(Result.success(false))
                    }
                },
            )
        }
    }

    /** Rebuilds [colorOption] with [style], which may be BOALS even for non-BOALS seeds. */
    private fun colorOptionForStyle(
        colorOption: ColorOption,
        @ThemeStyle.Type style: Int,
    ): ColorOption =
        run {
            if (style == ThemeStyle.PURE_COLOR) {
                if (colorOption.source == ColorProviderUtil.COLOR_SOURCE_PRESET) {
                    ColorProviderUtil.buildPreset(
                        title = colorOption.title.orEmpty(),
                        color = colorOption.seedColor,
                        index = colorOption.index,
                        style = style,
                        pureColorPreset = (colorOption as? ColorOptionImpl)?.pureColorPreset,
                        isColorPickerUpdateEnabled = baseFlags.isColorPickerUpdateEnabled(),
                    )
                } else {
                    ColorProviderUtil.buildBundle(
                        context = appContext,
                        colorInt = colorOption.seedColor,
                        index = colorOption.index,
                        style = style,
                        // A default option serializes to an empty JSON, which would drop every
                        // pure_color_* key and make SystemUI fall back to the blue accent.
                        isDefault = false,
                        isColorPickerUpdateEnabled = baseFlags.isColorPickerUpdateEnabled(),
                        isThemeServiceEnabled = false,
                    )
                }
            } else if (style == colorOption.style) {
                colorOption
            } else if (shouldUseThemeService) {
                ColorOptionImpl.buildSimplifiedSeedOption(
                    title = colorOption.title,
                    source = colorOption.source,
                    seedColor = colorOption.seedColor,
                    defaultStyle = style,
                )
            } else {
                if (colorOption.source == ColorProviderUtil.COLOR_SOURCE_PRESET) {
                    ColorProviderUtil.buildPreset(
                        title = colorOption.title.orEmpty(),
                        color = colorOption.seedColor,
                        index = colorOption.index,
                        style = style,
                        isColorPickerUpdateEnabled = baseFlags.isColorPickerUpdateEnabled(),
                    )
                } else {
                    ColorProviderUtil.buildBundle(
                        context = appContext,
                        colorInt = colorOption.seedColor,
                        index = colorOption.index,
                        style = style,
                        isDefault = colorOption.isDefault,
                        isColorPickerUpdateEnabled = baseFlags.isColorPickerUpdateEnabled(),
                        isThemeServiceEnabled = baseFlags.isThemeServiceEnabled(),
                    )
                }
            }
        }

    override fun saveFreeformColor(hue: Float) {
        (wallpaperPreferences as CustomizationPreferences).setFreeformColorHue(hue)
        _freeformColorHue.value = hue
    }

    private fun resolveAppLabel(packageName: String): String? =
        runCatching {
                appContext.packageManager
                    .getApplicationLabel(
                        appContext.packageManager.getApplicationInfo(packageName, /* flags= */ 0)
                    )
                    .toString()
            }
            .getOrNull()

    /** Reads the metadata an ESTAILO overlay publishes through its resources. */
    private fun readUIStyleOption(
        info: OverlayInfo,
        settingsByLabel: Map<String, String>,
        sysuiByLabel: Map<String, String>,
    ): UIStyleOption? =
        runCatching {
                val packageResources =
                    appContext.createPackageContext(info.packageName, 0).resources
                fun colorId(name: String): Int =
                    packageResources.getIdentifier(name, "color", info.packageName)
                fun integerId(name: String): Int =
                    packageResources.getIdentifier(name, "integer", info.packageName)

                val lightId = colorId("uistyle_color_light")
                val darkId = colorId("uistyle_color_dark")
                val alphaId = integerId("uistyle_surface_alpha")
                val alpha =
                    if (alphaId != 0) {
                        packageResources.getInteger(alphaId).coerceIn(0, UIStyleOption.OPAQUE_ALPHA)
                    } else {
                        UIStyleOption.OPAQUE_ALPHA
                    }
                if (lightId == 0 && darkId == 0 && alpha >= UIStyleOption.OPAQUE_ALPHA) {
                    // Not a valid UIStyle overlay (defines neither custom surfaces nor alpha).
                    return@runCatching null
                }
                val lightColor =
                    if (lightId != 0) packageResources.getColor(lightId, null) else 0
                val darkColor = if (darkId != 0) packageResources.getColor(darkId, null) else 0
                val profileId = integerId("uistyle_color_profile")
                val profile =
                    when {
                        profileId != 0 -> packageResources.getInteger(profileId)
                        lightId != 0 && darkId != 0 -> UIStyleOption.PROFILE_BOTH
                        darkId != 0 -> UIStyleOption.PROFILE_DARK
                        lightId != 0 -> UIStyleOption.PROFILE_LIGHT
                        // Transparency-only: UIStyleSpecResolver resolves this case to BOTH.
                        else -> UIStyleOption.PROFILE_BOTH
                    }
                val label = resolveAppLabel(info.packageName) ?: return@runCatching null

                UIStyleOption(
                    androidPackage = info.packageName,
                    // Grouped like AOSP icon packs: android overlay is the anchor, while
                    // settings and systemui overlays are optional and matched by theme label.
                    settingsPackage = settingsByLabel[label],
                    systemUiPackage = sysuiByLabel[label],
                    label = label,
                    lightColor = if (lightColor != 0) lightColor else darkColor,
                    darkColor = if (darkColor != 0) darkColor else lightColor,
                    profile = profile,
                    surfaceAlpha = alpha,
                )
            }
            .getOrNull()

    /**
     * Writes the ESTAILO overlay trio into the same secure setting [ColorCustomizationManager]
     * uses, which is also the one ThemeOverlayController observes.
     *
     * The Monet style is left untouched: ESTAILO only supplies surfaces, so selecting a UI style
     * must not silently replace the accent style the user picked.
     */
    override suspend fun applyUIStyle(option: UIStyleOption): Boolean =
        withContext(ioDispatcher) {
            runCatching {
                    val stored =
                        Settings.Secure.getString(
                            appContext.contentResolver,
                            ResourceConstants.THEME_SETTING,
                        )
                    val overlays =
                        if (TextUtils.isEmpty(stored)) JSONObject() else JSONObject(stored)
                    putOrRemove(
                        overlays,
                        ResourceConstants.OVERLAY_CATEGORY_UI_STYLE_ANDROID,
                        option.androidPackage,
                    )
                    putOrRemove(
                        overlays,
                        ResourceConstants.OVERLAY_CATEGORY_UI_STYLE_SETTINGS,
                        option.settingsPackage,
                    )
                    putOrRemove(
                        overlays,
                        ResourceConstants.OVERLAY_CATEGORY_UI_STYLE_SYSUI,
                        option.systemUiPackage,
                    )
                    Settings.Secure.putString(
                        appContext.contentResolver,
                        ResourceConstants.THEME_SETTING,
                        overlays.toString(),
                    )
                }
                .onFailure { Log.w(TAG, "Failed to apply UI style $option", it) }
                .getOrDefault(false)
        }

    private fun putOrRemove(json: JSONObject, key: String, value: String?) {
        if (value.isNullOrEmpty()) {
            json.remove(key)
        } else {
            json.put(key, value)
        }
    }

    companion object {
        private const val TAG = "ColorPickerRepositoryImpl"
    }
}
