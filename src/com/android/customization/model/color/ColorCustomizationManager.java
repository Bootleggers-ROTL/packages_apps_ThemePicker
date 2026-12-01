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
package com.android.customization.model.color;

import static android.stats.style.StyleEnums.COLOR_SOURCE_HOME_SCREEN_WALLPAPER;
import static android.stats.style.StyleEnums.COLOR_SOURCE_LOCK_SCREEN_WALLPAPER;
import static android.stats.style.StyleEnums.COLOR_SOURCE_PRESET_COLOR;
import static android.stats.style.StyleEnums.COLOR_SOURCE_UNSPECIFIED;

import static com.android.customization.model.ResourceConstants.OVERLAY_CATEGORY_COLOR;
import static com.android.customization.model.ResourceConstants.OVERLAY_CATEGORY_SYSTEM_PALETTE;
import static com.android.customization.model.color.ColorProviderUtil.COLOR_SOURCE_PRESET;
import static com.android.customization.model.ResourceConstants.PURE_COLOR_ACCENT_SOURCE_SETTING_KEY;
import static com.android.customization.model.ResourceConstants.PURE_COLOR_PRESET_ACCENT_KEY;
import static com.android.customization.model.ResourceConstants.PURE_COLOR_PRESET_PURE_KEY;
import static com.android.customization.model.ResourceConstants.PURE_COLOR_PRESET_TERTIARY_KEY;
import static com.android.customization.model.ResourceConstants.PURE_COLOR_PRESET_TERTIARY_PURE_KEY;
import static com.android.customization.model.ResourceConstants.PURE_COLOR_PURE_KEY;
import static com.android.customization.model.ResourceConstants.PURE_COLOR_TERTIARY_COLOR_KEY;
import static com.android.customization.model.ResourceConstants.PURE_COLOR_PRESET_TERTIARY_PURE_KEY;
import static com.android.customization.model.ResourceConstants.PURE_COLOR_PRESET_TONAL_GAIN_KEY;
import static com.android.customization.model.ResourceConstants.PURE_COLOR_PRESET_TONAL_DROP_KEY;
import static com.android.customization.model.ResourceConstants.PURE_COLOR_PRESET_TONAL_LIFT_KEY;
import static com.android.customization.model.ResourceConstants.PURE_COLOR_PRESET_TONAL_HUE_SHIFT_KEY;
import static com.android.customization.model.ResourceConstants.SHISHUFIED_COLORS_USER_COLOR_KEY;
import static com.android.customization.model.ResourceConstants.OVERLAY_CATEGORY_SHISHUFIED_COLORS;
import static com.android.customization.model.ResourceConstants.OVERLAY_CATEGORY_UI_STYLE_ANDROID;
import static com.android.customization.model.ResourceConstants.OVERLAY_CATEGORY_UI_STYLE_SETTINGS;
import static com.android.customization.model.ResourceConstants.OVERLAY_CATEGORY_UI_STYLE_SYSUI;
import static com.android.customization.model.color.ColorProviderUtil.OVERLAY_COLOR_BOTH;
import static com.android.customization.model.color.ColorProviderUtil.OVERLAY_COLOR_INDEX;
import static com.android.customization.model.color.ColorProviderUtil.OVERLAY_COLOR_SOURCE;
import static com.android.customization.model.color.ColorProviderUtil.OVERLAY_THEME_STYLE;

import android.app.WallpaperColors;
import android.content.ContentResolver;
import android.content.Context;
import android.content.theming.ThemeStyle;
import android.database.ContentObserver;
import android.graphics.Color;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import com.android.customization.model.CustomizationManager;
import com.android.customization.model.ResourceConstants;
import com.android.customization.model.color.ColorProviderUtil.ColorSource;
import com.android.customization.model.theme.OverlayManagerCompat;
import com.android.customization.module.logging.ThemesUserEventLogger;
import com.android.themepicker.R;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** The Color manager to manage Color bundle related operations. */
public class ColorCustomizationManager implements CustomizationManager<ColorOption> {

    private static final String TAG = "ColorCustomizationManager";

