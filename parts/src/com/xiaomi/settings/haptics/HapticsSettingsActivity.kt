/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.xiaomi.settings.haptics

import android.os.Bundle
import com.android.settingslib.collapsingtoolbar.CollapsingToolbarBaseActivity
import com.android.settingslib.collapsingtoolbar.R as ToolbarR
import com.xiaomi.settings.R

class HapticsSettingsActivity : CollapsingToolbarBaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setTitle(R.string.haptics_settings_title)
        if (supportFragmentManager.findFragmentById(ToolbarR.id.content_frame) == null) {
            supportFragmentManager
                .beginTransaction()
                .add(ToolbarR.id.content_frame, HapticsSettingsFragment(), TAG)
                .commit()
        }
    }

    companion object {
        private const val TAG = "haptics"
    }
}
