/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.xiaomi.settings.display

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.telecom.TelecomManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import android.view.Display
import android.view.InputEvent
import android.view.InputEventReceiver
import android.view.InputMonitor
import android.view.MotionEvent
import android.view.WindowManager
import com.xiaomi.settings.R
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Enables 10–120 Hz LTPO Adaptive Refresh Rate on Android 16 ARR displays:
 * - Unlocks MIN_REFRESH_RATE down to 10 Hz and switches panel dimming from DC to PWM
 * - Locks 1 Hz during Always-On Display (DOZE) and steps static screens down cleanly to 10 Hz
 *   without double-cycling, while waking immediately on touch, call/ringtone, or UI redraws
 * - Optionally matches 24/30/60 Hz during steady video playback with touch cooldown protection
 */
class AdaptiveRefreshRateService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    private val powerManager by lazy { getSystemService(PowerManager::class.java) }

    private var proEnabled = false
    private var videoMatchEnabled = true
    private var displayState = Display.STATE_ON
    // Going to sleep, while the screen-off animation still runs on the ON display
    private var screenOffPending = false
    private var extremeMode = false
    private var callActive = false
    private var manageDimmingMode = false
    private var appliedPwmDimming: Boolean? = null

    private var panelMinHz = 1.0f
    private var idleFloorHz = DEFAULT_IDLE_FLOOR_HZ
    private var panelMaxHz = 120.0f
    private var userPeakHz = 120.0f

    // Dynamic peak cap state (0f when unlocked)
    private var lockedMode = LockMode.NONE
    private var lockedTargetHz = 0f

    // Idle & video detection counters
    private var idleTicks = 0
    private var idleLockedAtMs = 0L
    private var idleWakeArmedAtMs = 0L
    private var lastIdleWakeAtMs = 0L
    private var wasQuickIdleWake = false
    private var consecutiveQuickBounces = 0
    private var bounceBackoffUntilMs = 0L
    private var touchActive = false
    private var lastTouchUpMs = 0L
    @Volatile private var lastFrameRetireMs = 0L
    private var idleCheckPending = false
    private val idleWakePending = AtomicBoolean(false)
    private val idleCheckSchedulePending = AtomicBoolean(false)
    private var consecutiveClassCount = 0
    private var consecutiveOutCount = 0
    private var prevClass = RateClass.NONE
    private var prevSampleFps = -1f
    private var lastTouchElapsedMs = 0L
    private var nonTouchWakeUntilMs = 0L
    private var systemGestureHoldUntilMs = 0L
    private var downFromEdge = false
    private var edgeGestureZonePx = 0f
    private var lastBrightness = -1f
    private var dimBrightnessThreshold = DEFAULT_DIM_BRIGHTNESS

    private var crtcNodes: List<File> = emptyList()
    private var frameWatcher: FrameEventWatcher? = null
    private var inputMonitor: InputMonitor? = null
    private var inputReceiver: InputEventReceiver? = null
    private var pollRunning = false
    private var telephonyCallback: TelephonyCallback? = null
    private var notificationListener: NotificationListenerService? = null
    private val activeNotificationKeys = mutableSetOf<String>()

    private val settingsObserver =
        object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                onSettingChanged(uri)
            }
        }

    private val dimmingReapplyRunnable = Runnable {
        if (displayState == Display.STATE_ON) {
            appliedPwmDimming = null
            applyDimmingMode(enablePwm = proEnabled)
        }
    }

    private val displayListener =
        object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit

            override fun onDisplayRemoved(displayId: Int) = Unit

            override fun onDisplayChanged(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY) return
                val newState = readDefaultDisplayState()
                if (newState != displayState) {
                    onDisplayStateTransition(newState)
                }
            }
        }

    private val brightnessListener =
        object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit

            override fun onDisplayRemoved(displayId: Int) = Unit

            override fun onDisplayChanged(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY) return
                onDisplayBrightnessChanged()
            }
        }

    private val screenReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_ON -> {
                        screenOffPending = false
                        onDisplayStateTransition(Display.STATE_ON)
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        systemGestureHoldUntilMs = 0L
                        downFromEdge = false
                        extendNonTouchWakeHold(SCREEN_ON_WAKE_HOLD_MS)
                        unlockCapIfActive()
                        resetCounters()
                        appliedPwmDimming = null
                        syncAllState()
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        val state = readDefaultDisplayState()
                        if (state == Display.STATE_ON) {
                            onScreenOffAnimationStart()
                        } else {
                            onDisplayStateTransition(state)
                        }
                    }
                    Intent.ACTION_SHUTDOWN -> {
                        handler.removeCallbacks(dimmingReapplyRunnable)
                        stopMonitorLoop()
                        unlockCapIfActive()
                        syncMatchContentFrameRate(allowContentSwitching = true)
                    }
                }
            }
        }

    private val systemEventReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    AudioManager.VOLUME_CHANGED_ACTION,
                    AudioManager.RINGER_MODE_CHANGED_ACTION ->
                        boostForSystemEvent("volume/ringer change", VOLUME_WAKE_HOLD_MS)
                    Intent.ACTION_POWER_CONNECTED,
                    Intent.ACTION_POWER_DISCONNECTED ->
                        boostForSystemEvent("power state change", POWER_WAKE_HOLD_MS)
                    AudioManager.ACTION_AUDIO_BECOMING_NOISY,
                    Intent.ACTION_HEADSET_PLUG ->
                        boostForSystemEvent("audio output change", AUDIO_ROUTE_WAKE_HOLD_MS)
                }
            }
        }

    private val sleepWatchRunnable = Runnable { onSleepWatchTick() }

    private val idleCheckRunnable = Runnable {
        idleCheckPending = false
        stepQuietIdleEnter()
    }

    private val pollRunnable =
        object : Runnable {
            override fun run() {
                if (!pollRunning) return
                stepScenarioMonitor()
                if (pollRunning) {
                    handler.postDelayed(this, POLL_INTERVAL_MS)
                }
            }
        }

    override fun onCreate() {
        super.onCreate()
        if (!isSupported(this)) {
            if (DEBUG) Log.i(TAG, "ARR not supported on this display, stopping")
            stopSelf()
            return
        }

        manageDimmingMode = resources.getBoolean(R.bool.config_arrManageDimmingMode)
        val configuredFloorHz =
            resources.getInteger(R.integer.config_arrIdleFloorHz).coerceAtLeast(1).toFloat()
        val rates = getSupportedArrRates(this)
        panelMinHz = rates.minOrNull() ?: 1.0f
        idleFloorHz =
            rates.filter { it >= configuredFloorHz - 0.1f }.minOrNull()
                ?: maxOf(panelMinHz, configuredFloorHz)
        panelMaxHz = getMaxModeRefreshRate(this)
        crtcNodes = discoverCrtcNodes()
        val retireNodes = crtcNodes.map { File(it.parentFile, RETIRE_FRAME_EVENT_NODE) }.filter { canReadLine(it) }
        if (retireNodes.isNotEmpty()) {
            frameWatcher = FrameEventWatcher(retireNodes) { onCrtcFrameRetired() }
        }
        Log.i(
            TAG,
            "Started ARR Pro service: panel=${panelMinHz}..${panelMaxHz}Hz, idleFloor=${idleFloorHz}Hz, crtcNodes=${crtcNodes.size}, frameEvents=${retireNodes.size}",
        )

        edgeGestureZonePx = EDGE_GESTURE_ZONE_DP * resources.displayMetrics.density
        dimBrightnessThreshold = readDimBrightnessThreshold()
        lastBrightness = readCurrentBrightness() ?: -1f
        initializeDefaultStateIfNeeded()
        recoverOrphanedLowPeakIfNeeded()
        registerObservers()
        displayState = readDefaultDisplayState()
        syncAllState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isSupported(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        syncAllState()
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(dimmingReapplyRunnable)
        handler.removeCallbacks(sleepWatchRunnable)
        handler.removeCallbacks(idleCheckRunnable)
        idleCheckPending = false
        stopMonitorLoop()
        unlockCapIfActive()
        syncMatchContentFrameRate(allowContentSwitching = true)
        runCatching { contentResolver.unregisterContentObserver(settingsObserver) }
        val dm = getSystemService(DisplayManager::class.java)
        runCatching { dm?.unregisterDisplayListener(displayListener) }
        runCatching { dm?.unregisterDisplayListener(brightnessListener) }
        runCatching {
            telephonyCallback?.let { cb ->
                getSystemService(TelephonyManager::class.java)?.unregisterTelephonyCallback(cb)
            }
        }
        runCatching { notificationListener?.unregisterAsSystemService() }
        notificationListener = null
        activeNotificationKeys.clear()
        runCatching { unregisterReceiver(systemEventReceiver) }
        runCatching { unregisterReceiver(screenReceiver) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun initializeDefaultStateIfNeeded() {
        if (Settings.Secure.getIntForUser(
                contentResolver, SECURE_KEY_PRO, -1, UserHandle.USER_CURRENT) == -1
        ) {
            val currentMin = readSystemFloat(Settings.System.MIN_REFRESH_RATE, DEFAULT_NON_PRO_MIN_HZ)
            if (currentMin >= DEFAULT_NON_PRO_MIN_HZ) {
                prefs.edit().putFloat(PREF_SAVED_MIN_HZ, currentMin).apply()
            }
            Settings.Secure.putIntForUser(
                contentResolver, SECURE_KEY_PRO, 1, UserHandle.USER_CURRENT)
        }
        if (Settings.Secure.getIntForUser(
                contentResolver, SECURE_KEY_VIDEO_MATCH, -1, UserHandle.USER_CURRENT) == -1
        ) {
            Settings.Secure.putIntForUser(
                contentResolver, SECURE_KEY_VIDEO_MATCH, 1, UserHandle.USER_CURRENT)
        }
    }

    private fun registerObservers() {
        val uris =
            listOf(
                Settings.Secure.getUriFor(SECURE_KEY_PRO),
                Settings.Secure.getUriFor(SECURE_KEY_VIDEO_MATCH),
                Settings.System.getUriFor(Settings.System.MIN_REFRESH_RATE),
                Settings.System.getUriFor(Settings.System.PEAK_REFRESH_RATE),
                Settings.System.getUriFor(SYSTEM_KEY_EXTREME_REFRESH_RATE),
            )
        uris.forEach { uri ->
            contentResolver.registerContentObserver(uri, false, settingsObserver, UserHandle.USER_ALL)
        }

        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_SHUTDOWN)
            }
        registerReceiver(screenReceiver, filter)

        val systemEventFilter =
            IntentFilter().apply {
                addAction(AudioManager.VOLUME_CHANGED_ACTION)
                addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
                addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
                addAction(Intent.ACTION_HEADSET_PLUG)
            }
        registerReceiver(systemEventReceiver, systemEventFilter, Context.RECEIVER_NOT_EXPORTED)

        val displayManager = getSystemService(DisplayManager::class.java)
        displayManager?.registerDisplayListener(displayListener, handler)
        displayManager?.registerDisplayListener(
            brightnessListener, handler, DisplayManager.EVENT_TYPE_DISPLAY_BRIGHTNESS)

        val callback =
            object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    val active = state != TelephonyManager.CALL_STATE_IDLE
                    if (active == callActive) return
                    callActive = active
                    if (active) {
                        if (DEBUG) Log.d(TAG, "Call state=$state: unlocking to ${userPeakHz}Hz")
                        unlockCapIfActive()
                        resetCounters()
                    }
                }
            }
        runCatching {
            getSystemService(TelephonyManager::class.java)
                ?.registerTelephonyCallback(mainExecutor, callback)
            telephonyCallback = callback
        }.onFailure { e ->
            Log.w(TAG, "Failed to register TelephonyCallback", e)
        }

        val listener =
            object : NotificationListenerService() {
                override fun onNotificationPosted(
                    sbn: StatusBarNotification?,
                    rankingMap: RankingMap?,
                ) {
                    if (sbn != null) onNotificationEvent(sbn, rankingMap)
                }

                override fun onNotificationRemoved(sbn: StatusBarNotification?) {
                    sbn?.key?.let { activeNotificationKeys.remove(it) }
                }
            }
        runCatching {
            listener.registerAsSystemService(
                this,
                ComponentName(this, AdaptiveRefreshRateService::class.java),
                UserHandle.USER_ALL,
            )
            notificationListener = listener
        }.onFailure { e ->
            Log.w(TAG, "Failed to register system NotificationListener", e)
        }
    }

    private fun readDefaultDisplayState(): Int =
        getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY)
            ?.state ?: Display.STATE_OFF

    private fun isDozeState(state: Int): Boolean =
        state == Display.STATE_DOZE || state == Display.STATE_DOZE_SUSPEND

    // The display stays ON until the screen-off animation ends: lift an idle or video cap so
    // the animation does not run at the capped rate. The display listener applies DOZE/OFF.
    private fun onScreenOffAnimationStart() {
        screenOffPending = true
        handler.removeCallbacks(dimmingReapplyRunnable)
        stopMonitorLoop()
        unlockCapIfActive()
        syncSleepWatch()
    }

    // ACTION_SCREEN_OFF only arrives after the screen-off animation, while interactive turns
    // false when going to sleep starts. Watch it while a cap is active or the screen-off is
    // pending, to lift the cap in time and to resume if the device wakes up during the animation.
    private fun syncSleepWatch() {
        handler.removeCallbacks(sleepWatchRunnable)
        if (displayState == Display.STATE_ON && (screenOffPending || lockedTargetHz > 0f)) {
            handler.postDelayed(sleepWatchRunnable, SLEEP_WATCH_INTERVAL_MS)
        }
    }

    private fun onSleepWatchTick() {
        if (displayState != Display.STATE_ON) return
        val interactive = powerManager?.isInteractive != false
        if (!screenOffPending && !interactive) {
            onScreenOffAnimationStart()
            return
        }
        if (screenOffPending && interactive) {
            screenOffPending = false
            syncAllState()
        }
        syncSleepWatch()
    }

    private fun onDisplayStateTransition(newState: Int) {
        displayState = newState
        if (newState != Display.STATE_ON) {
            screenOffPending = false
        }
        syncSleepWatch()
        when {
            newState == Display.STATE_ON -> {
                systemGestureHoldUntilMs = 0L
                downFromEdge = false
                extendNonTouchWakeHold(SCREEN_ON_WAKE_HOLD_MS)
                lastBrightness = readCurrentBrightness() ?: -1f
                appliedPwmDimming = null
                if (lockedMode == LockMode.DOZE) {
                    unlockCapIfActive()
                }
                syncAllState()
                handler.removeCallbacks(dimmingReapplyRunnable)
                if (manageDimmingMode) {
                    handler.postDelayed(dimmingReapplyRunnable, SCREEN_ON_DIMMING_DELAY_MS)
                }
            }
            isDozeState(newState) -> {
                handler.removeCallbacks(dimmingReapplyRunnable)
                stopMonitorLoop()
                if (proEnabled && !extremeMode && !isCallOrRingtoneActive()) {
                    lockPeakRate(LockMode.DOZE, panelMinHz)
                } else {
                    unlockCapIfActive()
                }
            }
            else -> {
                handler.removeCallbacks(dimmingReapplyRunnable)
                stopMonitorLoop()
                unlockCapIfActive()
            }
        }
    }

    private fun onSettingChanged(uri: Uri?) {
        when (uri?.lastPathSegment) {
            Settings.System.MIN_REFRESH_RATE -> {
                val newMin = readSystemFloat(Settings.System.MIN_REFRESH_RATE, DEFAULT_NON_PRO_MIN_HZ)
                // Respect manual non-ARR minimum selection from Display -> Screen refresh rate.
                if (proEnabled && !extremeMode && newMin >= DEFAULT_NON_PRO_MIN_HZ) {
                    prefs.edit().putFloat(PREF_SAVED_MIN_HZ, newMin).apply()
                    proEnabled = false
                    stopMonitorLoop()
                    unlockCapIfActive()
                    syncMatchContentFrameRate(allowContentSwitching = true)
                    applyDimmingMode(enablePwm = false)
                    Settings.Secure.putIntForUser(
                        contentResolver, SECURE_KEY_PRO, 0, UserHandle.USER_CURRENT)
                }
                return
            }
            Settings.System.PEAK_REFRESH_RATE -> {
                val newPeak = readSystemFloat(Settings.System.PEAK_REFRESH_RATE, panelMaxHz)
                if (lockedTargetHz > 0f && abs(newPeak - lockedTargetHz) < 0.05f) {
                    return
                }
                lockedMode = LockMode.NONE
                lockedTargetHz = 0f
                updateSavedUserPeak(newPeak)
                syncMonitorActivation()
                return
            }
            else -> syncAllState()
        }
    }

    private fun recoverOrphanedLowPeakIfNeeded() {
        val currentPeak = readSystemFloat(Settings.System.PEAK_REFRESH_RATE, panelMaxHz)
        if (currentPeak < MIN_USER_PEAK_HZ) {
            val saved = prefs.getFloat(PREF_SAVED_PEAK_HZ, panelMaxHz)
            val target = if (saved in MIN_USER_PEAK_HZ..panelMaxHz) saved else panelMaxHz
            applyPeakRefreshRate(target)
        }
        if (prefs.getBoolean(PREF_SUPPRESSED_MATCH_CONTENT, false)) {
            syncMatchContentFrameRate(allowContentSwitching = true)
        }
    }

    private fun syncAllState() {
        val wasPro = proEnabled
        proEnabled =
            Settings.Secure.getIntForUser(
                contentResolver, SECURE_KEY_PRO, 1, UserHandle.USER_CURRENT) != 0
        videoMatchEnabled =
            Settings.Secure.getIntForUser(
                contentResolver, SECURE_KEY_VIDEO_MATCH, 1, UserHandle.USER_CURRENT) != 0
        extremeMode =
            Settings.System.getIntForUser(
                contentResolver, SYSTEM_KEY_EXTREME_REFRESH_RATE, 0, UserHandle.USER_CURRENT) != 0

        if (lockedTargetHz == 0f) {
            val currentPeak = readSystemFloat(Settings.System.PEAK_REFRESH_RATE, panelMaxHz)
            updateSavedUserPeak(currentPeak)
        }

        if (!extremeMode) {
            if (proEnabled) {
                if (!wasPro) {
                    val currentMin = readSystemFloat(
                        Settings.System.MIN_REFRESH_RATE, DEFAULT_NON_PRO_MIN_HZ)
                    if (currentMin >= DEFAULT_NON_PRO_MIN_HZ) {
                        prefs.edit().putFloat(PREF_SAVED_MIN_HZ, currentMin).apply()
                    }
                }
                applyMinRefreshRate(idleFloorHz)
                applyDimmingMode(enablePwm = true)
                syncMatchContentFrameRate()
            } else if (wasPro || appliedPwmDimming == null) {
                stopMonitorLoop()
                unlockCapIfActive()
                syncMatchContentFrameRate()
                val restoreMin = prefs.getFloat(PREF_SAVED_MIN_HZ, DEFAULT_NON_PRO_MIN_HZ)
                applyMinRefreshRate(restoreMin)
                applyDimmingMode(enablePwm = false)
            }
        } else {
            stopMonitorLoop()
            lockedMode = LockMode.NONE
            lockedTargetHz = 0f
            syncMatchContentFrameRate()
            applyDimmingMode(enablePwm = proEnabled)
        }

        syncMonitorActivation()
    }

    private fun syncMonitorActivation() {
        val interactive = displayState == Display.STATE_ON && !screenOffPending
        val shouldRun =
            proEnabled &&
                interactive &&
                !extremeMode &&
                crtcNodes.isNotEmpty() &&
                userPeakHz > idleFloorHz + 0.5f
        if (shouldRun) {
            startMonitorLoop()
        } else {
            stopMonitorLoop()
            if (!extremeMode) {
                if (isDozeState(displayState) && proEnabled && !isCallOrRingtoneActive()) {
                    lockPeakRate(LockMode.DOZE, panelMinHz)
                } else {
                    unlockCapIfActive()
                }
            }
        }
    }

    private fun startMonitorLoop() {
        if (!pollRunning) {
            pollRunning = true
            resetCounters()
            handler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
        }
        ensureTouchMonitor()
        syncFrameWatcher()
        scheduleIdleCheck(IDLE_QUIET_MS)
    }

    private fun stopMonitorLoop() {
        pollRunning = false
        handler.removeCallbacks(pollRunnable)
        handler.removeCallbacks(idleCheckRunnable)
        idleCheckPending = false
        idleWakePending.set(false)
        idleCheckSchedulePending.set(false)
        touchActive = false
        frameWatcher?.stop()
        releaseTouchMonitor()
        resetCounters()
    }

    private fun syncFrameWatcher() {
        val watcher = frameWatcher ?: return
        val shouldWatch =
            pollRunning && (lockedMode == LockMode.NONE || lockedMode == LockMode.IDLE)
        if (shouldWatch) {
            watcher.start()
        } else {
            watcher.stop()
        }
    }

    private fun scheduleIdleCheck(delayMs: Long) {
        if (!pollRunning || frameWatcher == null || lockedMode != LockMode.NONE) return
        if (idleCheckPending) return
        idleCheckPending = true
        handler.postDelayed(idleCheckRunnable, delayMs.coerceAtLeast(10L))
    }

    private fun onCrtcFrameRetired() {
        val now = SystemClock.elapsedRealtime()
        lastFrameRetireMs = now
        if (lockedMode == LockMode.IDLE) {
            if (idleWakePending.compareAndSet(false, true)) {
                handler.post {
                    idleWakePending.set(false)
                    onIdleFrame()
                }
            }
            return
        }
        if (lockedMode == LockMode.NONE && !idleCheckPending &&
            idleCheckSchedulePending.compareAndSet(false, true)
        ) {
            handler.post {
                idleCheckSchedulePending.set(false)
                scheduleIdleCheck(IDLE_QUIET_MS)
            }
        }
    }

    private fun resetCounters() {
        idleTicks = 0
        consecutiveClassCount = 0
        consecutiveOutCount = 0
        prevClass = RateClass.NONE
        prevSampleFps = -1f
    }

    private fun ensureTouchMonitor() {
        if (inputMonitor != null) return
        val inputManager = getSystemService(InputManager::class.java) ?: return
        runCatching {
            val monitor = inputManager.monitorGestureInput("AdaptiveRefreshRate", Display.DEFAULT_DISPLAY)
            inputMonitor = monitor
            inputReceiver =
                object : InputEventReceiver(monitor.inputChannel, handler.looper) {
                    override fun onInputEvent(event: InputEvent) {
                        if (event is MotionEvent) {
                            onTouchInteraction(event)
                        }
                        finishInputEvent(event, false)
                    }
                }
        }.onFailure { e ->
            Log.w(TAG, "Failed to register InputMonitor; dynamic rate locking disabled", e)
            releaseTouchMonitor()
        }
    }

    private fun releaseTouchMonitor() {
        runCatching { inputReceiver?.dispose() }
        runCatching { inputMonitor?.dispose() }
        inputReceiver = null
        inputMonitor = null
    }

    private fun onTouchInteraction(event: MotionEvent) {
        val now = SystemClock.elapsedRealtime()
        lastTouchElapsedMs = now
        consecutiveQuickBounces = 0
        bounceBackoffUntilMs = 0L
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchActive = true
                systemGestureHoldUntilMs = 0L
                val widthPx = readDisplayWidthPx()
                val x = event.rawX
                downFromEdge = widthPx > 0 && (x <= edgeGestureZonePx || x >= widthPx - edgeGestureZonePx)
            }
            MotionEvent.ACTION_POINTER_DOWN,
            MotionEvent.ACTION_MOVE -> {
                touchActive = true
                systemGestureHoldUntilMs = 0L
            }
            MotionEvent.ACTION_UP -> {
                touchActive = false
                downFromEdge = false
                lastTouchUpMs = now
                systemGestureHoldUntilMs = 0L
            }
            MotionEvent.ACTION_CANCEL -> {
                touchActive = false
                lastTouchUpMs = now
                if (downFromEdge) {
                    // Edge back gesture monitor stole the stream, so we won't receive ACTION_MOVE
                    // while held or ACTION_UP on release. Block VIDEO re-locking for 6 s without
                    // affecting static IDLE behavior.
                    systemGestureHoldUntilMs = now + SYSTEM_GESTURE_HOLD_MS
                    if (DEBUG) {
                        Log.d(
                            TAG,
                            "Edge gesture pilfered input (ACTION_CANCEL): blocking VIDEO cap for ${SYSTEM_GESTURE_HOLD_MS}ms",
                        )
                    }
                } else {
                    systemGestureHoldUntilMs = 0L
                }
                downFromEdge = false
            }
            else -> {
                lastTouchUpMs = now
            }
        }
        if (lockedTargetHz > 0f) {
            unlockCapIfActive()
        }
        resetCounters()
        scheduleIdleCheck(IDLE_QUIET_MS)
    }

    private fun stepQuietIdleEnter() {
        if (!pollRunning || lockedMode != LockMode.NONE || frameWatcher == null) return
        if (userPeakHz <= idleFloorHz + 0.5f) return

        val now = SystemClock.elapsedRealtime()
        val frameWait =
            if (lastFrameRetireMs > 0L) IDLE_QUIET_MS - (now - lastFrameRetireMs) else 0L
        val touchWait =
            when {
                touchActive && (now - lastTouchElapsedMs < TOUCH_HOLD_IDLE_MS) ->
                    TOUCH_HOLD_IDLE_MS - (now - lastTouchElapsedMs)
                !touchActive && lastTouchUpMs > 0L ->
                    IDLE_POST_TOUCH_MS - (now - lastTouchUpMs)
                else -> 0L
            }
        val wakeHoldWait = nonTouchWakeUntilMs - now
        val remainingMs = maxOf(frameWait, touchWait, wakeHoldWait, 0L)
        if (remainingMs > 0L) {
            scheduleIdleCheck(remainingMs)
            return
        }

        if (isCallOrRingtoneActive() || isMediaAudioActive()) {
            scheduleIdleCheck(POLL_INTERVAL_MS)
            return
        }

        if (wasQuickIdleWake && lastIdleWakeAtMs > 0L &&
            (now - lastIdleWakeAtMs) <= IDLE_BOUNCE_WINDOW_MS + IDLE_QUIET_MS
        ) {
            consecutiveQuickBounces++
            if (consecutiveQuickBounces >= 2) {
                bounceBackoffUntilMs = now + BOUNCE_BACKOFF_MS
                if (DEBUG) {
                    Log.d(
                        TAG,
                        "Idle bounce backoff active for ${BOUNCE_BACKOFF_MS}ms (settle=${IDLE_BOUNCE_SETTLE_MS}ms)",
                    )
                }
            }
        } else if (lastIdleWakeAtMs > 0L) {
            consecutiveQuickBounces = 0
        }
        wasQuickIdleWake = false

        lockPeakRate(LockMode.IDLE, idleFloorHz)
    }

    private fun stepScenarioMonitor() {
        val now = SystemClock.elapsedRealtime()
        if (isCallOrRingtoneActive()) {
            if (lockedTargetHz > 0f) unlockCapIfActive()
            resetCounters()
            return
        }

        // While stepped down for static idle, the frame watcher wakes on the first new frame
        if (lockedMode == LockMode.IDLE) return

        val sinceTouchMs = if (lastTouchElapsedMs > 0L) now - lastTouchElapsedMs else Long.MAX_VALUE
        val inTouchOrWakeHold =
            touchActive ||
                (!touchActive && lastTouchUpMs > 0L && (now - lastTouchUpMs < IDLE_POST_TOUCH_MS)) ||
                now < nonTouchWakeUntilMs ||
                now < systemGestureHoldUntilMs
        val inVideoTouchCooldown = touchActive || sinceTouchMs < VIDEO_TOUCH_COOLDOWN_MS
        if (inTouchOrWakeHold) {
            if (lockedTargetHz > 0f) unlockCapIfActive()
            resetCounters()
            return
        }

        val fps = readMaxCrtcFps() ?: return

        // Video playback rate control outside the 500ms touch cooldown:
        // - Match video ON: match exact steady rate (24/30/60 Hz + SF content detection)
        // - Match video OFF: suppress 10/20/24 Hz matching, but cap <=30 Hz to 30 Hz and <=60 Hz to 60 Hz
        if (!inVideoTouchCooldown && userPeakHz > 30f) {
            val rateClass =
                if (videoMatchEnabled) {
                    when {
                        fps in 20.0f..31.5f -> RateClass.LOW
                        fps in 41.5f..62.5f && userPeakHz > 60.5f -> RateClass.HIGH
                        else -> RateClass.NONE
                    }
                } else {
                    when {
                        fps in 8.5f..31.5f -> RateClass.LOW
                        fps in 31.5f..62.5f && userPeakHz > 60.5f -> RateClass.HIGH
                        else -> RateClass.NONE
                    }
                }

            if (rateClass != RateClass.NONE) {
                idleTicks = 0
                val jumpedAboveCap =
                    lockedMode == LockMode.VIDEO &&
                        ((lockedTargetHz < 35f && fps >= 33.0f) || fps >= 63.0f)
                consecutiveOutCount = if (jumpedAboveCap) VIDEO_EXIT_CONFIRM_TICKS else 0
                val sampleDelta =
                    if (rateClass == prevClass && prevSampleFps >= 0f) {
                        abs(fps - prevSampleFps)
                    } else {
                        Float.MAX_VALUE
                    }
                if (rateClass == prevClass) {
                    consecutiveClassCount++
                } else {
                    consecutiveClassCount = 1
                }
                prevClass = rateClass
                prevSampleFps = fps

                if (lockedMode == LockMode.VIDEO && consecutiveOutCount >= VIDEO_EXIT_CONFIRM_TICKS) {
                    unlockCapIfActive()
                    resetCounters()
                    return
                } else if (consecutiveClassCount >= VIDEO_ENTER_TICKS &&
                    sampleDelta <= VIDEO_STABLE_DELTA_FPS
                ) {
                    val targetHz =
                        when {
                            rateClass == RateClass.HIGH -> 60.0f
                            !videoMatchEnabled -> 30.0f
                            fps <= 27.5f -> 24.0f
                            else -> 30.0f
                        }
                    if (targetHz < userPeakHz - 0.5f &&
                        (lockedMode == LockMode.NONE ||
                            (lockedMode == LockMode.VIDEO && abs(targetHz - lockedTargetHz) > 0.5f))
                    ) {
                        lockPeakRate(LockMode.VIDEO, targetHz)
                        return
                    }
                }
                if (lockedMode == LockMode.VIDEO) return
            } else {
                prevClass = RateClass.NONE
                prevSampleFps = -1f
                consecutiveClassCount = 0
                if (lockedMode == LockMode.VIDEO) {
                    val jumpedAboveCap = (lockedTargetHz < 35f && fps >= 33.0f) || fps >= 63.0f
                    consecutiveOutCount =
                        if (jumpedAboveCap) VIDEO_EXIT_CONFIRM_TICKS else consecutiveOutCount + 1
                    if (consecutiveOutCount >= VIDEO_EXIT_CONFIRM_TICKS) {
                        unlockCapIfActive()
                        resetCounters()
                    } else {
                        return
                    }
                }
            }
        } else if (lockedMode == LockMode.VIDEO) {
            unlockCapIfActive()
            resetCounters()
            return
        }

        // Fallback static idle step-down when retire_frame_event is unavailable
        if (lockedMode == LockMode.NONE && frameWatcher == null && userPeakHz > idleFloorHz + 0.5f) {
            if (fps < IDLE_ENTER_FPS && !isMediaAudioActive()) {
                idleTicks++
                if (idleTicks >= IDLE_ENTER_TICKS) {
                    idleTicks = 0
                    lockPeakRate(LockMode.IDLE, idleFloorHz)
                }
            } else {
                idleTicks = 0
            }
        }
    }

    // A frame retired while stepped down for static idle: something redraws without touch
    // (notification, volume panel, animation). Lift the cap at once so the rest runs at full rate.
    private fun onIdleFrame() {
        if (lockedMode != LockMode.IDLE) return
        val now = SystemClock.elapsedRealtime()
        // Ignore the frames of the step-down itself
        if (now < idleWakeArmedAtMs) return
        lastIdleWakeAtMs = now
        wasQuickIdleWake = (now - idleLockedAtMs) < IDLE_BOUNCE_WINDOW_MS
        wakeFromIdle("a new frame", IDLE_WAKE_HOLD_MS, now)
    }

    private fun onDisplayBrightnessChanged() {
        if (displayState != Display.STATE_ON || screenOffPending || !proEnabled || extremeMode) return
        val current = readCurrentBrightness()
        val prev = lastBrightness
        if (current != null) {
            lastBrightness = current
            val delta = if (prev >= 0f) abs(current - prev) else BRIGHTNESS_WAKE_DELTA
            val crossedIntoDim = prev > dimBrightnessThreshold && current <= dimBrightnessThreshold
            val dimmedBelowThreshold = prev >= 0f && current < prev && current <= dimBrightnessThreshold
            if (delta < BRIGHTNESS_WAKE_DELTA && !crossedIntoDim) {
                return
            }
            if (crossedIntoDim || dimmedBelowThreshold) {
                boostForSystemEvent("display dim", DIM_WAKE_HOLD_MS)
                return
            }
        }
        when (lockedMode) {
            LockMode.IDLE -> wakeFromIdle("brightness change", IDLE_WAKE_HOLD_MS)
            LockMode.NONE -> {
                extendNonTouchWakeHold(SCREEN_ON_WAKE_HOLD_MS)
                scheduleIdleCheck(SCREEN_ON_WAKE_HOLD_MS)
            }
            else -> Unit
        }
    }

    private fun onNotificationEvent(
        sbn: StatusBarNotification,
        rankingMap: NotificationListenerService.RankingMap?,
    ) {
        val notification = sbn.notification ?: return
        val flags = notification.flags
        val key = sbn.key
        if (sbn.isOngoing ||
            (flags and (Notification.FLAG_FOREGROUND_SERVICE or Notification.FLAG_GROUP_SUMMARY)) != 0
        ) {
            return
        }
        val ranking = NotificationListenerService.Ranking()
        if (rankingMap != null && rankingMap.getRanking(key, ranking)) {
            if (ranking.isSuspended || ranking.importance < NotificationManager.IMPORTANCE_DEFAULT) {
                return
            }
        }
        if ((notification.extras?.getInt(Notification.EXTRA_PROGRESS_MAX, 0) ?: 0) > 0) {
            return
        }
        val isNew = activeNotificationKeys.add(key)
        if (!isNew && (flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0) {
            return
        }
        boostForSystemEvent("notification posted", NOTIFICATION_WAKE_HOLD_MS)
    }

    private fun boostForSystemEvent(
        reason: String,
        holdMs: Long,
        now: Long = SystemClock.elapsedRealtime(),
    ) {
        if (displayState != Display.STATE_ON || screenOffPending || !proEnabled || extremeMode) return
        when (lockedMode) {
            LockMode.IDLE -> wakeFromIdle(reason, holdMs, now)
            LockMode.VIDEO -> wakeFromVideo(reason, holdMs, now)
            LockMode.NONE -> {
                extendNonTouchWakeHold(holdMs, now)
                scheduleIdleCheck(holdMs)
            }
            LockMode.DOZE -> Unit
        }
    }

    private fun extendNonTouchWakeHold(holdMs: Long, now: Long = SystemClock.elapsedRealtime()) {
        val until = now + holdMs
        if (until > nonTouchWakeUntilMs) nonTouchWakeUntilMs = until
    }

    private fun wakeFromIdle(
        reason: String,
        holdMs: Long = IDLE_WAKE_HOLD_MS,
        now: Long = SystemClock.elapsedRealtime(),
    ) {
        if (DEBUG) Log.d(TAG, "Waking from ${lockedTargetHz}Hz idle on $reason (hold=${holdMs}ms)")
        extendNonTouchWakeHold(holdMs, now)
        unlockCapIfActive()
        resetCounters()
        scheduleIdleCheck(maxOf(IDLE_QUIET_MS, holdMs))
    }

    private fun wakeFromVideo(
        reason: String,
        holdMs: Long,
        now: Long = SystemClock.elapsedRealtime(),
    ) {
        if (DEBUG) Log.d(TAG, "Waking from ${lockedTargetHz}Hz video cap on $reason (hold=${holdMs}ms)")
        extendNonTouchWakeHold(holdMs, now)
        unlockCapIfActive()
        resetCounters()
    }

    private fun readDisplayWidthPx(): Int =
        runCatching {
            getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds?.width()
        }.getOrNull() ?: resources.displayMetrics.widthPixels

    private fun readCurrentBrightness(): Float? =
        runCatching {
            val info =
                getSystemService(DisplayManager::class.java)
                    ?.getDisplay(Display.DEFAULT_DISPLAY)
                    ?.brightnessInfo ?: return@runCatching null
            if (!info.adjustedBrightness.isNaN()) info.adjustedBrightness else info.brightness
        }.getOrNull()

    private fun readDimBrightnessThreshold(): Float =
        runCatching {
            resources.getFloat(com.android.internal.R.dimen.config_screenBrightnessDimFloat)
        }.getOrDefault(DEFAULT_DIM_BRIGHTNESS)

    private fun isMediaAudioActive(): Boolean =
        getSystemService(AudioManager::class.java)?.isMusicActive == true

    private fun isCallOrRingtoneActive(): Boolean {
        if (callActive) return true
        val telecom = getSystemService(TelecomManager::class.java)
        if (telecom != null && runCatching { telecom.isInCall || telecom.isRinging }.getOrDefault(false)) {
            return true
        }
        val audioManager = getSystemService(AudioManager::class.java) ?: return false
        return audioManager.mode == AudioManager.MODE_RINGTONE ||
            audioManager.mode == AudioManager.MODE_IN_CALL ||
            audioManager.mode == AudioManager.MODE_IN_COMMUNICATION
    }

    private fun applyDimmingMode(enablePwm: Boolean) {
        if (!manageDimmingMode) return
        if (appliedPwmDimming == enablePwm) return
        appliedPwmDimming = enablePwm
        val value = if (enablePwm) DIMMING_MODE_PWM else DIMMING_MODE_DC
        if (DEBUG) Log.d(TAG, "Setting display dimming mode: enablePwm=$enablePwm (value=$value)")
        DisplayFeatureWrapper.setFeature(DISPLAY_FEATURE_DIMMING_MODE, value, DISPLAY_FEATURE_COOKIE)
    }

    private fun lockPeakRate(mode: LockMode, targetHz: Float) {
        if (DEBUG) Log.d(TAG, "Locking mode=$mode peak=${targetHz}Hz")
        lockedMode = mode
        lockedTargetHz = targetHz
        if (mode == LockMode.IDLE) {
            val now = SystemClock.elapsedRealtime()
            idleLockedAtMs = now
            val settleMs =
                if (now < bounceBackoffUntilMs) IDLE_BOUNCE_SETTLE_MS else IDLE_WAKE_SETTLE_MS
            idleWakeArmedAtMs = now + settleMs
        }
        syncFrameWatcher()
        syncMatchContentFrameRate()
        val floorHz = if (mode == LockMode.DOZE) panelMinHz else idleFloorHz
        applyMinRefreshRate(minOf(floorHz, targetHz))
        applyPeakRefreshRate(targetHz)
        syncSleepWatch()
    }

    private fun unlockCapIfActive() {
        if (lockedTargetHz == 0f) return
        if (DEBUG) Log.d(TAG, "Unlocking mode=$lockedMode peak back to ${userPeakHz}Hz")
        lockedMode = LockMode.NONE
        lockedTargetHz = 0f
        syncFrameWatcher()
        if (!extremeMode) {
            applyPeakRefreshRate(userPeakHz)
            if (proEnabled) {
                applyMinRefreshRate(idleFloorHz)
            }
        }
        syncMatchContentFrameRate()
        syncSleepWatch()
        scheduleIdleCheck(IDLE_QUIET_MS)
    }

    private fun shouldAllowContentSwitching(): Boolean =
        !proEnabled ||
            extremeMode ||
            videoMatchEnabled ||
            lockedMode == LockMode.IDLE ||
            lockedMode == LockMode.DOZE

    private fun syncMatchContentFrameRate(allowContentSwitching: Boolean = shouldAllowContentSwitching()) {
        val current =
            Settings.Secure.getIntForUser(
                contentResolver,
                Settings.Secure.MATCH_CONTENT_FRAME_RATE,
                -1,
                UserHandle.USER_CURRENT,
            )
        if (!allowContentSwitching) {
            if (current > 0) {
                prefs.edit().putInt(PREF_SAVED_MATCH_CONTENT, current).apply()
            }
            prefs.edit().putBoolean(PREF_SUPPRESSED_MATCH_CONTENT, true).apply()
            if (current != MATCH_CONTENT_FRAME_RATE_NONE) {
                Settings.Secure.putIntForUser(
                    contentResolver,
                    Settings.Secure.MATCH_CONTENT_FRAME_RATE,
                    MATCH_CONTENT_FRAME_RATE_NONE,
                    UserHandle.USER_CURRENT,
                )
            }
        } else if (prefs.getBoolean(PREF_SUPPRESSED_MATCH_CONTENT, false)) {
            val saved = prefs.getInt(PREF_SAVED_MATCH_CONTENT, MATCH_CONTENT_FRAME_RATE_DEFAULT)
            val restore = if (saved > 0) saved else MATCH_CONTENT_FRAME_RATE_DEFAULT
            prefs.edit().putBoolean(PREF_SUPPRESSED_MATCH_CONTENT, false).apply()
            if (current != restore) {
                Settings.Secure.putIntForUser(
                    contentResolver,
                    Settings.Secure.MATCH_CONTENT_FRAME_RATE,
                    restore,
                    UserHandle.USER_CURRENT,
                )
            }
        }
    }

    private fun updateSavedUserPeak(rawPeak: Float) {
        val normalized = if (rawPeak < MIN_USER_PEAK_HZ || rawPeak > panelMaxHz) panelMaxHz else rawPeak
        userPeakHz = normalized
        prefs.edit().putFloat(PREF_SAVED_PEAK_HZ, normalized).apply()
    }

    private fun applyMinRefreshRate(hz: Float) {
        val current = readSystemFloat(Settings.System.MIN_REFRESH_RATE, -1f)
        if (abs(current - hz) < 0.05f) return
        Settings.System.putFloatForUser(
            contentResolver, Settings.System.MIN_REFRESH_RATE, hz, UserHandle.USER_CURRENT)
    }

    private fun applyPeakRefreshRate(hz: Float) {
        val current = readSystemFloat(Settings.System.PEAK_REFRESH_RATE, -1f)
        if (abs(current - hz) < 0.05f) return
        Settings.System.putFloatForUser(
            contentResolver, Settings.System.PEAK_REFRESH_RATE, hz, UserHandle.USER_CURRENT)
    }

    private fun readSystemFloat(key: String, fallback: Float): Float =
        Settings.System.getFloatForUser(contentResolver, key, fallback, UserHandle.USER_CURRENT)

    private fun discoverCrtcNodes(): List<File> {
        val nodes = mutableListOf<File>()
        for (i in 0 until MAX_CRTC_INDEX) {
            val sysfsClassNode = File("$DRM_CLASS_DIR/card0-sde-crtc-$i/measured_fps")
            if (canReadLine(sysfsClassNode)) {
                nodes.add(sysfsClassNode)
                continue
            }
            val qcomNode = File("$QCOM_MDP_DRM_DIR/card0-sde-crtc-$i/measured_fps")
            if (canReadLine(qcomNode)) {
                nodes.add(qcomNode)
            }
        }
        return nodes
    }

    private fun canReadLine(file: File): Boolean =
        runCatching { file.bufferedReader().use { it.readLine() != null } }.getOrDefault(false)

    private fun readMaxCrtcFps(): Float? {
        var best = -1f
        for (node in crtcNodes) {
            val line = runCatching { node.bufferedReader().use { it.readLine() } }.getOrNull() ?: continue
            val value = FPS_REGEX.find(line)?.groupValues?.getOrNull(1)?.toFloatOrNull() ?: continue
            if (value > best) best = value
        }
        return if (best >= 0f) best else null
    }

    private enum class LockMode {
        NONE,
        DOZE,
        IDLE,
        VIDEO,
    }

    private enum class RateClass {
        NONE,
        LOW,
        HIGH,
    }

    companion object {
        private const val TAG = "XiaomiPartsAdaptiveRR"
        private val DEBUG = Log.isLoggable(TAG, Log.DEBUG)

        const val SECURE_KEY_PRO = "adaptive_refresh_rate_pro"
        const val SECURE_KEY_VIDEO_MATCH = "adaptive_refresh_rate_video_match"

        // Settings.System.EXTREME_REFRESH_RATE of frameworks that have it; not in AOSP
        private const val SYSTEM_KEY_EXTREME_REFRESH_RATE = "extreme_refresh_rate"

        private const val PREFS_NAME = "adaptive_refresh_rate_prefs"
        private const val PREF_SAVED_MIN_HZ = "saved_min_hz"
        private const val PREF_SAVED_PEAK_HZ = "saved_peak_hz"
        private const val PREF_SAVED_MATCH_CONTENT = "saved_match_content"
        private const val PREF_SUPPRESSED_MATCH_CONTENT = "suppressed_match_content"
        private const val DEFAULT_NON_PRO_MIN_HZ = 60.0f
        private const val MIN_USER_PEAK_HZ = 59.5f
        private const val MATCH_CONTENT_FRAME_RATE_NONE = 0
        private const val MATCH_CONTENT_FRAME_RATE_DEFAULT = 1

        private const val DISPLAY_FEATURE_DIMMING_MODE = 20
        private const val DISPLAY_FEATURE_COOKIE = 255
        private const val DIMMING_MODE_PWM = 0
        private const val DIMMING_MODE_DC = 1

        private const val POLL_INTERVAL_MS = 250L
        private const val SLEEP_WATCH_INTERVAL_MS = 50L
        private const val SCREEN_ON_DIMMING_DELAY_MS = 350L
        private const val SCREEN_ON_WAKE_HOLD_MS = 350L
        private const val IDLE_QUIET_MS = 250L
        private const val IDLE_POST_TOUCH_MS = 250L
        private const val TOUCH_HOLD_IDLE_MS = 600L
        private const val IDLE_WAKE_HOLD_MS = 250L
        private const val SYSTEM_GESTURE_HOLD_MS = 6000L
        private const val EDGE_GESTURE_ZONE_DP = 48f
        private const val VOLUME_WAKE_HOLD_MS = 700L
        private const val NOTIFICATION_WAKE_HOLD_MS = 1000L
        private const val POWER_WAKE_HOLD_MS = 1500L
        private const val AUDIO_ROUTE_WAKE_HOLD_MS = 500L
        private const val DIM_WAKE_HOLD_MS = 1500L
        private const val BRIGHTNESS_WAKE_DELTA = 0.01f
        private const val DEFAULT_DIM_BRIGHTNESS = 0.05f
        private const val VIDEO_TOUCH_COOLDOWN_MS = 500L
        private const val DEFAULT_IDLE_FLOOR_HZ = 10.0f
        private const val IDLE_ENTER_FPS = 1.5f
        private const val IDLE_ENTER_TICKS = 2
        private const val IDLE_WAKE_SETTLE_MS = 750L
        private const val IDLE_BOUNCE_SETTLE_MS = 1000L
        private const val IDLE_BOUNCE_WINDOW_MS = 1000L
        private const val BOUNCE_BACKOFF_MS = 30000L
        private const val VIDEO_ENTER_TICKS = 2
        private const val VIDEO_EXIT_CONFIRM_TICKS = 4
        private const val VIDEO_STABLE_DELTA_FPS = 4.0f
        private const val MAX_CRTC_INDEX = 3
        private const val DRM_CLASS_DIR = "/sys/class/drm"
        private const val RETIRE_FRAME_EVENT_NODE = "retire_frame_event"
        private const val QCOM_MDP_DRM_DIR = "/sys/devices/platform/soc/9800000.qcom,mdss_mdp/drm/card0"
        private val FPS_REGEX = Regex("([0-9]+(?:\\.[0-9]+)?)")

        fun getSupportedArrRates(context: Context): List<Float> {
            val display =
                context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
                    ?: return emptyList()
            if (!display.hasArrSupport()) return emptyList()
            return display.supportedRefreshRates.toList()
        }

        fun getMaxModeRefreshRate(context: Context): Float {
            val display =
                context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
                    ?: return 120.0f
            return display.supportedModes.maxOfOrNull { it.refreshRate } ?: 120.0f
        }

        fun isSupported(context: Context): Boolean {
            val rates = getSupportedArrRates(context)
            return rates.isNotEmpty() && (rates.minOrNull() ?: 60.0f) < 60.0f
        }
    }
}