    private static final Set<String> COLOR_OVERLAY_SETTINGS = new HashSet<>();
    static {
        COLOR_OVERLAY_SETTINGS.add(OVERLAY_CATEGORY_SYSTEM_PALETTE);
        COLOR_OVERLAY_SETTINGS.add(OVERLAY_CATEGORY_COLOR);
        COLOR_OVERLAY_SETTINGS.add(OVERLAY_COLOR_SOURCE);
        COLOR_OVERLAY_SETTINGS.add(OVERLAY_THEME_STYLE);

        COLOR_OVERLAY_SETTINGS.add(OVERLAY_CATEGORY_SHISHUFIED_COLORS);
        COLOR_OVERLAY_SETTINGS.add(SHISHUFIED_COLORS_USER_COLOR_KEY);
        COLOR_OVERLAY_SETTINGS.add(PURE_COLOR_ACCENT_SOURCE_SETTING_KEY);
        COLOR_OVERLAY_SETTINGS.add(PURE_COLOR_PURE_KEY);
        COLOR_OVERLAY_SETTINGS.add(PURE_COLOR_PRESET_ACCENT_KEY);
        COLOR_OVERLAY_SETTINGS.add(PURE_COLOR_PRESET_PURE_KEY);
        COLOR_OVERLAY_SETTINGS.add(PURE_COLOR_PRESET_TERTIARY_KEY);
        COLOR_OVERLAY_SETTINGS.add(PURE_COLOR_PRESET_TERTIARY_PURE_KEY);
        COLOR_OVERLAY_SETTINGS.add(PURE_COLOR_TERTIARY_COLOR_KEY);
        COLOR_OVERLAY_SETTINGS.add(PURE_COLOR_PRESET_TONAL_GAIN_KEY);
        COLOR_OVERLAY_SETTINGS.add(PURE_COLOR_PRESET_TONAL_DROP_KEY);
        COLOR_OVERLAY_SETTINGS.add(PURE_COLOR_PRESET_TONAL_LIFT_KEY);
        COLOR_OVERLAY_SETTINGS.add(PURE_COLOR_PRESET_TONAL_HUE_SHIFT_KEY);
        COLOR_OVERLAY_SETTINGS.add(OVERLAY_CATEGORY_UI_STYLE_ANDROID);
        COLOR_OVERLAY_SETTINGS.add(OVERLAY_CATEGORY_UI_STYLE_SETTINGS);
        COLOR_OVERLAY_SETTINGS.add(OVERLAY_CATEGORY_UI_STYLE_SYSUI);
    }

    private static ColorCustomizationManager sColorCustomizationManager;

    private final ColorProvider mProvider;
    private final OverlayManagerCompat mOverlayManagerCompat;
    private final ExecutorService mExecutorService;
    private final ContentResolver mContentResolver;

    private Map<String, String> mCurrentOverlays;
    @ColorSource private String mCurrentSource;
    private String mCurrentStyle;
    private WallpaperColors mHomeWallpaperColors;
    private WallpaperColors mLockWallpaperColors;
    private SettingsChangedListener mListener;

    /** Returns the {@link ColorCustomizationManager} instance. */
    public static ColorCustomizationManager getInstance(Context context,
            OverlayManagerCompat overlayManagerCompat) {
        return getInstance(context, overlayManagerCompat, Executors.newSingleThreadExecutor());
    }

    /** Returns the {@link ColorCustomizationManager} instance. */
    @VisibleForTesting
    static ColorCustomizationManager getInstance(Context context,
            OverlayManagerCompat overlayManagerCompat, ExecutorService executorService) {
        if (sColorCustomizationManager == null) {
            Context appContext = context.getApplicationContext();
            sColorCustomizationManager = new ColorCustomizationManager(
                    new ColorProvider(appContext,
                            appContext.getString(R.string.themes_stub_package)),
                    appContext.getContentResolver(), overlayManagerCompat,
                    executorService);
        }
        return sColorCustomizationManager;
    }

    @VisibleForTesting
    ColorCustomizationManager(ColorProvider provider, ContentResolver contentResolver,
            OverlayManagerCompat overlayManagerCompat, ExecutorService executorService) {
        mProvider = provider;
        mContentResolver = contentResolver;
        mExecutorService = executorService;
        mListener = null;
        ContentObserver observer = new ContentObserver(/* handler= */ null) {
            @Override
            public void onChange(boolean selfChange, Uri uri) {
                super.onChange(selfChange, uri);
                // Resets current overlays when system's theme setting is changed.
                if (TextUtils.equals(uri.getLastPathSegment(), ResourceConstants.THEME_SETTING)) {
                    Log.i(TAG, "Resetting " + mCurrentOverlays + ", " + mCurrentStyle + ", "
                            + mCurrentSource + " to null");
                    mCurrentOverlays = null;
                    mCurrentStyle = null;
                    mCurrentSource = null;
                    if (mListener != null) {
                        mListener.onSettingsChanged();
                    }
                }
            }
        };
        mContentResolver.registerContentObserver(
                Settings.Secure.CONTENT_URI, /* notifyForDescendants= */ true, observer);
        mOverlayManagerCompat = overlayManagerCompat;
    }

