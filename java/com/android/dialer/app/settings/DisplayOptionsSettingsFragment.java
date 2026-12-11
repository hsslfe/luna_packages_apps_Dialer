/*
 * Copyright (C) 2015 The Android Open Source Project
 * Copyright (C) 2023 The LineageOS Project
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
 * limitations under the License
 */

package com.android.dialer.app.settings;

import android.content.SharedPreferences;
import android.os.Bundle;
import android.net.Uri;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.preference.SeekBarPreference;
import androidx.preference.SwitchPreferenceCompat;
import androidx.preference.Preference;
import androidx.preference.ListPreference;
import androidx.preference.MultiSelectListPreference;
import androidx.preference.PreferenceManager;

import com.android.dialer.R;
import com.android.dialer.expressive.CallerScreenStylePreferences;
import com.android.dialer.expressive.CallWallpaperStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public class DisplayOptionsSettingsFragment extends com.android.dialer.expressive.ExpressivePreferenceFragment
    implements Preference.OnPreferenceChangeListener {

  private SharedPreferences mPrefs;
  private ListPreference mCallerScreenStyle;
  private MultiSelectListPreference mHiddenNavItems;
  private WallpaperPreferences mAnswerWallpaper;
  private WallpaperPreferences mInCallWallpaper;

  // Each launcher is registered separately so the result stays associated with its screen.
  private final ActivityResultLauncher<String> answerWallpaperPicker =
      registerForActivityResult(new ActivityResultContracts.GetContent(),
          uri -> onWallpaperPicked(mAnswerWallpaper, uri));
  private final ActivityResultLauncher<String> inCallWallpaperPicker =
      registerForActivityResult(new ActivityResultContracts.GetContent(),
          uri -> onWallpaperPicked(mInCallWallpaper, uri));

  private void onWallpaperPicked(@Nullable WallpaperPreferences group, @Nullable Uri uri) {
    if (uri == null || group == null || group.importing) {
      return;
    }
    group.importing = true;
    group.updateVisibility(group.mode.getValue());
    CallWallpaperStore.importGallery(this, uri, group.answering, () -> {
      group.importing = false;
      if (isAdded()) {
        group.source.setValue(mPrefs.getString(group.prefix + "source", "0"));
        group.updateVisibility(group.mode.getValue());
      }
    });
  }

  private final class WallpaperPreferences {
    final boolean answering;
    final String prefix;
    final ListPreference mode;
    final ListPreference source;
    final SwitchPreferenceCompat defaultShading;
    final SeekBarPreference blur;
    final SeekBarPreference dim;
    final Preference reset;
    boolean importing;

    WallpaperPreferences(boolean answering, ActivityResultLauncher<String> picker) {
      this.answering = answering;
      prefix = answering ? "call_wallpaper_answer_" : "call_wallpaper_incall_";
      mode = findPreference(prefix + "mode");
      source = findPreference(prefix + "source");
      defaultShading = findPreference(prefix + "default_shading");
      blur = findPreference(prefix + "blur");
      dim = findPreference(prefix + "dim");
      reset = findPreference(prefix + "reset");
      mode.setSummaryProvider(ListPreference.SimpleSummaryProvider.getInstance());
      source.setSummaryProvider(ListPreference.SimpleSummaryProvider.getInstance());
      mode.setOnPreferenceChangeListener((preference, value) -> {
        updateVisibility((String) value);
        return true;
      });
      defaultShading.setOnPreferenceChangeListener((preference, value) -> {
        updateVisibility(mode.getValue(), (Boolean) value);
        return true;
      });
      source.setOnPreferenceChangeListener((preference, value) -> {
        if ("gallery".equals(value)) {
          if (!importing) {
            try {
              picker.launch("image/*");
            } catch (android.content.ActivityNotFoundException error) {
              Toast.makeText(requireContext(), R.string.call_wallpaper_import_failed,
                  Toast.LENGTH_LONG).show();
            }
          }
          return false;
        }
        return true;
      });
      reset.setOnPreferenceClickListener(preference -> {
        source.setValue("0");
        blur.setValue(0);
        dim.setValue(30);
        defaultShading.setChecked(false);
        updateVisibility(mode.getValue());
        return true;
      });
      updateVisibility(mode.getValue());
    }

    void updateVisibility(String value) {
      updateVisibility(value, defaultShading.isChecked());
    }

    void updateVisibility(String value, boolean useDefaultShading) {
      boolean custom = "custom".equals(value);
      for (Preference preference : new Preference[] {source, defaultShading, reset}) {
        preference.setVisible(custom);
        preference.setEnabled(!importing);
      }
      blur.setVisible(custom && !useDefaultShading);
      dim.setVisible(custom && !useDefaultShading);
      blur.setEnabled(!importing);
      dim.setEnabled(!importing);
      mode.setEnabled(!importing);
    }
  }

  @Override
  public void onCreatePreferences(@Nullable Bundle savedInstanceState, @Nullable String rootKey) {
    mPrefs = PreferenceManager.getDefaultSharedPreferences(requireContext());
    String callerStyle = CallerScreenStylePreferences.readAndMigrate(mPrefs);
    CallWallpaperStore.migratePreferences(mPrefs);
    addPreferencesFromResource(R.xml.display_options_settings);
    mAnswerWallpaper = new WallpaperPreferences(true, answerWallpaperPicker);
    mInCallWallpaper = new WallpaperPreferences(false, inCallWallpaperPicker);

    findPreference(getString(R.string.display_options_sort_list_by_key)).setVisible(
        getResources().getBoolean(R.bool.config_sort_order_user_changeable));
    findPreference(getString(R.string.display_options_view_names_as_key)).setVisible(
        getResources().getBoolean(R.bool.config_display_order_user_changeable));

    Preference callerPreference = findPreference(CallerScreenStylePreferences.KEY);
    if (callerPreference instanceof ListPreference) {
      mCallerScreenStyle = (ListPreference) callerPreference;
      mCallerScreenStyle.setValue(callerStyle);
      mCallerScreenStyle.setSummaryProvider(ListPreference.SimpleSummaryProvider.getInstance());
      mCallerScreenStyle.setOnPreferenceChangeListener(this);
    }

    Preference hiddenNavPref = findPreference("hidden_nav_items");
    if (hiddenNavPref instanceof MultiSelectListPreference) {
      mHiddenNavItems = (MultiSelectListPreference) hiddenNavPref;
      updateHiddenNavItemsSummary(mHiddenNavItems.getValues());
      mHiddenNavItems.setOnPreferenceChangeListener(this);
    }
  }

  private void updateHiddenNavItemsSummary(Set<String> values) {
    if (mHiddenNavItems == null) {
      return;
    }
    if (values == null || values.isEmpty()) {
      mHiddenNavItems.setSummary(R.string.hidden_nav_items_summary);
      return;
    }
    List<String> labels = new ArrayList<>();
    CharSequence[] entries = mHiddenNavItems.getEntries();
    CharSequence[] entryValues = mHiddenNavItems.getEntryValues();
    if (entries != null && entryValues != null) {
      for (int i = 0; i < entryValues.length; i++) {
        if (values.contains(entryValues[i].toString())) {
          labels.add(entries[i].toString());
        }
      }
    }
    if (labels.isEmpty()) {
      mHiddenNavItems.setSummary(R.string.hidden_nav_items_summary);
    } else {
      mHiddenNavItems.setSummary(String.join(", ", labels));
    }
  }

  @Override
  public boolean onPreferenceChange(Preference preference, Object objValue) {
    if (preference == mCallerScreenStyle && objValue instanceof String) {
      return mCallerScreenStyle.findIndexOfValue((String) objValue) >= 0;
    }
    if (preference == mHiddenNavItems && objValue instanceof Set) {
      @SuppressWarnings("unchecked")
      Set<String> selected = (Set<String>) objValue;
      if (selected.size() > 2) {
        Toast.makeText(requireContext(), R.string.hidden_nav_items_max_limit_toast, Toast.LENGTH_SHORT).show();
        return false;
      }
      updateHiddenNavItemsSummary(selected);
      return true;
    }
    return false;
  }
}
