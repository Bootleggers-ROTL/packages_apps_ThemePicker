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
package com.android.customization.picker.color.ui.viewmodel

import android.content.Context
import android.content.theming.ThemeStyle
import android.util.Log
import com.android.customization.model.color.ColorOption
import com.android.customization.model.color.ColorOptionImpl
import com.android.customization.model.color.ColorProviderUtil.hueToColorOption
import com.android.customization.module.logging.ThemesUserEventLogger
import com.android.customization.picker.color.domain.interactor.ColorPickerInteractor
import com.android.customization.picker.color.shared.model.ColorType
import com.android.customization.picker.color.shared.model.UIStyleOption
import com.android.themepicker.R
import com.android.wallpaper.config.BaseFlags
import com.android.wallpaper.picker.common.icon.ui.viewmodel.Icon
import com.android.wallpaper.picker.common.text.ui.viewmodel.Text
import com.android.wallpaper.picker.customization.ui.viewmodel.ColorUpdateViewModel
import com.android.wallpaper.picker.customization.ui.viewmodel.FloatingToolbarTabViewModel
import com.android.wallpaper.picker.option.ui.viewmodel.OptionItemViewModel2
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.android.scopes.ViewModelScoped
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** Models UI state for a color picker experience. */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class ColorPickerViewModel
@AssistedInject
constructor(
    @ApplicationContext context: Context,
    private val colorUpdateViewModel: ColorUpdateViewModel,
    private val interactor: ColorPickerInteractor,
    private val logger: ThemesUserEventLogger,
    baseFlags: BaseFlags,
    @Assisted private val viewModelScope: CoroutineScope,
) {
    val selectedColorOption = interactor.selectedColorOption

    // The overriding color on the color picker landing screen
    private val _overridingColorOption = MutableStateFlow<ColorOption?>(null)
    // The overriding color on the color picker landing screen
    val overridingColorOption = _overridingColorOption.asStateFlow()
    // The color being previewed on the color picker landing screen
    val previewingColorOption =
        combine(overridingColorOption, selectedColorOption) { overriding, selected ->
                overriding ?: selected
            }
            .distinctUntilChanged()

    // Used in updated variant & freeform picker
    val previewingColorOptionKey = previewingColorOption.map { it?.getKey() }

    /**
     * Returns a key to uniquely identify the color option for equivalence. This function only
     * compares source and seed color, and is meant to be used in the color seed & variant picker.
     */
    private fun ColorOption.getKey(): String {
        return "${this.source}::${this.seedColor}"
    }

    // Screen, used in updated variant & freeform picker
    enum class Screen {
        LANDING,
        VARIANT_PICKER,
        FREEFORM_PICKER,
    }

    private val _currentScreen = MutableStateFlow(Screen.LANDING)
    val currentScreen = _currentScreen.asStateFlow()

    fun setScreen(screen: Screen) {
        _currentScreen.value = screen
    }

    // Slider values, used in freeform picker
    private val selectedHue = interactor.freeformColorHue
    private val overrideHue = MutableStateFlow<Float?>(null)
    val hueSliderPosition =
        combine(selectedHue, overrideHue) { selected, override ->
            override ?: selected ?: HUE_INIT_VALUE
        }
    // The freeform color selected but not yet confirmed by user
    private val tempFreeformColorOption = hueSliderPosition.map { hue -> hueToColorOption(hue) }
    // The overriding color across screens, including the freeform color screen
    val tempOverridingColorOption =
        currentScreen.flatMapLatest {
            when (it) {
                Screen.FREEFORM_PICKER -> tempFreeformColorOption
                else -> _overridingColorOption
            }
        }
    // The color being previewed across screens, including the freeform color screen
    val tempPreviewingColorOption =
        combine(tempOverridingColorOption, selectedColorOption) { overriding, selected ->
                overriding ?: selected
            }
            .distinctUntilChanged()

    fun updateHue(hue: Float) {
        overrideHue.value = hue
    }

    fun cancelFreeformColor() {
        overrideHue.value = null
    }

    fun confirmFreeformColor() {
        val hue = overrideHue.value ?: if (selectedHue.value == null) HUE_INIT_VALUE else null
        hue?.let {
            interactor.saveFreeformColor(it)
            _overridingColorOption.value = hueToColorOption(it)
        }
    }

    // Style options, used in variant picker
    val styleOptions = interactor.styleList
    val selectedStyle = interactor.selectedStyle.distinctUntilChanged()

    // UI style (ESTAILO) options, used in the landing sheet. ESTAILO only replaces surfaces; it
    // is not part of [styleOptions] because it is not a Monet style.
    val uiStyleOptions = interactor.uiStyleOptions
    private val selectedUIStyle: StateFlow<UIStyleOption> =
        interactor.selectedUIStyle
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.Eagerly, UIStyleOption.NONE)
    private val _overridingUIStyle = MutableStateFlow<UIStyleOption?>(null)
    // UI style selected but not yet confirmed by user. UIStyleOption.NONE means "remove it".
    val previewingUIStyle =
        combine(selectedUIStyle, _overridingUIStyle) { selected, overriding ->
                overriding ?: selected
            }
            .distinctUntilChanged()

    init {
        // The settings observer behind [selectedUIStyle] is asynchronous. Keep the optimistic
        // selection alive until the stored value matches it, then fall back to the stored one so
        // the chip does not briefly revert to the previous UI style.
        viewModelScope.launch {
            combine(selectedUIStyle, _overridingUIStyle) { selected, overriding ->
                    selected to overriding
                }
                .collect { (selected, overriding) ->
                    if (overriding != null && overriding == selected) {
                        _overridingUIStyle.compareAndSet(overriding, null)
                    }
                }
        }
    }

    fun onUIStyleOptionClick(option: UIStyleOption) {
        _overridingUIStyle.value = option
    }

    /**
     * Recomputes the UI style selection when the apply button is pressed. The listener is built
     * from an older state emission, so using the captured style could apply the previous one.
     */
    private fun currentUIStyleSelection(): Pair<UIStyleOption, Boolean> {
        val selected = selectedUIStyle.value
        val previewing = _overridingUIStyle.value ?: selected
        return previewing to (previewing != selected)
    }

    private val _overridingStyle = MutableStateFlow<Int?>(null)
    // Style selected but not yet confirmed by user, this is reset to null if the user cancels
    private val _tempOverridingStyle = MutableStateFlow<Int?>(null)
    val overridingStyle =
        combine(_overridingStyle, _tempOverridingStyle) { saved, temp -> temp ?: saved }
            .distinctUntilChanged()
    val previewingStyle =
        combine(selectedStyle, overridingStyle, selectedColorOption, overridingColorOption) {
                selectedStyle,
                overridingStyle,
                selectedColor,
                overridingColor ->
                getPreviewingStyle(selectedStyle, overridingStyle, selectedColor, overridingColor)
            }
            .distinctUntilChanged()

    @ThemeStyle.Type
    fun getPreviewingStyle(
        @ThemeStyle.Type selectedStyle: Int?,
        @ThemeStyle.Type overridingStyle: Int?,
        selectedColorOption: ColorOption?,
        overridingColorOption: ColorOption?,
    ): Int? {
        // User selection takes precedence
        return overridingStyle
            // Otherwise, if the there is a different color option selected, use its style
            ?: if (
                overridingColorOption != null &&
                    !overridingColorOption.isEquivalent(selectedColorOption)
            ) {
                overridingColorOption.style
            } else {
                // Otherwise, use the system selected style
                selectedStyle
            }
    }

    fun onStyleOptionClick(@ThemeStyle.Type style: Int) {
        _tempOverridingStyle.value = style
    }

    fun confirmStyleOptionSelection() {
        _tempOverridingStyle.value?.let { _overridingStyle.value = it }
        _tempOverridingStyle.value = null
    }

    fun cancelStyleOptionSelection() {
        _tempOverridingStyle.value = null
    }

    fun resetStyleOptionSelection() {
        _overridingStyle.value = null
        _tempOverridingStyle.value = null
    }

    val colorSeedOptions =
        interactor.colorOptions.map { colorOptions ->
            colorOptions.map { colorTypeToOptions ->
                colorTypeToOptions.first to
                    colorTypeToOptions.second.mapIndexed { index, colorOption ->
                        colorOption as ColorOptionImpl
                        ColorOptionViewModel(
                            icon = ColorOptionIconViewModel.fromColorOption(colorOption),
                            key = colorOption.getKey(),
                            onClick = {
                                viewModelScope.launch {
                                    _overridingColorOption.value = colorOption
                                    // Reset overriding style when a new option
                                    // is selected.
                                    resetStyleOptionSelection()
                                }
                            },
                            text =
                                Text.Loaded(colorOption.getContentDescription(context).toString()),
                            enableDrillDown = styleOptions.contains(colorOption.style),
                        )
                    }
            }
        }

    private val _overridingColorOptionIndex = MutableStateFlow<Int>(0)
    val overridingColorOptionIndex = _overridingColorOptionIndex.asStateFlow()

    private val selectedColorTypeTabId = MutableStateFlow<ColorType?>(null)

    /** View-models for each color tab. */
    val colorTypeTabs: Flow<List<FloatingToolbarTabViewModel>> =
        combine(interactor.colorOptions, selectedColorTypeTabId) {
            colorOptions,
            selectedColorTypeIdOrNull ->
            colorOptions.mapIndexedNotNull { index, colorTypeToOptions ->
                val colorType = colorTypeToOptions.first
                if (colorType != ColorType.WALLPAPER_COLOR && colorType != ColorType.PRESET_COLOR) {
                    return@mapIndexedNotNull null
                }
                val isSelected =
                    (selectedColorTypeIdOrNull == null && index == 0) ||
                        selectedColorTypeIdOrNull == colorType

                val name =
                    when (colorType) {
                        ColorType.WALLPAPER_COLOR ->
                            context.resources.getString(R.string.wallpaper_color_tab)
                        ColorType.PRESET_COLOR ->
                            context.resources.getString(R.string.preset_color_tab_2)
                        else -> ""
                    }

                FloatingToolbarTabViewModel(
                    Icon.Resource(
                        res =
                            when (colorType) {
                                ColorType.WALLPAPER_COLOR ->
                                    com.android.wallpaper.R.drawable.ic_baseline_wallpaper_24
                                ColorType.PRESET_COLOR -> R.drawable.ic_colors
                                else -> 0
                            },
                        contentDescription = Text.Loaded(name),
                    ),
                    name,
                    isSelected,
                ) {
                    if (!isSelected) {
                        this.selectedColorTypeTabId.value = colorType
                    }
                }
            }
        }

    /** View-models for each color tab subheader */
    val colorTypeTabSubheader: Flow<String> =
        selectedColorTypeTabId.mapNotNull { selectedColorTypeIdOrNull ->
            when (selectedColorTypeIdOrNull ?: ColorType.WALLPAPER_COLOR) {
                ColorType.WALLPAPER_COLOR ->
                    context.resources.getString(R.string.wallpaper_color_subheader)
                ColorType.PRESET_COLOR ->
                    context.resources.getString(R.string.preset_color_subheader)
                else -> null
            }
        }

    /** The list of all color options mapped by their color type */
    private val allColorOptions:
        Flow<List<Pair<ColorType, List<OptionItemViewModel2<ColorOptionIconViewModel>>>>> =
        interactor.colorOptions.map { colorOptions ->
            colorOptions.map { colorOptionEntry ->
                colorOptionEntry.first to
                    colorOptionEntry.second.mapIndexed { index, colorOption ->
                        colorOption as ColorOptionImpl
                        val isSelectedFlow: StateFlow<Boolean> =
                            combine(overridingColorOption, selectedColorOption) {
                                    overriding,
                                    selected ->
                                    overriding?.isEquivalent(colorOption)
                                        ?: selected?.isEquivalent(colorOption)
                                        ?: false
                                }
                                .stateIn(viewModelScope)
                        val key =
                            "${colorOption.type}::${colorOption.style}::${colorOption.serializedPackages}"
                        OptionItemViewModel2<ColorOptionIconViewModel>(
                            key = MutableStateFlow(key) as StateFlow<String>,
                            payload = ColorOptionIconViewModel.fromColorOption(colorOption),
                            text =
                                Text.Loaded(colorOption.getContentDescription(context).toString()),
                            isTextUserVisible = false,
                            isSelected = isSelectedFlow,
                            onClicked =
                                isSelectedFlow.map { isSelected ->
                                    if (isSelected) {
                                        null
                                    } else {
                                        {
                                            viewModelScope.launch {
                                                _overridingColorOption.value = colorOption
                                                _overridingColorOptionIndex.value = index
                                            }
                                        }
                                    }
                                },
                        )
                    }
            }
        }
    /**
     * A UI style preview plus whether it still has to be written. Keeping both in one flow lets
     * [onApply] combine it with the four color/style flows.
     */
    private data class UIStylePreview(val option: UIStyleOption, val needsUpdate: Boolean)

    private val uiStylePreview: Flow<UIStylePreview> =
        combine(selectedUIStyle, previewingUIStyle) { selected, previewing ->
                UIStylePreview(previewing, previewing != selected)
            }
            .distinctUntilChanged()

    /**
     * This function suspends until onApplyComplete is called to accommodate for configuration
     * change updates, which are applied with a latency.
     */
    val onApply: Flow<(suspend () -> Unit)?> =
        if (baseFlags.isColorPickerUpdateEnabled()) {
            combine(
                selectedColorOption,
                overridingColorOption,
                selectedStyle,
                overridingStyle,
                uiStylePreview,
            ) { selectedColor, overridingColor, selectedStyle, overridingStyle, uiStyle ->
                val colorNeedsUpdate =
                    overridingColor != null && !overridingColor.isEquivalent(selectedColor)
                val styleNeedsUpdate = overridingStyle != null && overridingStyle != selectedStyle
                val colorOption = overridingColor ?: selectedColor
                val uiStyleApplies = !uiStyle.option.isNone
                // ESTAILO only supplies surfaces. The accent keeps coming from the selected
                // Monet style (BOALS or any other variant).
                val style =
                    overridingStyle ?: colorOption?.style ?: ThemeStyle.TONAL_SPOT
                if (
                    (colorOption == null && !uiStyle.needsUpdate) ||
                        (!colorNeedsUpdate && !styleNeedsUpdate && !uiStyle.needsUpdate)
                ) {
                    null
                } else {
                    val applyColor = colorOption != null && (colorNeedsUpdate || styleNeedsUpdate)
                    {
                        applyAndWaitForColorUpdate(
                            apply = {
                                val (liveUIStyle, liveUIStyleNeedsUpdate) =
                                    currentUIStyleSelection()
                                val liveColorOption =
                                    overridingColorOption.value ?: selectedColor
                                val liveStyle =
                                    _overridingStyle.value
                                        ?: liveColorOption?.style
                                        ?: ThemeStyle.TONAL_SPOT
                                val liveUIStyleApplies = !liveUIStyle.isNone
                                val liveColorOrStyleChanged =
                                    colorNeedsUpdate || styleNeedsUpdate
                                when {
                                    liveColorOption != null &&
                                        liveColorOrStyleChanged &&
                                        (liveUIStyleNeedsUpdate || liveUIStyleApplies) ->
                                        interactor.apply(liveColorOption, liveStyle, liveUIStyle)
                                    liveUIStyleNeedsUpdate -> interactor.applyUIStyle(liveUIStyle)
                                    applyColor && liveColorOption != null ->
                                        interactor.apply(liveColorOption, liveStyle)
                                    else -> true
                                }
                            },
                            onSuccess = {
                                if (applyColor && colorOption != null) {
                                    logger.logThemeColorApplied(
                                        colorOption.sourceForLogging,
                                        // TODO(b/473022455): centralize logging in
                                        //  ThemesUserEventLogger
                                        ThemeStyle.toString(style).hashCode(),
                                        colorOption.seedColor,
                                    )
                                }
                            },
                            waitForColorUpdate = applyColor,
                        )
                    }
                }
            }
        } else {
            combine(overridingColorOption, selectedColorOption, uiStylePreview) {
                previewing,
                selected,
                uiStyle ->
                val colorNeedsUpdate = previewing != null && !previewing.isEquivalent(selected)
                val uiStyleApplies = !uiStyle.option.isNone
                // ESTAILO only supplies surfaces; the accent follows the Monet style.
                val style = previewing?.style ?: ThemeStyle.TONAL_SPOT
                if (!colorNeedsUpdate && !uiStyle.needsUpdate) {
                    null
                } else {
                    val applyColor = colorNeedsUpdate
                    {
                        applyAndWaitForColorUpdate(
                            apply = {
                                val (liveUIStyle, liveUIStyleNeedsUpdate) =
                                    currentUIStyleSelection()
                                val liveColorOption =
                                    overridingColorOption.value ?: selected
                                val liveStyle = liveColorOption?.style ?: ThemeStyle.TONAL_SPOT
                                val liveUIStyleApplies = !liveUIStyle.isNone
                                when {
                                    liveColorOption != null &&
                                        colorNeedsUpdate &&
                                        (liveUIStyleNeedsUpdate || liveUIStyleApplies) ->
                                        interactor.apply(liveColorOption, liveStyle, liveUIStyle)
                                    liveUIStyleNeedsUpdate -> interactor.applyUIStyle(liveUIStyle)
                                    applyColor && liveColorOption != null ->
                                        interactor.apply(liveColorOption, liveStyle)
                                    else -> true
                                }
                            },
                            onSuccess = {
                                if (applyColor && previewing != null) {
                                    logger.logThemeColorApplied(
                                        previewing.sourceForLogging,
                                        ThemeStyle.toString(style).hashCode(),
                                        previewing.seedColor,
                                    )
                                }
                            },
                            // An ESTAILO-only change does not update Material palette tokens.
                            waitForColorUpdate = applyColor && previewing != null,
                        )
                    }
                }
            }
        }

    private suspend fun applyAndWaitForColorUpdate(
        apply: suspend () -> Boolean,
        onSuccess: () -> Unit,
        waitForColorUpdate: Boolean = true,
    ) {
        return coroutineScope {
            if (!waitForColorUpdate) {
                if (apply()) {
                    onSuccess()
                }
                return@coroutineScope
            }
            val waitForColorUpdateJob = launch {
                // Suspend until first color update, or time out after 3 seconds
                try {
                    withTimeout(COLOR_UPDATE_TIMEOUT_MILLIS) {
                        colorUpdateViewModel.systemColorsUpdatedNoReplay.take(1).collect {
                            return@collect
                        }
                    }
                } catch (e: TimeoutCancellationException) {
                    Log.w(TAG, "Timed out waiting for color update", e)
                }
            }
            val success = apply()
            if (success) {
                onSuccess()
                waitForColorUpdateJob.join()
            } else {
                waitForColorUpdateJob.cancel()
            }
        }
    }

    fun resetPreview() {
        _overridingColorOption.value = null
        _overridingStyle.value = null
        _tempOverridingStyle.value = null
        _overridingUIStyle.value = null
    }

    /** The list of all available color options for the selected Color Type. */
    val colorOptions: Flow<List<OptionItemViewModel2<ColorOptionIconViewModel>>> =
        combine(allColorOptions, selectedColorTypeTabId) {
            allColorOptions:
                List<Pair<ColorType, List<OptionItemViewModel2<ColorOptionIconViewModel>>>>,
            selectedColorTypeIdOrNull ->
            val selectedColorTypeId = selectedColorTypeIdOrNull ?: ColorType.WALLPAPER_COLOR
            allColorOptions.find { it.first == selectedColorTypeId }?.second ?: emptyList()
        }

    @ViewModelScoped
    @AssistedFactory
    interface Factory {
        fun create(viewModelScope: CoroutineScope): ColorPickerViewModel
    }

    companion object {
        const val TAG = "ColorPickerViewModel"
        const val COLOR_UPDATE_TIMEOUT_MILLIS = 3000L
        const val HUE_INIT_VALUE = 180f
    }
}