    @Override
    public boolean isAvailable() {
        return mOverlayManagerCompat.isAvailable() && mProvider.isAvailable();
    }

    @Override
    public void apply(ColorOption theme, Callback callback) {
        applyOverlays(theme, null, callback);
    }

    /**
     * Applies a color option and, in the same secure-settings write, the ESTAILO overlay
     * categories in {@code uiStyleOverlays}. A null or empty value removes that category.
     *
     * <p>Writing both at once matters: two consecutive writes make ThemeOverlayController
     * reconfigure twice and can leave the previous ESTAILO overlay applied while the settings
     * observer catches up.
     */
    public void apply(ColorOption theme, @Nullable Map<String, String> uiStyleOverlays,
            Callback callback) {
        applyOverlays(theme, uiStyleOverlays, callback);
    }

    private void applyOverlays(ColorOption colorOption,
            @Nullable Map<String, String> uiStyleOverlays, Callback callback) {
        mExecutorService.submit(() -> {
            String currentStoredOverlays = getStoredOverlays();
            if (TextUtils.isEmpty(currentStoredOverlays)) {
                currentStoredOverlays = "{}";
            }
            JSONObject overlaysJson = null;
            try {
                overlaysJson = new JSONObject(currentStoredOverlays);
                JSONObject colorJson = colorOption.getJsonPackages(true);
                for (String setting : COLOR_OVERLAY_SETTINGS) {
                    // ESTAILO UI styles are an independent surface modifier. A color change must
                    // keep them, otherwise picking a color would silently remove the selected UI
                    // style. Only drop them when the color option itself provides a value for that
                    // category or when the caller updates it.
                    if (isUIStyleCategory(setting)
                            && !colorJson.has(setting)
                            && (uiStyleOverlays == null
                                    || !uiStyleOverlays.containsKey(setting))) {
                        continue;
                    }
                    overlaysJson.remove(setting);
                }
                for (Iterator<String> it = colorJson.keys(); it.hasNext(); ) {
                    String key = it.next();
                    overlaysJson.put(key, colorJson.get(key));
                }
                // ESTAILO packages travel in the same write as the color. Empty values remove
                // the category, which is how UIStyleOption.NONE clears the selected style.
                if (uiStyleOverlays != null) {
                    for (Map.Entry<String, String> entry : uiStyleOverlays.entrySet()) {
                        if (TextUtils.isEmpty(entry.getValue())) {
                            overlaysJson.remove(entry.getKey());
                        } else {
                            overlaysJson.put(entry.getKey(), entry.getValue());
                        }
                    }
                }
                overlaysJson.put(OVERLAY_COLOR_SOURCE, colorOption.getSource());
                overlaysJson.put(OVERLAY_COLOR_INDEX, String.valueOf(colorOption.getIndex()));
                overlaysJson.put(OVERLAY_THEME_STYLE,
                        String.valueOf(ThemeStyle.toString(colorOption.getStyle())));

                // OVERLAY_COLOR_BOTH is only for wallpaper color case, not preset.
                if (!COLOR_SOURCE_PRESET.equals(colorOption.getSource())) {
                    boolean isForBoth =
                            (mLockWallpaperColors == null || mLockWallpaperColors.equals(
                                    mHomeWallpaperColors));
                    overlaysJson.put(OVERLAY_COLOR_BOTH, isForBoth ? "1" : "0");
                } else {
                    overlaysJson.remove(OVERLAY_COLOR_BOTH);
                }
            } catch (JSONException e) {
                Log.w(TAG, "Failed to create theme overlay JSON", e);
            }

            Log.d(TAG, "Applying theme directly to secure settings: " + overlaysJson);
            boolean overlayIsNull = overlaysJson == null;
            boolean allApplied = !overlayIsNull && Settings.Secure.putString(
                    mContentResolver, ResourceConstants.THEME_SETTING, overlaysJson.toString());
            new Handler(Looper.getMainLooper()).post(() -> {
                if (allApplied) {
                    callback.onSuccess();
                } else {
                    if (overlayIsNull) {
                        Log.w(TAG, "Failed to apply theme to secure settings, overlay JSON is "
                                + "null");
                    } else {
                        Log.w(TAG, "Failed to apply theme to secure settings, putString failed");
                    }
                    callback.onError(null);
                }
            });
        });
    }

    private static boolean isUIStyleCategory(String setting) {
        return OVERLAY_CATEGORY_UI_STYLE_ANDROID.equals(setting)
                || OVERLAY_CATEGORY_UI_STYLE_SETTINGS.equals(setting)
                || OVERLAY_CATEGORY_UI_STYLE_SYSUI.equals(setting);
    }

