/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.xiaomi.settings.haptics

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.LayoutInflater
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.ArrayRes
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.LabelFormatter
import com.google.android.material.slider.Slider
import com.xiaomi.settings.R
import java.util.concurrent.Executors
import vendor.xiaomi.hardware.vibratortuner.VibratorConfig

/** Interactive Material 3 calibration studio for vibratorfeature-wrapper tuning. */
class HapticsSettingsFragment : Fragment() {

    private data class CategorySpec(
        @StringRes val tabLabelRes: Int,
        @StringRes val titleRes: Int,
        @StringRes val descRes: Int,
        val strengthKey: String,
        val readStrength: (VibratorConfig) -> Int,
        val effectKey: String? = null,
        val defaultEffectId: Int = 0,
        val readEffectId: ((VibratorConfig) -> Int)? = null,
        val previewPrimitive: Int = VibrationEffect.Composition.PRIMITIVE_CLICK,
        val previewScale: Float = 1.0f,
        val previewOneShotMs: Long = 0L,
        @ArrayRes val entriesRes: Int = 0,
        @ArrayRes val valuesRes: Int = 0,
        @DrawableRes val illustrationRes: Int = 0,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private val settingsObserver =
        object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                refreshUi()
            }
        }

    private var vibrator: Vibrator? = null
    private var supported = false
    private var updatingUi = false
    private var selectedCategoryIndex = 0
    private var pendingExportProfile: VibratorTunerWrapper.SavedCustomProfile? = null

    private lateinit var unavailableBanner: TextView
    private lateinit var profileCards: List<Triple<View, Pair<TextView, TextView>, Int>>
    private lateinit var customProfileRow: View
    private lateinit var customProfileTitle: TextView
    private lateinit var customProfileSub: TextView
    private lateinit var savedProfileBadge: TextView

    private lateinit var responseCard: View
    private lateinit var curveButtons: List<Pair<TextView, Int>>
    private lateinit var curveSummaryText: TextView
    private lateinit var minFloorLayout: View
    private lateinit var floorValueText: TextView
    private lateinit var minFloorSlider: Slider

    private lateinit var customStudioCard: View
    private lateinit var categoryTabsContainer: LinearLayout
    private lateinit var categoryTabViews: List<TextView>
    private lateinit var inspectorTitle: TextView
    private lateinit var inspectorStrengthBadge: TextView
    private lateinit var inspectorDesc: TextView
    private lateinit var categoryStrengthSlider: Slider
    private lateinit var waveformPanel: View
    private lateinit var inspectorIllustration: ImageView
    private lateinit var waveformPickRow: View
    private lateinit var inspectorWaveformName: TextView
    private lateinit var timedPanel: View
    private lateinit var shapeShortRow: View
    private lateinit var shapeShortSwitch: MaterialSwitch
    private lateinit var biasValueText: TextView
    private lateinit var scaleBiasSlider: Slider

    private lateinit var auditionCard: View
    private lateinit var textureSlider: Slider
    private lateinit var hardwareInfoText: TextView

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_haptics_settings, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext()
        vibrator = ctx.getSystemService(VibratorManager::class.java)?.defaultVibrator
        supported = VibratorTunerWrapper.isSupported(ctx)

        bindViews(view)
        buildCategoryTabs(ctx)
        setupListeners()
        applySupportState()
        refreshUi()
    }

    override fun onResume() {
        super.onResume()
        val cr = requireContext().contentResolver
        for (key in VibratorTunerWrapper.ALL_SECURE_KEYS) {
            cr.registerContentObserver(
                Settings.Secure.getUriFor(key),
                false,
                settingsObserver,
                UserHandle.USER_ALL,
            )
        }
        refreshUi()
        loadHardwareTelemetry()
    }

    override fun onPause() {
        runCatching { requireContext().contentResolver.unregisterContentObserver(settingsObserver) }
        super.onPause()
    }

    override fun onDestroy() {
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun bindViews(root: View) {
        unavailableBanner = root.findViewById(R.id.haptics_unavailable_banner)
        profileCards =
            listOf(
                Triple(
                    root.findViewById(R.id.card_profile_stock),
                    root.findViewById<TextView>(R.id.title_profile_stock) to
                        root.findViewById(R.id.sub_profile_stock),
                    VibratorConfig.PROFILE_STOCK,
                ),
                Triple(
                    root.findViewById(R.id.card_profile_balanced),
                    root.findViewById<TextView>(R.id.title_profile_balanced) to
                        root.findViewById(R.id.sub_profile_balanced),
                    VibratorConfig.PROFILE_BALANCED,
                ),
                Triple(
                    root.findViewById(R.id.card_profile_crisp),
                    root.findViewById<TextView>(R.id.title_profile_crisp) to
                        root.findViewById(R.id.sub_profile_crisp),
                    VibratorConfig.PROFILE_CRISP_TIGHT,
                ),
                Triple(
                    root.findViewById(R.id.card_profile_thin),
                    root.findViewById<TextView>(R.id.title_profile_thin) to
                        root.findViewById(R.id.sub_profile_thin),
                    VibratorConfig.PROFILE_THIN_LIGHT,
                ),
            )
        customProfileRow = root.findViewById(R.id.card_profile_custom)
        customProfileTitle = root.findViewById(R.id.title_profile_custom)
        customProfileSub = root.findViewById(R.id.sub_profile_custom)
        savedProfileBadge = root.findViewById(R.id.badge_saved_profile)

        responseCard = root.findViewById(R.id.card_response)
        curveButtons =
            listOf(
                root.findViewById<TextView>(R.id.btn_curve_cap) to VibratorConfig.CURVE_CAP,
                root.findViewById<TextView>(R.id.btn_curve_dynamic) to VibratorConfig.CURVE_DYNAMIC,
                root.findViewById<TextView>(R.id.btn_curve_linear) to VibratorConfig.CURVE_LINEAR,
            )
        curveSummaryText = root.findViewById(R.id.text_curve_summary)
        minFloorLayout = root.findViewById(R.id.layout_min_floor)
        floorValueText = root.findViewById(R.id.text_floor_value)
        minFloorSlider = root.findViewById(R.id.slider_min_floor)

        customStudioCard = root.findViewById(R.id.card_custom_studio)
        categoryTabsContainer = root.findViewById(R.id.category_tabs_container)
        inspectorTitle = root.findViewById(R.id.inspector_title)
        inspectorStrengthBadge = root.findViewById(R.id.inspector_strength_badge)
        inspectorDesc = root.findViewById(R.id.inspector_desc)
        categoryStrengthSlider = root.findViewById(R.id.slider_category_strength)
        waveformPanel = root.findViewById(R.id.inspector_waveform_panel)
        inspectorIllustration = root.findViewById(R.id.inspector_illustration)
        waveformPickRow = root.findViewById(R.id.row_pick_waveform)
        inspectorWaveformName = root.findViewById(R.id.inspector_waveform_name)
        timedPanel = root.findViewById(R.id.inspector_timed_panel)
        shapeShortRow = root.findViewById(R.id.row_shape_short_pulses)
        shapeShortSwitch = root.findViewById(R.id.switch_shape_short)
        biasValueText = root.findViewById(R.id.text_bias_value)
        scaleBiasSlider = root.findViewById(R.id.slider_scale_bias)

        auditionCard = root.findViewById(R.id.card_audition)
        textureSlider = root.findViewById(R.id.slider_test_texture)
        hardwareInfoText = root.findViewById(R.id.text_hardware_info)
    }

    private fun buildCategoryTabs(ctx: Context) {
        val density = resources.displayMetrics.density
        val padH = (12 * density).toInt()
        val padV = (7 * density).toInt()
        val gapEnd = (8 * density).toInt()

        categoryTabsContainer.removeAllViews()
        categoryTabViews =
            CATEGORIES.mapIndexed { index, _ ->
                TextView(ctx).apply {
                    isClickable = true
                    isFocusable = true
                    setPadding(padH, padV, padH, padV)
                    setTextAppearance(R.style.TextAppearance_SettingsLib_LabelMedium)
                    layoutParams =
                        LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            )
                            .apply { if (index + 1 < CATEGORIES.size) marginEnd = gapEnd }
                    setOnClickListener {
                        if (selectedCategoryIndex != index) {
                            selectedCategoryIndex = index
                            refreshUi()
                            playTestPattern(TestPattern.TICK)
                        }
                    }
                    categoryTabsContainer.addView(this)
                }
            }
    }

    private fun setupListeners() {
        val root = requireView()

        for ((card, _, profileId) in profileCards) {
            card.setOnClickListener { selectProfile(profileId) }
        }
        customProfileRow.setOnClickListener { selectProfile(VibratorConfig.PROFILE_CUSTOM) }

        for ((btn, curveId) in curveButtons) {
            btn.setOnClickListener {
                putSecureInt(VibratorTunerWrapper.SECURE_KEY_GAIN_CURVE, curveId)
                pushCurrentConfigToHal()
                refreshUi()
                mainHandler.postDelayed({ playTestPattern(TestPattern.KEY_TAP) }, 50L)
            }
        }

        minFloorSlider.apply {
            valueFrom = VibratorConfig.STRENGTH_MIN.toFloat()
            valueTo = 45f
            stepSize = 1f
            setLabelFormatter(LabelFormatter { v -> "${v.toInt()}%" })
            addOnChangeListener { _, value, fromUser ->
                if (!updatingUi && fromUser) floorValueText.text = "${value.toInt()}%"
            }
            addOnSliderTouchListener(
                object : Slider.OnSliderTouchListener {
                    override fun onStartTrackingTouch(slider: Slider) {}

                    override fun onStopTrackingTouch(slider: Slider) {
                        val floor = VibratorTunerWrapper.normalizeFloorPct(slider.value.toInt())
                        putSecureInt(VibratorTunerWrapper.SECURE_KEY_MIN_GAIN_FLOOR, floor)
                        pushCurrentConfigToHal()
                        mainHandler.postDelayed({ playTestPattern(TestPattern.KEY_TAP) }, 50L)
                    }
                }
            )
        }

        root.findViewById<View>(R.id.btn_from_preset).setOnClickListener { showLoadPresetDialog() }
        root.findViewById<View>(R.id.btn_profiles).setOnClickListener { showSavedProfilesMenu(it) }
        root.findViewById<View>(R.id.btn_reset_custom).setOnClickListener { resetCalibration() }

        categoryStrengthSlider.apply {
            valueFrom = SLIDER_OFF_TICK.toFloat()
            valueTo = VibratorConfig.STRENGTH_STRONG.toFloat()
            stepSize = 1f
            setLabelFormatter(LabelFormatter { v -> strengthShortLabel(v.toInt()) })
            addOnChangeListener { _, value, fromUser ->
                if (!updatingUi && fromUser) {
                    val gainPct = sliderTickToGainPct(value.toInt())
                    inspectorStrengthBadge.text = strengthShortLabelFromPct(gainPct)
                    val spec = CATEGORIES[selectedCategoryIndex]
                    categoryTabViews[selectedCategoryIndex].text =
                        "${getString(spec.tabLabelRes)} · ${strengthShortLabelFromPct(gainPct)}"
                }
            }
            addOnSliderTouchListener(
                object : Slider.OnSliderTouchListener {
                    override fun onStartTrackingTouch(slider: Slider) {}

                    override fun onStopTrackingTouch(slider: Slider) {
                        val spec = CATEGORIES[selectedCategoryIndex]
                        val gainPct = sliderTickToGainPct(slider.value.toInt())
                        putSecureInt(spec.strengthKey, gainPct)
                        pushCurrentConfigToHal()
                        refreshUi()
                        mainHandler.postDelayed({ previewCategory(spec) }, 50L)
                    }
                }
            )
        }

        inspectorIllustration.setOnClickListener { previewCategory(CATEGORIES[selectedCategoryIndex]) }
        waveformPickRow.setOnClickListener {
            val spec = CATEGORIES[selectedCategoryIndex]
            if (spec.effectKey != null) showWaveformPickerDialog(spec)
        }

        shapeShortRow.setOnClickListener { shapeShortSwitch.toggle() }
        shapeShortSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (updatingUi) return@setOnCheckedChangeListener
            putSecureInt(
                VibratorTunerWrapper.SECURE_KEY_SHAPE_SHORT_PULSES,
                if (isChecked) 1 else 0,
            )
            pushCurrentConfigToHal()
            mainHandler.postDelayed({ playTimedPreview(25L) }, 50L)
        }

        scaleBiasSlider.apply {
            valueFrom = -2f
            valueTo = 2f
            stepSize = 1f
            setLabelFormatter(LabelFormatter { v -> formatBiasPct(v.toInt()) })
            addOnChangeListener { _, value, fromUser ->
                if (!updatingUi && fromUser) biasValueText.text = formatBiasPct(value.toInt())
            }
            addOnSliderTouchListener(
                object : Slider.OnSliderTouchListener {
                    override fun onStartTrackingTouch(slider: Slider) {}

                    override fun onStopTrackingTouch(slider: Slider) {
                        putSecureInt(
                            VibratorTunerWrapper.SECURE_KEY_SCALE_BIAS,
                            slider.value.toInt().coerceIn(-2, 2),
                        )
                        pushCurrentConfigToHal()
                        mainHandler.postDelayed({ playTestPattern(TestPattern.KEY_TAP) }, 50L)
                    }
                }
            )
        }

        root.findViewById<View>(R.id.pad_tick).setOnClickListener { playTestPattern(TestPattern.TICK) }
        root.findViewById<View>(R.id.pad_click).setOnClickListener { playTestPattern(TestPattern.KEY_PRESS) }
        root.findViewById<View>(R.id.pad_double).setOnClickListener { playTestPattern(TestPattern.DOUBLE_TAP) }
        root.findViewById<View>(R.id.pad_heavy).setOnClickListener { playTestPattern(TestPattern.HEAVY) }
        root.findViewById<View>(R.id.pad_gesture).setOnClickListener { playTestPattern(TestPattern.GESTURE) }
        root.findViewById<View>(R.id.pad_confirm).setOnClickListener { playTestPattern(TestPattern.CONFIRM) }
        root.findViewById<View>(R.id.pad_app_tap).setOnClickListener { playTestPattern(TestPattern.APP_TAP) }
        root.findViewById<View>(R.id.pad_notify).setOnClickListener { playTestPattern(TestPattern.NOTIFY_PULSE) }

        textureSlider.apply {
            valueFrom = 0f
            valueTo = 20f
            stepSize = 1f
            value = 10f
            labelBehavior = com.google.android.material.slider.LabelFormatter.LABEL_GONE
            addOnChangeListener { _, _, fromUser ->
                if (fromUser) playTestPattern(TestPattern.SLIDER_TICK)
            }
        }
    }

    private fun selectProfile(profileId: Int) {
        putSecureInt(VibratorTunerWrapper.SECURE_KEY_PROFILE, profileId)
        pushCurrentConfigToHal()
        refreshUi()
        playTestPattern(TestPattern.KEY_TAP)
    }

    private fun applySupportState() {
        if (supported) {
            unavailableBanner.visibility = View.GONE
            return
        }
        unavailableBanner.visibility = View.VISIBLE
        responseCard.visibility = View.GONE
        customStudioCard.visibility = View.GONE
        auditionCard.visibility = View.GONE
        hardwareInfoText.text = getString(R.string.haptics_hardware_info_fallback)
        for ((card, _, _) in profileCards) card.isEnabled = false
        customProfileRow.isEnabled = false
    }

    private fun refreshUi() {
        if (!supported || view == null) return
        val ctx = requireContext()
        val cfg = VibratorTunerWrapper.readConfig(ctx.contentResolver)

        updatingUi = true
        try {
            val onPrimaryContainer =
                ContextCompat.getColor(ctx, R.color.settingslib_materialColorOnPrimaryContainer)
            val onSurface =
                ContextCompat.getColor(ctx, R.color.settingslib_materialColorOnSurface)
            val onSurfaceVar =
                ContextCompat.getColor(ctx, R.color.settingslib_materialColorOnSurfaceVariant)
            val onPrimary =
                ContextCompat.getColor(ctx, R.color.settingslib_materialColorOnPrimary)

            for ((card, labels, profileId) in profileCards) {
                val active = (cfg.profile == profileId)
                card.setBackgroundResource(
                    if (active) R.drawable.bg_haptics_preset_selected
                    else R.drawable.bg_haptics_preset_unselected
                )
                labels.first.setTextColor(if (active) onPrimaryContainer else onSurface)
                labels.second.setTextColor(if (active) onPrimaryContainer else onSurfaceVar)
            }

            val isCustom = (cfg.profile == VibratorConfig.PROFILE_CUSTOM)
            customProfileRow.setBackgroundResource(
                if (isCustom) R.drawable.bg_haptics_preset_selected
                else R.drawable.bg_haptics_preset_unselected
            )
            customProfileTitle.setTextColor(if (isCustom) onPrimaryContainer else onSurface)
            customProfileSub.setTextColor(if (isCustom) onPrimaryContainer else onSurfaceVar)

            val activeSaved = VibratorTunerWrapper.getActiveSavedProfileName(ctx.contentResolver)
            val savedProfiles = VibratorTunerWrapper.getSavedProfiles(ctx.contentResolver)
            val hasSavedMatch =
                savedProfiles.any { it.name.equals(activeSaved, ignoreCase = true) }
            if (isCustom && hasSavedMatch) {
                savedProfileBadge.visibility = View.VISIBLE
                savedProfileBadge.text = activeSaved
            } else {
                savedProfileBadge.visibility = View.GONE
            }

            val isStock = (cfg.profile == VibratorConfig.PROFILE_STOCK)
            responseCard.visibility = if (isStock) View.GONE else View.VISIBLE
            if (!isStock) {
                for ((btn, curveId) in curveButtons) {
                    val active = (cfg.gainCurve == curveId)
                    if (active) {
                        btn.setBackgroundResource(R.drawable.bg_haptics_pill_selected)
                        btn.setTextColor(onPrimary)
                    } else {
                        btn.background = null
                        btn.setTextColor(onSurfaceVar)
                    }
                }
                curveSummaryText.text =
                    when (cfg.gainCurve) {
                        VibratorConfig.CURVE_DYNAMIC -> getString(R.string.haptics_gain_curve_dynamic_summary)
                        VibratorConfig.CURVE_LINEAR -> getString(R.string.haptics_gain_curve_linear_summary)
                        else -> getString(R.string.haptics_gain_curve_cap_summary)
                    }
                val showFloor = (cfg.gainCurve != VibratorConfig.CURVE_LINEAR)
                minFloorLayout.visibility = if (showFloor) View.VISIBLE else View.GONE
                val floor = VibratorTunerWrapper.normalizeFloorPct(cfg.minGainFloor)
                floorValueText.text = "$floor%"
                minFloorSlider.value = floor.toFloat()
            }

            customStudioCard.visibility = if (isCustom) View.VISIBLE else View.GONE
            if (isCustom) {
                refreshCustomStudio(cfg, onPrimary, onSurface)
            }
        } finally {
            updatingUi = false
        }
    }

    private fun refreshCustomStudio(cfg: VibratorConfig, onPrimary: Int, onSurface: Int) {
        CATEGORIES.forEachIndexed { index, spec ->
            val tab = categoryTabViews[index]
            val gainPct = VibratorTunerWrapper.normalizeGainPct(spec.readStrength(cfg))
            tab.text = "${getString(spec.tabLabelRes)} · ${strengthShortLabelFromPct(gainPct)}"
            val active = (index == selectedCategoryIndex)
            tab.setBackgroundResource(
                if (active) R.drawable.bg_haptics_pill_selected
                else R.drawable.bg_haptics_pill_unselected
            )
            tab.setTextColor(if (active) onPrimary else onSurface)
        }

        val spec = CATEGORIES[selectedCategoryIndex]
        val gainPct = VibratorTunerWrapper.normalizeGainPct(spec.readStrength(cfg))
        inspectorTitle.setText(spec.titleRes)
        inspectorDesc.setText(spec.descRes)
        inspectorStrengthBadge.text = strengthShortLabelFromPct(gainPct)
        categoryStrengthSlider.value = gainPctToSliderTick(gainPct).toFloat()

        if (spec.effectKey != null && spec.readEffectId != null) {
            waveformPanel.visibility = View.VISIBLE
            timedPanel.visibility = View.GONE
            inspectorIllustration.setImageResource(spec.illustrationRes)
            val effectId = spec.readEffectId.invoke(cfg)
            inspectorWaveformName.text = entryLabelForEffect(spec, effectId)
        } else {
            waveformPanel.visibility = View.GONE
            timedPanel.visibility = View.VISIBLE
            shapeShortSwitch.isChecked = cfg.shapeShortPulses
        }

        val bias = cfg.scaleBias.coerceIn(-2, 2)
        biasValueText.text = formatBiasPct(bias)
        scaleBiasSlider.value = bias.toFloat()
    }

    private fun loadHardwareTelemetry() {
        if (!supported) return
        ioExecutor.execute {
            val telemetry = VibratorTunerWrapper.getHardwareTelemetry()
            mainHandler.post {
                if (!isAdded) return@post
                hardwareInfoText.text =
                    when {
                        telemetry != null && telemetry.first > 0f && telemetry.second > 0f ->
                            getString(
                                R.string.haptics_hardware_info_summary,
                                telemetry.first,
                                telemetry.second,
                            )
                        telemetry != null && telemetry.first > 0f ->
                            getString(R.string.haptics_hardware_info_f0_only, telemetry.first)
                        else -> getString(R.string.haptics_hardware_info_fallback)
                    }
            }
        }
    }

    private fun resetCalibration() {
        val ctx = requireContext()
        VibratorTunerWrapper.resetSettings(ctx.contentResolver)
        pushCurrentConfigToHal()
        refreshUi()
        playTestPattern(TestPattern.CONFIRM)
    }

    private fun pushCurrentConfigToHal() {
        val cfg = VibratorTunerWrapper.readConfig(requireContext().contentResolver)
        ioExecutor.execute { VibratorTunerWrapper.applyConfig(cfg, waitForDeclared = false) }
    }

    private fun putSecureInt(key: String, value: Int) {
        Settings.Secure.putIntForUser(
            requireContext().contentResolver,
            key,
            value,
            UserHandle.USER_CURRENT,
        )
    }

    private fun previewCategory(spec: CategorySpec) {
        if (spec.previewOneShotMs > 0L) {
            playTimedPreview(spec.previewOneShotMs)
        } else {
            playSinglePrimitive(spec.previewPrimitive, spec.previewScale)
        }
    }

    private fun sliderTickToGainPct(tick: Int): Int =
        if (tick <= SLIDER_OFF_TICK) VibratorConfig.STRENGTH_OFF
        else tick.coerceIn(VibratorConfig.STRENGTH_MIN, VibratorConfig.STRENGTH_STRONG)

    private fun gainPctToSliderTick(gainPct: Int): Int =
        if (gainPct <= VibratorConfig.STRENGTH_OFF) SLIDER_OFF_TICK
        else gainPct.coerceIn(VibratorConfig.STRENGTH_MIN, VibratorConfig.STRENGTH_STRONG)

    private fun strengthShortLabel(sliderTick: Int): String =
        strengthShortLabelFromPct(sliderTickToGainPct(sliderTick))

    private fun strengthShortLabelFromPct(gainPct: Int): String =
        if (gainPct <= VibratorConfig.STRENGTH_OFF) getString(R.string.haptics_strength_off)
        else "$gainPct%"

    private fun formatBiasPct(bias: Int): String {
        val pct = bias * 10
        return if (pct > 0) "+$pct%" else "$pct%"
    }

    private fun entryLabelForEffect(spec: CategorySpec, effectId: Int): String {
        val entries = resources.getStringArray(spec.entriesRes)
        val values = resources.getStringArray(spec.valuesRes)
        val target = effectId.toString()
        val index = values.indexOf(target).let { if (it >= 0) it else 0 }
        return entries.getOrNull(index) ?: target
    }

    private fun showWaveformPickerDialog(spec: CategorySpec) {
        val ctx = context ?: return
        val effectKey = spec.effectKey ?: return
        val view =
            LayoutInflater.from(ctx).inflate(R.layout.dialog_haptics_waveform_picker, null)
        view.findViewById<ImageView>(R.id.waveform_illustration)
            .setImageResource(spec.illustrationRes)
        view.findViewById<TextView>(R.id.waveform_description).setText(spec.descRes)

        val radioGroup = view.findViewById<RadioGroup>(R.id.waveform_radio_group)
        val entries = resources.getStringArray(spec.entriesRes)
        val values = resources.getStringArray(spec.valuesRes)
        val currentValue =
            Settings.Secure.getIntForUser(
                    ctx.contentResolver,
                    effectKey,
                    spec.defaultEffectId,
                    UserHandle.USER_CURRENT,
                )
                .toString()

        entries.forEachIndexed { idx, label ->
            val valueStr = values.getOrNull(idx) ?: return@forEachIndexed
            val rb =
                RadioButton(ctx).apply {
                    id = idx + 1000
                    text = label
                    isChecked = (valueStr == currentValue)
                    setPadding(16, 20, 8, 20)
                }
            radioGroup.addView(rb)
            rb.setOnClickListener {
                val intValue = valueStr.toIntOrNull() ?: return@setOnClickListener
                putSecureInt(effectKey, intValue)
                pushCurrentConfigToHal()
                refreshUi()
                mainHandler.postDelayed({ previewCategory(spec) }, 60L)
            }
        }

        AlertDialog.Builder(ctx)
            .setTitle(spec.titleRes)
            .setView(view)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showLoadPresetDialog() {
        val ctx = context ?: return
        val presets =
            listOf(
                VibratorConfig.PROFILE_BALANCED to getString(R.string.haptics_profile_balanced_title),
                VibratorConfig.PROFILE_CRISP_TIGHT to getString(R.string.haptics_profile_crisp_tight_title),
                VibratorConfig.PROFILE_THIN_LIGHT to getString(R.string.haptics_profile_thin_light_title),
                VibratorConfig.PROFILE_STOCK to getString(R.string.haptics_profile_stock_title),
            )
        val labels = presets.map { it.second }.toTypedArray()
        AlertDialog.Builder(ctx)
            .setTitle(R.string.haptics_load_preset_title)
            .setItems(labels) { _, which ->
                val (presetId, presetLabel) = presets[which]
                VibratorTunerWrapper.applyPresetToCustom(ctx.contentResolver, presetId)
                pushCurrentConfigToHal()
                refreshUi()
                playTestPattern(TestPattern.CONFIRM)
                Toast.makeText(
                        ctx,
                        getString(R.string.haptics_load_preset_toast, presetLabel),
                        Toast.LENGTH_SHORT,
                    )
                    .show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showSavedProfilesMenu(anchor: View) {
        val ctx = context ?: return
        val saved = VibratorTunerWrapper.getSavedProfiles(ctx.contentResolver)
        val activeName = VibratorTunerWrapper.getActiveSavedProfileName(ctx.contentResolver)
        val popup = PopupMenu(ctx, anchor)
        val menu = popup.menu

        saved.forEachIndexed { index, item ->
            val label =
                if (item.name.equals(activeName, ignoreCase = true)) "\u2713 ${item.name}"
                else item.name
            menu.add(Menu.NONE, index, index, label)
        }
        val base = saved.size + 10
        menu.add(Menu.NONE, MENU_ID_SAVE, base, R.string.haptics_action_save)
        menu.add(Menu.NONE, MENU_ID_EXPORT, base + 1, R.string.haptics_action_export)
        menu.add(Menu.NONE, MENU_ID_IMPORT, base + 2, R.string.haptics_action_import)
        if (saved.isNotEmpty()) {
            menu.add(Menu.NONE, MENU_ID_DELETE, base + 3, R.string.haptics_action_delete)
        }

        popup.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                MENU_ID_SAVE -> showSaveProfileDialog()
                MENU_ID_EXPORT -> showExportProfileDialog()
                MENU_ID_IMPORT -> showImportProfileDialog()
                MENU_ID_DELETE -> showDeleteProfileDialog()
                else -> {
                    val chosen = saved.getOrNull(menuItem.itemId) ?: return@setOnMenuItemClickListener false
                    VibratorTunerWrapper.applySavedProfile(ctx.contentResolver, chosen)
                    pushCurrentConfigToHal()
                    refreshUi()
                    playTestPattern(TestPattern.CONFIRM)
                    Toast.makeText(
                            ctx,
                            getString(R.string.haptics_loaded_toast, chosen.name),
                            Toast.LENGTH_SHORT,
                        )
                        .show()
                }
            }
            true
        }
        popup.show()
    }

    private fun buildWrappedInputBox(
        initialText: String,
        hintRes: Int,
        singleLine: Boolean,
    ): Pair<FrameLayout, EditText> {
        val ctx = requireContext()
        val padH = (20 * resources.displayMetrics.density).toInt()
        val padV = (8 * resources.displayMetrics.density).toInt()
        val container = FrameLayout(ctx).apply { setPadding(padH, padV, padH, 0) }
        val input =
            EditText(ctx).apply {
                setHint(hintRes)
                setText(initialText)
                isSingleLine = singleLine
                if (!singleLine) {
                    minLines = 5
                    maxLines = 10
                }
                layoutParams =
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
            }
        container.addView(input)
        return container to input
    }

    private fun showSaveProfileDialog() {
        val ctx = context ?: return
        val cr = ctx.contentResolver
        val activeName = VibratorTunerWrapper.getActiveSavedProfileName(cr)
        val savedCount = VibratorTunerWrapper.getSavedProfiles(cr).size
        val defaultName =
            activeName.ifEmpty { "Profile ${savedCount + 1}" }
        val (box, input) = buildWrappedInputBox(defaultName, R.string.haptics_save_dialog_hint, true)

        AlertDialog.Builder(ctx)
            .setTitle(R.string.haptics_save_dialog_title)
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val name = input.text.toString().trim().ifEmpty { defaultName }
                val cfg = VibratorTunerWrapper.readConfig(cr)
                val saved = VibratorTunerWrapper.savedProfileFromConfig(name, cfg)
                VibratorTunerWrapper.saveCustomProfile(cr, saved)
                refreshUi()
                playTestPattern(TestPattern.CONFIRM)
                Toast.makeText(ctx, getString(R.string.haptics_save_toast, name), Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun resolveTargetSavedProfile(): VibratorTunerWrapper.SavedCustomProfile {
        val cr = requireContext().contentResolver
        val saved = VibratorTunerWrapper.getSavedProfiles(cr)
        val activeName = VibratorTunerWrapper.getActiveSavedProfileName(cr)
        return saved.firstOrNull { it.name.equals(activeName, ignoreCase = true) }
            ?: VibratorTunerWrapper.savedProfileFromConfig(
                activeName.ifEmpty { "Custom" },
                VibratorTunerWrapper.readConfig(cr),
            )
    }

    private fun showExportProfileDialog() {
        val ctx = context ?: return
        val saved = VibratorTunerWrapper.getSavedProfiles(ctx.contentResolver)
        if (saved.size > 1) {
            val activeName = VibratorTunerWrapper.getActiveSavedProfileName(ctx.contentResolver)
            val checked = saved.indexOfFirst { it.name.equals(activeName, ignoreCase = true) }.let { if (it >= 0) it else 0 }
            val names = saved.map { it.name }.toTypedArray()
            AlertDialog.Builder(ctx)
                .setTitle(R.string.haptics_action_export)
                .setSingleChoiceItems(names, checked) { dialog, which ->
                    dialog.dismiss()
                    showExportMethodDialog(saved[which])
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        } else {
            showExportMethodDialog(resolveTargetSavedProfile())
        }
    }

    private fun showExportMethodDialog(profile: VibratorTunerWrapper.SavedCustomProfile) {
        val ctx = context ?: return
        val json = profile.toJson().toString(2)
        val items =
            arrayOf(
                getString(R.string.haptics_export_save_file),
                getString(R.string.haptics_export_share),
                getString(R.string.haptics_export_copy),
            )
        AlertDialog.Builder(ctx)
            .setTitle(getString(R.string.haptics_export_dialog_title, profile.name))
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        pendingExportProfile = profile
                        val safeName =
                            profile.name
                                .lowercase()
                                .replace(Regex("[^a-z0-9._-]+"), "_")
                                .trim('_')
                                .ifEmpty { "haptic_profile" }
                        val intent =
                            Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "application/json"
                                putExtra(Intent.EXTRA_TITLE, "$safeName.json")
                            }
                        startActivityForResult(intent, REQ_EXPORT_FILE)
                    }
                    1 -> {
                        val shareIntent =
                            Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_SUBJECT, "${profile.name}.json")
                                putExtra(Intent.EXTRA_TEXT, json)
                            }
                        startActivity(Intent.createChooser(shareIntent, getString(R.string.haptics_action_export)))
                    }
                    2 -> {
                        ctx.getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText(profile.name, json))
                        Toast.makeText(
                                ctx,
                                getString(R.string.haptics_export_copied, profile.name),
                                Toast.LENGTH_SHORT,
                            )
                            .show()
                    }
                }
            }
            .show()
    }

    private fun showImportProfileDialog() {
        val ctx = context ?: return
        val items =
            arrayOf(
                getString(R.string.haptics_import_from_file),
                getString(R.string.haptics_import_paste),
            )
        AlertDialog.Builder(ctx)
            .setTitle(R.string.haptics_import_dialog_title)
            .setItems(items) { _, which ->
                if (which == 0) {
                    val intent =
                        Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                            putExtra(
                                Intent.EXTRA_MIME_TYPES,
                                arrayOf("application/json", "text/plain"),
                            )
                        }
                    startActivityForResult(intent, REQ_IMPORT_FILE)
                } else {
                    val (box, input) =
                        buildWrappedInputBox("", R.string.haptics_import_paste_hint, false)
                    AlertDialog.Builder(ctx)
                        .setTitle(R.string.haptics_import_paste)
                        .setView(box)
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            importProfileJson(input.text.toString())
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            }
            .show()
    }

    private fun importProfileJson(rawJson: String) {
        val ctx = context ?: return
        val parsed = VibratorTunerWrapper.parseSavedProfileJson(rawJson)
        if (parsed == null) {
            Toast.makeText(ctx, R.string.haptics_import_invalid, Toast.LENGTH_SHORT).show()
            return
        }
        val cr = ctx.contentResolver
        VibratorTunerWrapper.saveCustomProfile(cr, parsed)
        VibratorTunerWrapper.applySavedProfile(cr, parsed)
        pushCurrentConfigToHal()
        refreshUi()
        playTestPattern(TestPattern.CONFIRM)
        Toast.makeText(
                ctx,
                getString(R.string.haptics_import_success, parsed.name),
                Toast.LENGTH_SHORT,
            )
            .show()
    }

    private fun showDeleteProfileDialog() {
        val ctx = context ?: return
        val cr = ctx.contentResolver
        val saved = VibratorTunerWrapper.getSavedProfiles(cr)
        if (saved.isEmpty()) return
        val activeName = VibratorTunerWrapper.getActiveSavedProfileName(cr)
        val names = saved.map { it.name }.toTypedArray()
        var chosenIdx = saved.indexOfFirst { it.name.equals(activeName, ignoreCase = true) }.let { if (it >= 0) it else 0 }

        AlertDialog.Builder(ctx)
            .setTitle(R.string.haptics_action_delete)
            .setSingleChoiceItems(names, chosenIdx) { _, which -> chosenIdx = which }
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val target = saved.getOrNull(chosenIdx) ?: return@setPositiveButton
                AlertDialog.Builder(ctx)
                    .setTitle(getString(R.string.haptics_delete_dialog_title, target.name))
                    .setMessage(R.string.haptics_delete_dialog_message)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        VibratorTunerWrapper.deleteSavedProfile(cr, target.name)
                        refreshUi()
                        Toast.makeText(
                                ctx,
                                getString(R.string.haptics_delete_toast, target.name),
                                Toast.LENGTH_SHORT,
                            )
                            .show()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val ctx = context ?: return
        if (resultCode != Activity.RESULT_OK) return
        val uri: Uri = data?.data ?: return
        when (requestCode) {
            REQ_EXPORT_FILE -> {
                val profile = pendingExportProfile ?: return
                pendingExportProfile = null
                val ok =
                    runCatching {
                            ctx.contentResolver.openOutputStream(uri)?.use { stream ->
                                stream.write(profile.toJson().toString(2).toByteArray(Charsets.UTF_8))
                            }
                            true
                        }
                        .getOrDefault(false)
                Toast.makeText(
                        ctx,
                        if (ok) getString(R.string.haptics_export_file_saved, profile.name)
                        else getString(R.string.haptics_export_file_failed),
                        Toast.LENGTH_SHORT,
                    )
                    .show()
            }
            REQ_IMPORT_FILE -> {
                val raw =
                    runCatching {
                            ctx.contentResolver.openInputStream(uri)?.use {
                                it.bufferedReader(Charsets.UTF_8).readText()
                            }
                        }
                        .getOrNull()
                        .orEmpty()
                importProfileJson(raw)
            }
        }
    }

    private fun playSinglePrimitive(primitiveId: Int, scale: Float) {
        val vib = vibrator ?: return
        val effect = VibrationEffect.startComposition().addPrimitive(primitiveId, scale).compose()
        runCatching { vib.vibrate(effect, HARDWARE_ATTRS) }
    }

    private fun playTimedPreview(durationMs: Long) {
        val vib = vibrator ?: return
        val effect = VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE)
        runCatching { vib.vibrate(effect, HARDWARE_ATTRS) }
    }

    private fun playTestPattern(pattern: TestPattern) {
        val vib = vibrator ?: return
        val (effect, attrs) =
            when (pattern) {
                TestPattern.TICK ->
                    VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.62f)
                        .compose() to TOUCH_ATTRS
                TestPattern.KEY_PRESS ->
                    VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.62f)
                        .compose() to TOUCH_ATTRS
                TestPattern.KEY_TAP ->
                    VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.62f)
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.62f, 45)
                        .compose() to TOUCH_ATTRS
                TestPattern.DOUBLE_TAP ->
                    VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.70f)
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.70f, 70)
                        .compose() to TOUCH_ATTRS
                TestPattern.GESTURE ->
                    VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_QUICK_RISE, 0.75f)
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 0.75f, 70)
                        .compose() to TOUCH_ATTRS
                TestPattern.CONFIRM ->
                    VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.65f)
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.70f, 52)
                        .compose() to HARDWARE_ATTRS
                TestPattern.HEAVY ->
                    VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 1.0f)
                        .compose() to HARDWARE_ATTRS
                TestPattern.SLIDER_TICK ->
                    VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.13f)
                        .compose() to TOUCH_ATTRS
                TestPattern.NOTIFY_PULSE ->
                    VibrationEffect.createWaveform(
                        longArrayOf(0L, 100L, 150L, 100L),
                        -1,
                    ) to NOTIFICATION_ATTRS
                TestPattern.APP_TAP ->
                    VibrationEffect.createOneShot(
                        25L,
                        VibrationEffect.DEFAULT_AMPLITUDE,
                    ) to TOUCH_ATTRS
            }
        runCatching { vib.vibrate(effect, attrs) }
    }

    private enum class TestPattern {
        TICK,
        KEY_PRESS,
        KEY_TAP,
        DOUBLE_TAP,
        GESTURE,
        CONFIRM,
        HEAVY,
        SLIDER_TICK,
        NOTIFY_PULSE,
        APP_TAP,
    }

    companion object {
        private const val SLIDER_OFF_TICK = 9
        private const val MENU_ID_SAVE = 9001
        private const val MENU_ID_EXPORT = 9002
        private const val MENU_ID_IMPORT = 9003
        private const val MENU_ID_DELETE = 9004
        private const val REQ_EXPORT_FILE = 4101
        private const val REQ_IMPORT_FILE = 4102

        private val CATEGORIES =
            listOf(
                CategorySpec(
                    tabLabelRes = R.string.haptics_tab_click,
                    titleRes = R.string.haptics_click_effect_title,
                    descRes = R.string.haptics_desc_click,
                    strengthKey = VibratorTunerWrapper.SECURE_KEY_CLICK_STRENGTH,
                    readStrength = { it.clickMaxStrength },
                    effectKey = VibratorTunerWrapper.SECURE_KEY_CLICK_EFFECT,
                    defaultEffectId = 88,
                    readEffectId = { it.clickEffectId },
                    previewPrimitive = VibrationEffect.Composition.PRIMITIVE_CLICK,
                    previewScale = 1.0f,
                    entriesRes = R.array.haptics_click_effect_entries,
                    valuesRes = R.array.haptics_click_effect_values,
                    illustrationRes = R.drawable.haptics_illus_click,
                ),
                CategorySpec(
                    tabLabelRes = R.string.haptics_tab_tick,
                    titleRes = R.string.haptics_tick_effect_title,
                    descRes = R.string.haptics_desc_tick,
                    strengthKey = VibratorTunerWrapper.SECURE_KEY_TICK_STRENGTH,
                    readStrength = { it.tickMaxStrength },
                    effectKey = VibratorTunerWrapper.SECURE_KEY_TICK_EFFECT,
                    defaultEffectId = 86,
                    readEffectId = { it.tickEffectId },
                    previewPrimitive = VibrationEffect.Composition.PRIMITIVE_TICK,
                    previewScale = 1.0f,
                    entriesRes = R.array.haptics_tick_effect_entries,
                    valuesRes = R.array.haptics_tick_effect_values,
                    illustrationRes = R.drawable.haptics_illus_tick,
                ),
                CategorySpec(
                    tabLabelRes = R.string.haptics_tab_heavy,
                    titleRes = R.string.haptics_heavy_effect_title,
                    descRes = R.string.haptics_desc_heavy,
                    strengthKey = VibratorTunerWrapper.SECURE_KEY_HEAVY_STRENGTH,
                    readStrength = { it.heavyMaxStrength },
                    effectKey = VibratorTunerWrapper.SECURE_KEY_HEAVY_EFFECT,
                    defaultEffectId = 163,
                    readEffectId = { it.heavyEffectId },
                    previewPrimitive = VibrationEffect.Composition.PRIMITIVE_THUD,
                    previewScale = 1.0f,
                    entriesRes = R.array.haptics_heavy_effect_entries,
                    valuesRes = R.array.haptics_heavy_effect_values,
                    illustrationRes = R.drawable.haptics_illus_heavy,
                ),
                CategorySpec(
                    tabLabelRes = R.string.haptics_tab_slider,
                    titleRes = R.string.haptics_slider_effect_title,
                    descRes = R.string.haptics_desc_slider,
                    strengthKey = VibratorTunerWrapper.SECURE_KEY_SLIDER_STRENGTH,
                    readStrength = { it.sliderStrength },
                    effectKey = VibratorTunerWrapper.SECURE_KEY_SLIDER_EFFECT,
                    defaultEffectId = 92,
                    readEffectId = { it.sliderEffectId },
                    previewPrimitive = VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
                    previewScale = 0.15f,
                    entriesRes = R.array.haptics_slider_effect_entries,
                    valuesRes = R.array.haptics_slider_effect_values,
                    illustrationRes = R.drawable.haptics_illus_slider,
                ),
                CategorySpec(
                    tabLabelRes = R.string.haptics_tab_quick_rise,
                    titleRes = R.string.haptics_quick_rise_effect_title,
                    descRes = R.string.haptics_desc_quick_rise,
                    strengthKey = VibratorTunerWrapper.SECURE_KEY_QUICK_RISE_STRENGTH,
                    readStrength = { it.quickRiseMaxStrength },
                    effectKey = VibratorTunerWrapper.SECURE_KEY_QUICK_RISE_EFFECT,
                    defaultEffectId = 162,
                    readEffectId = { it.quickRiseEffectId },
                    previewPrimitive = VibrationEffect.Composition.PRIMITIVE_QUICK_RISE,
                    previewScale = 1.0f,
                    entriesRes = R.array.haptics_quick_rise_effect_entries,
                    valuesRes = R.array.haptics_quick_rise_effect_values,
                    illustrationRes = R.drawable.haptics_illus_quick_rise,
                ),
                CategorySpec(
                    tabLabelRes = R.string.haptics_tab_quick_fall,
                    titleRes = R.string.haptics_quick_fall_effect_title,
                    descRes = R.string.haptics_desc_quick_fall,
                    strengthKey = VibratorTunerWrapper.SECURE_KEY_QUICK_FALL_STRENGTH,
                    readStrength = { it.quickFallMaxStrength },
                    effectKey = VibratorTunerWrapper.SECURE_KEY_QUICK_FALL_EFFECT,
                    defaultEffectId = 188,
                    readEffectId = { it.quickFallEffectId },
                    previewPrimitive = VibrationEffect.Composition.PRIMITIVE_QUICK_FALL,
                    previewScale = 1.0f,
                    entriesRes = R.array.haptics_quick_fall_effect_entries,
                    valuesRes = R.array.haptics_quick_fall_effect_values,
                    illustrationRes = R.drawable.haptics_illus_quick_fall,
                ),
                CategorySpec(
                    tabLabelRes = R.string.haptics_tab_slow_rise,
                    titleRes = R.string.haptics_slow_rise_effect_title,
                    descRes = R.string.haptics_desc_slow_rise,
                    strengthKey = VibratorTunerWrapper.SECURE_KEY_SLOW_RISE_STRENGTH,
                    readStrength = { it.slowRiseMaxStrength },
                    effectKey = VibratorTunerWrapper.SECURE_KEY_SLOW_RISE_EFFECT,
                    defaultEffectId = 57,
                    readEffectId = { it.slowRiseEffectId },
                    previewPrimitive = VibrationEffect.Composition.PRIMITIVE_SLOW_RISE,
                    previewScale = 1.0f,
                    entriesRes = R.array.haptics_slow_rise_effect_entries,
                    valuesRes = R.array.haptics_slow_rise_effect_values,
                    illustrationRes = R.drawable.haptics_illus_slow_rise,
                ),
                CategorySpec(
                    tabLabelRes = R.string.haptics_tab_spin,
                    titleRes = R.string.haptics_spin_effect_title,
                    descRes = R.string.haptics_desc_spin,
                    strengthKey = VibratorTunerWrapper.SECURE_KEY_SPIN_STRENGTH,
                    readStrength = { it.spinMaxStrength },
                    effectKey = VibratorTunerWrapper.SECURE_KEY_SPIN_EFFECT,
                    defaultEffectId = 170,
                    readEffectId = { it.spinEffectId },
                    previewPrimitive = VibrationEffect.Composition.PRIMITIVE_SPIN,
                    previewScale = 1.0f,
                    entriesRes = R.array.haptics_spin_effect_entries,
                    valuesRes = R.array.haptics_spin_effect_values,
                    illustrationRes = R.drawable.haptics_illus_spin,
                ),
                CategorySpec(
                    tabLabelRes = R.string.haptics_tab_timed,
                    titleRes = R.string.haptics_timed_strength_title,
                    descRes = R.string.haptics_desc_timed,
                    strengthKey = VibratorTunerWrapper.SECURE_KEY_TIMED_STRENGTH,
                    readStrength = { it.timedMaxStrength },
                    previewOneShotMs = 90L,
                ),
            )

        private val TOUCH_ATTRS =
            VibrationAttributes.Builder()
                .setUsage(VibrationAttributes.USAGE_TOUCH)
                .build()

        private val HARDWARE_ATTRS =
            VibrationAttributes.Builder()
                .setUsage(VibrationAttributes.USAGE_HARDWARE_FEEDBACK)
                .build()

        private val NOTIFICATION_ATTRS =
            VibrationAttributes.Builder()
                .setUsage(VibrationAttributes.USAGE_NOTIFICATION)
                .build()
    }
}