    @Override
    public void fetchOptions(OptionsFetchedListener<ColorOption> callback, boolean reload) {
        mProvider.fetch(callback, reload, mHomeWallpaperColors);
    }

    /**
     * Sets the current wallpaper colors to extract seeds from
     */
    public void setWallpaperColors(WallpaperColors homeColors,
            @Nullable WallpaperColors lockColors) {
        mHomeWallpaperColors = homeColors;
        mLockWallpaperColors = lockColors;
    }

    /**
     * Gets current overlays mapping
     * @return the {@link Map} of overlays
     */
    public Map<String, String> getCurrentOverlays() {
        if (mCurrentOverlays == null) {
            parseSettings(getStoredOverlays());
        }
        return mCurrentOverlays;
    }

    /** */
    public int getCurrentColorSourceForLogging() {
        String colorSource = getCurrentColorSource();
        if (colorSource == null) {
            return COLOR_SOURCE_UNSPECIFIED;
        }
        return switch (colorSource) {
            case ColorProviderUtil.COLOR_SOURCE_PRESET -> COLOR_SOURCE_PRESET_COLOR;
            case ColorProviderUtil.COLOR_SOURCE_HOME -> COLOR_SOURCE_HOME_SCREEN_WALLPAPER;
            case ColorProviderUtil.COLOR_SOURCE_LOCK -> COLOR_SOURCE_LOCK_SCREEN_WALLPAPER;
            default -> COLOR_SOURCE_UNSPECIFIED;
        };
    }

    /** */
    public int getCurrentStyleForLogging() {
        String style = getCurrentStyle();
        return style != null ? style.hashCode() : 0;
    }

    /** */
    public int getCurrentSeedColorForLogging() {
        String seedColor = getCurrentOverlays().get(OVERLAY_CATEGORY_SYSTEM_PALETTE);
        if (seedColor == null || seedColor.isEmpty()) {
            return ThemesUserEventLogger.NULL_SEED_COLOR;
        }
        if (!seedColor.startsWith("#")) {
            seedColor = "#" + seedColor;
        }
        return Color.parseColor(seedColor);
    }

    /**
     * @return The source of the currently applied color. One of
     * {@link ColorProviderUtil#COLOR_SOURCE_HOME},{@link ColorProviderUtil#COLOR_SOURCE_LOCK}
     * or {@link ColorProviderUtil#COLOR_SOURCE_PRESET}.
     */
    @ColorSource
    public @Nullable String getCurrentColorSource() {
        if (mCurrentSource == null) {
            parseSettings(getStoredOverlays());
        }
        return mCurrentSource;
    }

    /**
     * @return The style of the currently applied color. One of enum values in
     * {@link ThemeStyle}.
     */
    public @Nullable String getCurrentStyle() {
        if (mCurrentStyle == null) {
            parseSettings(getStoredOverlays());
        }
        return mCurrentStyle;
    }

    public String getStoredOverlays() {
        return Settings.Secure.getString(mContentResolver, ResourceConstants.THEME_SETTING);
    }

    @VisibleForTesting
    void parseSettings(String serializedJson) {
        Map<String, String> allSettings = parseColorSettings(serializedJson);
        mCurrentSource = allSettings.remove(OVERLAY_COLOR_SOURCE);
        mCurrentStyle = allSettings.remove(OVERLAY_THEME_STYLE);
        mCurrentOverlays = allSettings;
    }

    private Map<String, String> parseColorSettings(String serializedJsonSettings) {
        Map<String, String> overlayPackages = new HashMap<>();
        if (serializedJsonSettings != null) {
            try {
                final JSONObject jsonPackages = new JSONObject(serializedJsonSettings);

                JSONArray names = jsonPackages.names();
                if (names != null) {
                    for (int i = 0; i < names.length(); i++) {
                        String category = names.getString(i);
                        if (COLOR_OVERLAY_SETTINGS.contains(category)) {
                            try {
                                overlayPackages.put(category, jsonPackages.getString(category));
                            } catch (JSONException e) {
                                Log.e(TAG, "parseColorOverlays: " + e.getLocalizedMessage(), e);
                            }
                        }
                    }
                }
            } catch (JSONException e) {
                Log.e(TAG, "parseColorOverlays: " + e.getLocalizedMessage(), e);
            }
        }
        return overlayPackages;
    }

    /**
     * Sets a listener that is called when ColorCustomizationManager is updated.
     */
    public void setListener(SettingsChangedListener listener) {
        mListener = listener;
    }

    public ColorProvider getProvider() {
        return mProvider;
    }

    /**
     * A listener for listening to when ColorCustomizationManager is updated.
     */
    public interface SettingsChangedListener {
        /** */
        void onSettingsChanged();
    }
}
