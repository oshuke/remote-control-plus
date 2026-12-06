package com.rc.android

import android.Manifest
import android.content.pm.ActivityInfo
import android.content.Intent
import android.content.ActivityNotFoundException
import android.net.Uri
import android.provider.Settings
import android.content.pm.PackageManager
import android.os.Build
import android.content.res.Configuration
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.hardware.input.InputManager
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.EditText
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.activity.ComponentActivity
import androidx.fragment.app.FragmentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalAnimationApi
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.rc.android.model.AppLayer
import com.rc.android.model.HINT_LOCKED
import com.rc.android.model.ScreenOrientationPolicy
import com.rc.android.model.SessionPhase
import com.rc.android.model.ThemeMode
import com.rc.android.model.backLeavesAtOnce
import com.rc.android.model.orientationPolicyForLayer
import com.rc.android.state.RcViewModel
import com.rc.android.state.RemoteKeyFilterBridge
import com.rc.android.ui.CreateVirtualDisplayOverlay
import com.rc.android.ui.DevicesScreen
import com.rc.android.ui.FloatingGlass
import com.rc.android.ui.FullscreenScreen
import com.rc.android.ui.HardwareMouseMapper
import com.rc.android.ui.HardwarePointerSink
import com.rc.android.ui.HardwareTouchpadTracker
import com.rc.android.ui.MouseMotion
import com.rc.android.ui.MouseTextTarget
import com.rc.android.ui.TEXT_POINTER_DURATION_MS
import com.rc.android.ui.isHardwareMouseSource
import com.rc.android.ui.isHardwareTouchpadSource
import com.rc.android.ui.isPeripheralInputDevice
import com.rc.android.ui.isPeripheralKeyboard
import com.rc.android.ui.hardwareWheelDelta
import com.rc.android.ui.HubScreen
import com.rc.android.ui.QrScannerScreen
import com.rc.android.ui.ReleaseNotesOverlay
import com.rc.android.update.ReleaseNotesPayload
import com.rc.android.update.ReleaseNotesStore
import com.rc.android.ui.RcTheme
import com.rc.android.ui.RcThemeColors
import com.rc.android.ui.SettingsScreen
import com.rc.android.ui.FloatingGlass
import com.rc.android.ui.liquidPress
import com.rc.android.ui.resolveRcStrings

class MainActivity : FragmentActivity() {
    private val vm: RcViewModel by viewModels()
    private var hardwareMouseMapper: HardwareMouseMapper? = null
    private var hardwarePointerSink: HardwarePointerSink? = null
    private var fullscreenControlHitTest: ((Offset) -> Boolean)? = null
    private var localMouseGesture = false
    private var nativeMouseActive by mutableStateOf(false)
    private var mouseTextTarget by mutableStateOf<MouseTextTarget?>(null)
    private val mouseMotion = MouseMotion(
        onMove = { x, y -> vm.sendMouseMove(x, y) },
        onButton = { button, down -> vm.sendMouseButton(button, down) },
        onWheel = { delta, horizontal -> vm.sendWheel(delta, horizontal) },
    )
    private val hardwareTouchpad = HardwareTouchpadTracker(
        onMove = { dx, dy ->
            if (hardwarePointerSink?.moveBy(dx.toFloat(), dy.toFloat()) != true) {
                vm.sendMouseDelta(dx, dy)
            }
        },
        onButton = { button, down -> vm.sendMouseButton(button, down) },
        onWheel = { delta, horizontal -> vm.sendWheel(delta, horizontal) },
    )
    private val inputManager by lazy { getSystemService(INPUT_SERVICE) as InputManager }
    private val peripheralDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = refreshPeripheralDevices()
        override fun onInputDeviceRemoved(deviceId: Int) = refreshPeripheralDevices()
        override fun onInputDeviceChanged(deviceId: Int) = refreshPeripheralDevices()
    }
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private var fingerprintUnlockPassword = ""
    private var biometricSavesPassword = false
    private val fingerprintCallback = object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
            if (biometricSavesPassword) {
                vm.completeFingerprintSetup(biometricOk = true)
            } else {
                vm.completeFingerprintUnlock(biometricOk = true, locked = true)
            }
        }

        override fun onAuthenticationFailed() {
            // A single non-matching finger does not end BiometricPrompt:
            // Android keeps it open so the user can retry. Do not discard the
            // pending password here; only onAuthenticationError terminates the
            // setup/unlock attempt.
        }

        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
            if (biometricSavesPassword) {
                vm.completeFingerprintSetup(biometricOk = false)
            } else {
                vm.completeFingerprintUnlock(biometricOk = false, locked = true)
            }
        }
    }

    private fun showFingerprintPrompt(subtitle: String, savesPassword: Boolean = false) {
        val canAuthenticate = BiometricManager.from(this).canAuthenticate(
            BiometricManager.Authenticators.BIOMETRIC_STRONG,
        )
        Log.i(
            "RcFingerprint",
            "show prompt savesPassword=$savesPassword canAuthenticate=$canAuthenticate",
        )
        if (canAuthenticate != BiometricManager.BIOMETRIC_SUCCESS) {
            vm.showToast(com.rc.android.ui.resolveRcStrings(vm.ui.value.appLanguage).fingerprintUnavailable)
            if (savesPassword) vm.completeFingerprintSetup(biometricOk = false)
            else vm.completeFingerprintUnlock(biometricOk = false, locked = true)
            return
        }
        biometricSavesPassword = savesPassword
        val prompt = BiometricPrompt(
            this,
            ContextCompat.getMainExecutor(this),
            fingerprintCallback,
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(
                com.rc.android.ui.resolveRcStrings(vm.ui.value.appLanguage).fingerprintUnlockTitle,
            )
            .setSubtitle(subtitle)
            .setNegativeButtonText(getString(android.R.string.cancel))
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .build()
        prompt.authenticate(info)
    }

    @OptIn(ExperimentalAnimationApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT,
            ),
            navigationBarStyle = SystemBarStyle.auto(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT,
            ),
        )
        vm.ensureInitialized(this)
        RemoteKeyFilterBridge.handler = { event -> handleFullscreenHardwareKey(event) }
        // The "正在控制 X" notification (its 断开 button) needs this on Android 13+.
        vm.askNotificationPermission = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        setContent {
            val state by vm.ui.collectAsState()
            val updater = remember { vm.updater(this@MainActivity) }
            val updatePhase by updater.phase.collectAsState()
            // Passed down as State and read only where shown, so 4 Hz updates skip this tree.
            val liveStats = vm.liveStats.collectAsState()
            var settingsOpen by remember { mutableStateOf(false) }
            var qrScannerOpen by remember { mutableStateOf(false) }
            var openAddSheetTrigger by remember { mutableIntStateOf(0) }
            var postUpdateNotes by remember { mutableStateOf<ReleaseNotesPayload?>(null) }
            var manualReleaseNotes by remember { mutableStateOf<ReleaseNotesPayload?>(null) }
            val config = LocalConfiguration.current
            val systemDark = isSystemInDarkTheme()
            val isDark = when (state.themeMode) {
                ThemeMode.Light -> false
                ThemeMode.Dark -> true
                ThemeMode.System -> systemDark
            }
            val strings = remember(state.appLanguage, config) { resolveRcStrings(state.appLanguage) }
            LaunchedEffect(Unit) {
                postUpdateNotes = ReleaseNotesStore.pendingOnLaunch(
                    context = this@MainActivity,
                    currentVersion = updater.currentVersion,
                    currentCode = updater.currentCode,
                    isEn = strings.isEn,
                )
            }
            var fullscreenMenuOpen by remember { mutableStateOf(false) }
            var exitConfirmationOpen by remember { mutableStateOf(false) }
            var lastHubBackMs by remember { mutableLongStateOf(0L) }
            val sessionLiveForExit = state.sessionPhase == SessionPhase.Connecting ||
                state.sessionPhase == SessionPhase.WaitingConsent ||
                state.sessionPhase == SessionPhase.Connected ||
                state.sessionPhase == SessionPhase.Paused
            LaunchedEffect(state.layer, state.sessionPhase) {
                if (state.layer == AppLayer.Devices) exitConfirmationOpen = false
                RemoteKeyFilterBridge.fullscreenActive = state.layer == AppLayer.Fullscreen &&
                    sessionLiveForExit
            }

            LaunchedEffect(state.layer, state.sessionPhase, config.orientation, config.smallestScreenWidthDp, isDark, qrScannerOpen) {
                requestedOrientation = when (orientationPolicyForLayer(state.layer)) {
                    ScreenOrientationPolicy.FollowDevice ->
                        ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    ScreenOrientationPolicy.Landscape ->
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                }
                applySystemBars(state.layer, isDark || qrScannerOpen)
                if (state.layer != AppLayer.Fullscreen) {
                    mouseMotion.reset()
                    localMouseGesture = false
                    nativeMouseActive = false
                    hardwareTouchpad.reset()
                    mouseTextTarget = null
                }
                if (state.layer != AppLayer.Fullscreen) {
                    fullscreenMenuOpen = false
                }
                val liveSession = state.sessionPhase == SessionPhase.Connecting ||
                    state.sessionPhase == SessionPhase.WaitingConsent ||
                    state.sessionPhase == SessionPhase.Connected ||
                    state.sessionPhase == SessionPhase.Paused
                if (state.layer != AppLayer.Devices && liveSession) {
                    val (screenWidth, screenHeight) = currentScreenPixels()
                    vm.updatePhoneDisplaySpec(screenWidth, screenHeight, currentScreenHz())
                }
                if (state.layer != AppLayer.Devices && liveSession) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }

            BackHandler(enabled = state.layer != AppLayer.Devices) {
                when (state.layer) {
                    AppLayer.Fullscreen -> {
                        if (fullscreenMenuOpen) {
                            fullscreenMenuOpen = false
                        } else if (exitConfirmationOpen) {
                            exitConfirmationOpen = false
                        } else {
                            exitConfirmationOpen = true
                        }
                    }
                    AppLayer.Hub -> {
                        if (exitConfirmationOpen) {
                            exitConfirmationOpen = false
                        } else if (sessionLiveForExit) {
                            exitConfirmationOpen = true
                        } else {
                            vm.disconnectAndReturnToDevices()
                        }
                    }
                    AppLayer.Devices -> {}
                }
            }

            val activeReleaseNotes = manualReleaseNotes
                ?: postUpdateNotes?.takeIf { state.layer == AppLayer.Devices && !settingsOpen && !qrScannerOpen }

            BackHandler(enabled = activeReleaseNotes != null) {
                if (manualReleaseNotes != null) {
                    manualReleaseNotes = null
                } else {
                    ReleaseNotesStore.markSeen(this@MainActivity, updater.currentCode)
                    postUpdateNotes = null
                }
            }

            BackHandler(enabled = settingsOpen && state.layer == AppLayer.Devices) {
                settingsOpen = false
            }

            BackHandler(enabled = state.createDisplayOpen) {
                vm.dismissCreateVirtualDisplay()
            }

            RcTheme(darkTheme = isDark, strings = strings) {
                val c = RcThemeColors.current
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(c.bg),
                ) {
                    AnimatedContent(
                        targetState = state.layer,
                        transitionSpec = {
                            val forward = targetState.ordinal > initialState.ordinal
                            val enter = fadeIn(tween(190)) + scaleIn(
                                initialScale = if (forward) 0.968f else 1.022f,
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioNoBouncy,
                                    stiffness = Spring.StiffnessMediumLow,
                                ),
                            )
                            val exit = fadeOut(tween(145)) + scaleOut(
                                targetScale = if (forward) 1.022f else 0.972f,
                                animationSpec = tween(145),
                            )
                            enter togetherWith exit
                        },
                        label = "layerTransition",
                    ) { layer ->
                        when (layer) {
                            AppLayer.Devices -> Box(Modifier.fillMaxSize()) {
                                val settingsTransition = updateTransition(settingsOpen, label = "settingsVis")
                                val qrTransition = updateTransition(qrScannerOpen, label = "qrVis")
                                val devicesAnimationsActive =
                                    !(settingsTransition.currentState && settingsTransition.targetState) &&
                                        !(qrTransition.currentState && qrTransition.targetState)
                                DevicesScreen(
                                    state = state,
                                    deviceHomeSnapshots = state.deviceHomeSnapshots,
                                    onOpenSettings = { settingsOpen = true },
                                    onRefreshScan = { vm.triggerScan(this@MainActivity) },
                                    onPasteCode = { vm.pasteCode(it) },
                                    onClearPasteFeedback = { vm.clearPasteFeedback() },
                                    onOpenScanner = { qrScannerOpen = true },
                                    openAddSheetTrigger = openAddSheetTrigger,
                                    animationsActive = devicesAnimationsActive,
                                    onSelectDevice = { dev ->
                                        val (w, h) = currentScreenPixels()
                                        vm.connectToDevice(dev, w, h, currentScreenHz())
                                    },
                                    onRememberDevice = { vm.rememberDevice(it.id) },
                                    onAgreeRemember = { vm.agreeRemember(it.id) },
                                    onRefuseRemember = { vm.refuseRemember(it.id) },
                                    onCancelRemember = { vm.cancelRemember(it.id) },
                                    onForgetDevice = { vm.forgetDevice(it.id) },
                                    onRenameDevice = { dev, alias -> vm.renameDevice(dev.id, alias) },
                                    onSetDeviceUnlockPassword = { dev, password ->
                                        vm.beginFingerprintSetup(dev.id, password)
                                    },
                                    onClearDeviceUnlockPassword = { vm.clearFingerprintUnlock(it.id) },
                                    onRetryDevice = {
                                        vm.retryDevice(it.id)
                                        vm.showToast(strings.toastRechecking)
                                    },
                                )
                                settingsTransition.AnimatedVisibility(
                                    visible = { it },
                                    enter = fadeIn(tween(180)) + slideInHorizontally(tween(240)) { it / 3 },
                                    exit = fadeOut(tween(150)) + slideOutHorizontally(tween(200)) { it / 3 },
                                ) {
                                    SettingsScreen(
                                        localDeviceId = state.localDeviceId,
                                        customName = state.customName,
                                        modelName = state.modelName,
                                        maxNameLen = RcViewModel.MAX_NAME_LEN,
                                        onSetName = { vm.setDeviceName(it) },
                                        themeMode = state.themeMode,
                                        onSetThemeMode = { vm.setThemeMode(it) },
                                        appLanguage = state.appLanguage,
                                        onSetAppLanguage = { vm.setAppLanguage(it) },
                                        ownRelays = state.ownRelays,
                                        onSetPrimaryRelay = { vm.setPrimaryRelay(it) },
                                        networkCheck = state.networkCheck,
                                        onRunNetworkCheck = { vm.runNetworkCheck(this@MainActivity, BuildConfig.VERSION_NAME) },
                                        onCopyNetworkReport = { vm.copyNetworkReport(this@MainActivity) },
                                        privacyScreenEnabled = state.privacyScreenEnabled,
                                        onSetPrivacyScreenEnabled = { vm.setPrivacyScreenEnabled(it) },
                                        lockOnDisconnectEnabled = state.lockOnDisconnectEnabled,
                                        onSetLockOnDisconnectEnabled = { vm.setLockOnDisconnectEnabled(it) },
                                        version = updater.currentVersion,
                                        update = updatePhase,
                                        onCheckUpdate = { updater.check() },
                                        onUpdateNow = { updater.update() },
                                        onRetryUpdate = { updater.retry() },
                                        onInstall = { updater.install() },
                                        onOpenReleaseNotes = {
                                            manualReleaseNotes = ReleaseNotesStore.currentNotes(
                                                context = this@MainActivity,
                                                currentVersion = updater.currentVersion,
                                                currentCode = updater.currentCode,
                                                isEn = strings.isEn,
                                            )
                                        },
                                        onBack = { settingsOpen = false },
                                    )
                                }
                                qrTransition.AnimatedVisibility(
                                    visible = { it },
                                    enter = fadeIn(tween(200)),
                                    exit = fadeOut(tween(160)),
                                ) {
                                    QrScannerScreen(
                                        onDecodedCode = { code ->
                                            qrScannerOpen = false
                                            vm.pasteCode(code, showToastResult = true)
                                        },
                                        onSwitchToPaste = {
                                            qrScannerOpen = false
                                            openAddSheetTrigger += 1
                                        },
                                        onClose = { qrScannerOpen = false },
                                    )
                                }
                            }

                            AppLayer.Hub -> {
                                HubScreen(
                                    state = state,
                                    liveStats = liveStats,
                                    onBackToDevices = {
                                        if (sessionLiveForExit) exitConfirmationOpen = true
                                        else vm.disconnectAndReturnToDevices()
                                    },
                                    onEnterFullscreen = { vm.enterFullscreen() },
                                    onFocusWindow = { vm.focusWindow(it) },
                                    onMoveWindowToMonitor = { win, mon -> vm.moveWindowToMonitor(win, mon) },
                                    onSelectMonitor = { vm.selectMonitor(it) },
                                    onOpenCreateVirtualDisplay = { vm.openCreateVirtualDisplay(forNoDisplay = false) },
                                    onCloseVirtualDisplay = { vm.closeVirtualDisplay(it) },
                                    onInstallVirtualDisplayDriver = { vm.installVirtualDisplayDriver() },
                                    onReconnect = {
                                        val (w, h) = currentScreenPixels()
                                        vm.reconnectActive(w, h, currentScreenHz())
                                    },
                                    onSurfaceReady = { vm.attachSurface(it) },
                                    onSurfaceDestroyed = { vm.detachSurface(it) },
                                )
                            }

                            AppLayer.Fullscreen -> {
                                val hostCursor = vm.hostCursor.collectAsState()
                                FullscreenScreen(
                                    state = state,
                                    liveStats = liveStats,
                                    hostCursor = hostCursor,
                                    menuExpanded = fullscreenMenuOpen,
                                    onMenuExpandedChange = { fullscreenMenuOpen = it },
                                    onReturnToHub = { vm.returnToHub() },
                                    onDisconnect = { vm.disconnectAndReturnToDevices() },
                                    onSetTouchMode = { vm.setTouchMode(it) },
                                    onUpdateQuality = { vm.setQuality(it) },
                                    onToggleAudioEnabled = { vm.toggleAudioEnabled() },
                                    onSetAudioVolume = { vol, commit -> vm.setAudioVolume(vol, commit) },
                                    onToggleHostAudioMute = { vm.toggleHostAudioMute() },
                                    onSetHostAudioVolume = { vol, commit -> vm.setHostAudioVolume(vol, commit) },
                                    onSetAudioLossless = { vm.setAudioLossless(it) },
                                    onSetAudioChannels = { vm.setAudioChannels(it) },
                                    onSelectMonitor = { vm.selectMonitor(it) },
                                    onOpenCreateVirtualDisplay = { vm.openCreateVirtualDisplay(forNoDisplay = false) },
                                    onCloseVirtualDisplay = { vm.closeVirtualDisplay(it) },
                                    onInstallVirtualDisplayDriver = { vm.installVirtualDisplayDriver() },
                                    onTogglePrivacyScreen = { vm.togglePrivacyScreen() },
                                    onToggleAutoPrivacy = { vm.toggleAutoPrivacy() },
                                    onToggleLockOnDisconnect = { vm.toggleLockOnDisconnect() },
                                    onMouseMove = { x, y -> vm.sendMouseMove(x, y) },
                                    onMouseButton = { b, d -> vm.sendMouseButton(b, d) },
                                    onRegisterHardwareMouseMapper = { hardwareMouseMapper = it },
                                    onRegisterHardwarePointerSink = { hardwarePointerSink = it },
                                    onRegisterControlHitTest = { fullscreenControlHitTest = it },
                                    onPen = { phase, x, y, p, tx, ty, fl -> vm.sendPen(phase, x, y, p, tx, ty, fl) },
                                    onWheel = { d, h -> vm.sendWheel(d, h) },
                                    onExternalPointerEvent = { event -> handleFullscreenExternalMouse(event) },
                                    mouseTextTarget = mouseTextTarget,
                                    onExternalKeyEvent = { event -> handleFullscreenHardwareKey(event) },
                                    onOpenSystemKeyFilterSettings = {
                                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                    },
                                    externalMouseAvailable = state.externalMouseAvailable,
                                    nativeMouseActive = nativeMouseActive,
                                    onSendText = { vm.sendText(it) },
                                    onSendKey = { scan, down -> vm.sendKey(scan, down) },
                                    onTapKey = { vm.tapKey(it) },
                                    onTapChord = { m, k -> vm.tapChord(m, k) },
                                    onShowToast = { vm.showToast(it) },
                                    onSurfaceReady = { vm.attachSurface(it) },
                                    onSurfaceDestroyed = { vm.detachSurface(it) },
                                )
                            }
                        }
                    }

                    if (exitConfirmationOpen && state.layer != AppLayer.Devices) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color(0x99000000))
                                .clickable(
                                    interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                                    indication = null,
                                ) { exitConfirmationOpen = false },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 24.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                FloatingGlass(
                                    cornerRadius = 18.dp,
                                    darkOverlay = true,
                                    modifier = Modifier
                                        .widthIn(max = 340.dp)
                                        .fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(20.dp),
                                        verticalArrangement = Arrangement.spacedBy(14.dp),
                                    ) {
                                        Text(strings.exitRemoteTitle, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                                        Text(strings.exitRemoteMessage, color = Color(0xFFE7E7EC), fontSize = 14.sp)
                                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                            OutlinedButton(
                                                onClick = {
                                                    exitConfirmationOpen = false
                                                    vm.temporarilyLeaveSession()
                                                },
                                                modifier = Modifier.weight(1f),
                                            ) {
                                                Text(strings.exitRemoteStay)
                                            }
                                            Button(
                                                onClick = {
                                                    exitConfirmationOpen = false
                                                    vm.disconnectAndReturnToDevices()
                                                },
                                                modifier = Modifier.weight(1f),
                                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F)),
                                            ) {
                                                Text(strings.exitRemoteLeave)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (state.fingerprintUnlockPrompt && state.layer != AppLayer.Devices) {
                        val s = strings
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color(0x99000000)),
                            contentAlignment = Alignment.Center,
                        ) {
                            FloatingGlass(
                                cornerRadius = 18.dp,
                                darkOverlay = true,
                                modifier = Modifier.padding(24.dp),
                            ) {
                                Column(
                                    modifier = Modifier.padding(20.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Text(s.fingerprintUnlockTitle, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                                    Text(s.fingerprintUnlockMessage, color = Color(0xFFE7E7EC), fontSize = 14.sp)
                                    TextField(
                                        value = fingerprintUnlockPassword,
                                        onValueChange = { fingerprintUnlockPassword = it },
                                        label = { Text(s.fingerprintPasswordHint) },
                                        singleLine = true,
                                        visualTransformation = PasswordVisualTransformation(),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        OutlinedButton(
                                            onClick = {
                                                fingerprintUnlockPassword = ""
                                                vm.dismissFingerprintUnlockPrompt()
                                            },
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Text(s.fingerprintSkip)
                                        }
                                        Button(
                                            onClick = {
                                                val password = fingerprintUnlockPassword
                                                fingerprintUnlockPassword = ""
                                                vm.enableFingerprintUnlock(password)
                                            },
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Text(s.fingerprintEnable)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (state.fingerprintSetupRequest > 0L) {
                        LaunchedEffect(state.fingerprintSetupRequest) {
                            showFingerprintPrompt(
                                com.rc.android.ui.resolveRcStrings(state.appLanguage).fingerprintSavePrompt,
                                savesPassword = true,
                            )
                        }
                    }

                    if (state.fingerprintUnlockEnabled && state.fingerprintPasswordReady &&
                        state.hintCode == HINT_LOCKED && state.layer != AppLayer.Devices
                    ) {
                        LaunchedEffect(state.hintCode, state.activeDevice?.id) {
                            showFingerprintPrompt(
                                com.rc.android.ui.resolveRcStrings(state.appLanguage).fingerprintPrompt,
                            )
                        }
                    }

                    val incomingAsk = if (state.layer != AppLayer.Devices) {
                        state.devices.firstOrNull { it.ask == "in" }
                    } else {
                        null
                    }
                    AnimatedVisibility(
                        visible = incomingAsk != null,
                        enter = fadeIn(tween(180)) + slideInVertically(initialOffsetY = { -it / 2 }),
                        exit = fadeOut(tween(150)) + slideOutVertically(targetOffsetY = { -it / 2 }),
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .statusBarsPadding()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        val req = incomingAsk
                        if (req != null) {
                            val isFull = state.layer == AppLayer.Fullscreen
                            FloatingGlass(
                                cornerRadius = 22.dp,
                                darkOverlay = isFull,
                                elevation = 14.dp,
                                modifier = Modifier.widthIn(max = 420.dp),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 15.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    androidx.compose.foundation.layout.Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = strings.incomingAskTitle(req.name),
                                            color = if (isFull) Color.White else c.label,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = strings.incomingAskSubtitle,
                                            color = if (isFull) Color(0xA8EBEBF5) else c.label2,
                                            fontSize = 11.5.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(if (isFull) Color(0x24FFFFFF) else c.bgField)
                                            .liquidPress(pressedScale = 0.94f) { vm.refuseRemember(req.id) }
                                            .padding(horizontal = 11.dp, vertical = 6.dp),
                                    ) {
                                        Text(
                                            text = strings.btnRefuse,
                                            color = if (isFull) Color.White else c.label,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(if (isFull) Color(0xFFF5F5F7) else c.accent)
                                            .liquidPress(pressedScale = 0.94f) { vm.agreeRemember(req.id) }
                                            .padding(horizontal = 11.dp, vertical = 6.dp),
                                    ) {
                                        Text(
                                            text = strings.btnAgree,
                                            color = if (isFull) Color(0xFF141519) else c.onPrimary,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    CreateVirtualDisplayOverlay(
                        visible = state.createDisplayOpen && state.layer != AppLayer.Devices,
                        forNoDisplay = state.createDisplayForNoDisplay,
                        vdriverStatus = state.vdriverStatus,
                        vdriverError = state.vdriverError,
                        virtualCount = state.monitors.count { it.isVirtual },
                        phoneSpec = state.phoneSpec,
                        pref = state.vdisplayPref,
                        onDismiss = { vm.dismissCreateVirtualDisplay() },
                        onInstallDriver = { vm.installVirtualDisplayDriver() },
                        onCreate = { autoMode, w, h, hz ->
                            vm.createVirtualDisplay(autoMode, w, h, hz)
                        },
                    )

                    ReleaseNotesOverlay(
                        payload = activeReleaseNotes,
                        onDismiss = {
                            if (manualReleaseNotes != null) {
                                manualReleaseNotes = null
                            } else {
                                ReleaseNotesStore.markSeen(this@MainActivity, updater.currentCode)
                                postUpdateNotes = null
                            }
                        },
                    )

                    // Floating Liquid Glass Toast
                    AnimatedVisibility(
                        visible = state.toastMessage != null,
                        enter = fadeIn(tween(160)) + slideInVertically(
                            initialOffsetY = { it / 2 },
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioNoBouncy,
                                stiffness = Spring.StiffnessMedium,
                            ),
                        ),
                        exit = fadeOut(tween(140)) + slideOutVertically(targetOffsetY = { it / 2 }),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .navigationBarsPadding()
                            .padding(bottom = 26.dp),
                    ) {
                        FloatingGlass(
                            cornerRadius = 999.dp,
                            darkOverlay = false,
                            elevation = 10.dp,
                        ) {
                            Text(
                                text = state.toastMessage.orEmpty(),
                                color = c.label,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                            )
                        }
                    }
                }
            }
        }
    }

    private fun isNightMode(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun isEffectiveDark(): Boolean = when (vm.ui.value.themeMode) {
        ThemeMode.Light -> false
        ThemeMode.Dark -> true
        ThemeMode.System -> isNightMode()
    }

    override fun onResume() {
        super.onResume()
        vm.expireTemporaryLeaveIfDue()
        // Also scans the LAN; computers waiting out a redial backoff are tried now.
        vm.onForeground(this)
        inputManager.registerInputDeviceListener(peripheralDeviceListener, null)
        refreshPeripheralDevices()
        applySystemBars(vm.ui.value.layer, isEffectiveDark())
    }

    override fun onDestroy() {
        RemoteKeyFilterBridge.fullscreenActive = false
        if (RemoteKeyFilterBridge.handler != null) {
            RemoteKeyFilterBridge.handler = null
        }
        super.onDestroy()
    }

    override fun onPause() {
        inputManager.unregisterInputDeviceListener(peripheralDeviceListener)
        super.onPause()
        if (!isChangingConfigurations) vm.onGamepadPause()
    }

    private fun refreshPeripheralDevices() {
        var mouse = false
        var touchpad = false
        var keyboard = false
        for (id in inputManager.inputDeviceIds) {
            val device = inputManager.getInputDevice(id) ?: continue
            val hasAlphabeticKeys = device.hasKeys(KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_SPACE).all { it }
            if (!isPeripheralInputDevice(device.name, device.sources, device.isVirtual, id, hasAlphabeticKeys)) continue
            mouse = mouse || isHardwareMouseSource(device.sources)
            touchpad = touchpad || isHardwareTouchpadSource(device.sources)
            keyboard = keyboard || isPeripheralKeyboard(device.name, device.sources, device.isVirtual, id, hasAlphabeticKeys)
        }
        vm.onExternalInputAvailabilityChanged(mouse, touchpad, keyboard)
    }

    override fun onStop() {
        super.onStop()
        // Left the screen or the screen went off (not a rotation): the computer
        // pauses the picture, and after 3 minutes the session ends.
        if (!isChangingConfigurations) vm.onBackground()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applySystemBars(vm.ui.value.layer, isEffectiveDark())
        } else {
            mouseMotion.reset()
            localMouseGesture = false
            hardwareTouchpad.reset()
            mouseTextTarget = null
            vm.releaseAllInput()
        }
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (vm.handleGamepadMotionEvent(ev)) {
            return true
        }
        if (handleFullscreenExternalMouse(ev)) return true
        if (vm.ui.value.layer == AppLayer.Fullscreen && ev.isFromSource(InputDevice.SOURCE_TOUCHPAD)) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {
                    handleHardwareTouchpad(ev)
                    return true
                }
                MotionEvent.ACTION_SCROLL -> {
                    val vertical = hardwareWheelDelta(ev.getAxisValue(MotionEvent.AXIS_VSCROLL))
                    val horizontal = hardwareWheelDelta(ev.getAxisValue(MotionEvent.AXIS_HSCROLL))
                    if (vertical != 0) vm.sendWheel(vertical)
                    if (horizontal != 0) vm.sendWheel(horizontal, horizontal = true)
                    return true
                }
            }
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    private fun handleFullscreenExternalMouse(ev: MotionEvent): Boolean {
        if (vm.ui.value.layer != AppLayer.Fullscreen ||
            !ev.isFromSource(InputDevice.SOURCE_MOUSE)
        ) return false

        val action = ev.actionMasked
        if (action != MotionEvent.ACTION_HOVER_EXIT && action != MotionEvent.ACTION_CANCEL) nativeMouseActive = true
        val local = Offset(ev.rawX, ev.rawY)
        if (action == MotionEvent.ACTION_DOWN) {
            localMouseGesture = !mouseMotion.hasRemoteButtons && fullscreenControlHitTest?.invoke(local) == true
        }
        if (localMouseGesture) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) localMouseGesture = false
            return false
        }
        if (!mouseMotion.hasRemoteButtons && fullscreenControlHitTest?.invoke(local) == true) return false
        val textTarget = mouseTextTarget
        if (action == MotionEvent.ACTION_HOVER_EXIT || action == MotionEvent.ACTION_SCROLL ||
            (textTarget != null && (action == MotionEvent.ACTION_HOVER_MOVE || action == MotionEvent.ACTION_MOVE) &&
                (local - textTarget.local).getDistanceSquared() > 16f)
        ) {
            mouseTextTarget = null
        }
        when (action) {
            MotionEvent.ACTION_CANCEL -> {
                mouseMotion.reset()
                mouseTextTarget = null
                vm.releaseAllInput()
                return true
            }
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_BUTTON_PRESS,
            MotionEvent.ACTION_BUTTON_RELEASE,
            MotionEvent.ACTION_HOVER_MOVE,
            MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_SCROLL,
            -> {
                val scroll = action == MotionEvent.ACTION_SCROLL
                val press = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_BUTTON_PRESS
                val primary = if (ev.actionButton != 0) ev.actionButton == MotionEvent.BUTTON_PRIMARY
                    else ev.buttonState == 0 || ev.buttonState == MotionEvent.BUTTON_PRIMARY
                if (press) mouseTextTarget = null
                // Upstream: record secondary/forward button timings so the VM's
                // back/forward dedup (ExternalMouseState) keeps working.
                if (action == MotionEvent.ACTION_BUTTON_PRESS || action == MotionEvent.ACTION_BUTTON_RELEASE) {
                    val btn = ev.actionButton
                    val now = SystemClock.uptimeMillis()
                    if (btn == MotionEvent.BUTTON_SECONDARY || btn == MotionEvent.BUTTON_BACK) {
                        vm.recordMouseSecondaryOrBackMotion(now)
                    } else if (btn == MotionEvent.BUTTON_FORWARD) {
                        vm.recordMouseForwardMotion(now)
                    }
                }
                mouseMotion.handle(
                    action = action,
                    buttonState = ev.buttonState,
                    actionButton = ev.actionButton,
                    vertical = if (scroll) hardwareWheelDelta(ev.getAxisValue(MotionEvent.AXIS_VSCROLL)) else 0,
                    horizontal = if (scroll) hardwareWheelDelta(ev.getAxisValue(MotionEvent.AXIS_HSCROLL)) else 0,
                ) { clampToStream ->
                    hardwareMouseMapper?.invoke(local.x, local.y, clampToStream)?.also { (x, y) ->
                        if (press && primary) {
                            mouseTextTarget = MouseTextTarget(local, Offset(x, y), SystemClock.uptimeMillis() + TEXT_POINTER_DURATION_MS)
                        }
                    }
                }
                return true
            }
        }
        return false
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && ev.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) {
            nativeMouseActive = false
        }
        if (vm.ui.value.layer == AppLayer.Fullscreen &&
            ev.isFromSource(InputDevice.SOURCE_TOUCHPAD)
        ) {
            handleHardwareTouchpad(ev)
            return true
        }
        if (handleFullscreenExternalMouse(ev)) return true
        return super.dispatchTouchEvent(ev)
    }

    private fun handleHardwareTouchpad(ev: MotionEvent) {
        nativeMouseActive = false
        var totalX = 0f
        var totalY = 0f
        var sampled = 0
        for (index in 0 until ev.pointerCount) {
            if (ev.actionMasked == MotionEvent.ACTION_POINTER_UP && index == ev.actionIndex) continue
            totalX += ev.getX(index)
            totalY += ev.getY(index)
            sampled++
        }
        hardwareTouchpad.handle(
            action = ev.actionMasked,
            pointerCount = sampled,
            x = totalX / sampled.coerceAtLeast(1),
            y = totalY / sampled.coerceAtLeast(1),
            buttonState = ev.buttonState,
            actionButton = ev.actionButton,
            nowMs = ev.eventTime,
        )
        if (ev.actionMasked == MotionEvent.ACTION_CANCEL) vm.releaseAllInput()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (vm.handleGamepadKeyEvent(event)) {
            return true
        }
        val layer = vm.ui.value.layer
        if (layer == AppLayer.Fullscreen && event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode in setOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_TAB)
        ) mouseTextTarget = null
        if (layer == AppLayer.Fullscreen && handleFullscreenHardwareKey(event)) {
            return true
        }
        if (
            layer == AppLayer.Fullscreen &&
            event.isFromSource(InputDevice.SOURCE_MOUSE) &&
            (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP)
        ) {
            val isDown = event.action == KeyEvent.ACTION_DOWN
            val isRepeat = event.repeatCount > 0
            val now = SystemClock.uptimeMillis()
            when (event.keyCode) {
                KeyEvent.KEYCODE_BACK -> return vm.handleMouseBackKey(isDown, isRepeat, now)
                KeyEvent.KEYCODE_FORWARD -> return vm.handleMouseForwardKey(isDown, isRepeat, now)
            }
        }
        val remoteLive = vm.ui.value.activeDevice != null &&
            (vm.ui.value.sessionPhase == SessionPhase.Connected ||
                vm.ui.value.sessionPhase == SessionPhase.Paused)
        // The Meta/Windows key is sometimes stripped of its keyboard source or
        // reports deviceId 0 by Bluetooth stacks. Consume it explicitly before
        // Android's navigation layer sees it, while the video layer owns focus.
        if (forwardWindowsShellKey(event, remoteLive)) {
            return true
        }
        val device = event.device
        if (com.rc.android.ui.shouldForwardHardwareKeyToRemote(
            isFullscreen = layer == AppLayer.Fullscreen,
                editTextFocused = isTextEditorFocused(),
                deviceId = event.deviceId,
                hasDevice = device != null,
                isVirtualDevice = device?.isVirtual ?: true,
                isKeyboardSource = event.isFromSource(InputDevice.SOURCE_KEYBOARD),
                flags = event.flags,
                keyCode = event.keyCode,
            )
        ) {
            val scan = com.rc.android.ui.androidKeyToWindowsScan(event.keyCode)
            if (scan != 0) {
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> {
                        vm.sendKey(scan, true)
                        return true
                    }
                    KeyEvent.ACTION_UP -> {
                        vm.sendKey(scan, false)
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (vm.ui.value.layer == AppLayer.Fullscreen && handleFullscreenHardwareKey(event)) return true
        val remoteLive = vm.ui.value.activeDevice != null &&
            (vm.ui.value.sessionPhase == SessionPhase.Connected ||
                vm.ui.value.sessionPhase == SessionPhase.Paused)
        if (forwardWindowsShellKey(event, remoteLive)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (vm.ui.value.layer == AppLayer.Fullscreen && handleFullscreenHardwareKey(event)) return true
        val remoteLive = vm.ui.value.activeDevice != null &&
            (vm.ui.value.sessionPhase == SessionPhase.Connected ||
                vm.ui.value.sessionPhase == SessionPhase.Paused)
        if (forwardWindowsShellKey(event, remoteLive)) return true
        return super.onKeyUp(keyCode, event)
    }

    override fun onKeyShortcut(keyCode: Int, event: KeyEvent): Boolean {
        if (vm.ui.value.layer == AppLayer.Fullscreen && handleFullscreenHardwareKey(event)) return true
        val remoteLive = vm.ui.value.activeDevice != null &&
            (vm.ui.value.sessionPhase == SessionPhase.Connected ||
                vm.ui.value.sessionPhase == SessionPhase.Paused)
        if (forwardWindowsShellKey(event, remoteLive)) return true
        return super.onKeyShortcut(keyCode, event)
    }

    private fun isTextEditorFocused(): Boolean =
        currentFocus?.onCheckIsTextEditor() == true

    private fun handleFullscreenHardwareKey(event: KeyEvent): Boolean {
        if (vm.ui.value.layer != AppLayer.Fullscreen) return false
        val remoteLive = vm.ui.value.activeDevice != null &&
            (vm.ui.value.sessionPhase == SessionPhase.Connected ||
                vm.ui.value.sessionPhase == SessionPhase.Paused)
        if (!remoteLive) return false
        if (forwardWindowsShellKey(event, remoteLive)) return true
        val device = event.device
        if (!com.rc.android.ui.shouldForwardHardwareKeyToRemote(
                isFullscreen = true,
                editTextFocused = isTextEditorFocused(),
                deviceId = event.deviceId,
                hasDevice = device != null,
                isVirtualDevice = device?.isVirtual ?: true,
                isKeyboardSource = event.isFromSource(InputDevice.SOURCE_KEYBOARD),
                flags = event.flags,
                keyCode = event.keyCode,
            )
        ) return false
        val scan = com.rc.android.ui.androidKeyToWindowsScan(event.keyCode)
        if (scan == 0) return false
        when (event.action) {
            KeyEvent.ACTION_DOWN -> vm.sendKey(scan, true)
            KeyEvent.ACTION_UP -> vm.sendKey(scan, false)
            else -> return false
        }
        return true
    }

    private fun forwardWindowsShellKey(
        event: KeyEvent,
        remoteLive: Boolean,
    ): Boolean {
        if (!remoteLive) return false
        val device = event.device
        // Some Bluetooth stacks strip SOURCE_KEYBOARD from the event, so a
        // non-virtual device is the reliable signal for "this is not the
        // on-screen keyboard". Likewise, do not reject FLAG_SOFT_KEYBOARD
        // here: a few OEM HID stacks tag an external keyboard that way, and
        // a Windows/Meta key cannot come from an ordinary soft keyboard.
        val externalKeyboard = (device != null && !device.isVirtual) || event.deviceId > 0
        val scan = com.rc.android.ui.windowsShellKeyScan(
            event.keyCode,
            event.scanCode,
            externalKeyboard,
        )
        if (scan == 0) return false
        // Keep ordinary hardware typing inside the local draft field, but a
        // Windows key must always belong to the remote desktop. Otherwise a
        // focused Compose/EditText can let Android's dock/navigation handler
        // consume it before the host receives the scan code.
        if (event.action == KeyEvent.ACTION_DOWN) {
            Log.i(
                "RcInput",
                "forward Windows key keyCode=${event.keyCode} scan=${event.scanCode} " +
                    "source=${event.source} flags=${event.flags} " +
                    "device=${device?.name} virtual=${device?.isVirtual} " +
                    "external=$externalKeyboard",
            )
        }
        when (event.action) {
            KeyEvent.ACTION_DOWN -> vm.sendKey(scan, true)
            KeyEvent.ACTION_UP -> vm.sendKey(scan, false)
            else -> return false
        }
        // Some Android builds flash the navigation bar on a Meta key before
        // the app sees it. Keep the current immersive state after forwarding.
        window.decorView.post {
            applySystemBars(vm.ui.value.layer, isEffectiveDark())
        }
        return true
    }

    private fun currentScreenPixels(): Pair<Int, Int> {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun currentScreenHz(): Int {
        val disp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display else null
        val hz = disp?.refreshRate ?: @Suppress("DEPRECATION") windowManager.defaultDisplay?.refreshRate ?: 60f
        return kotlin.math.round(hz).toInt().coerceIn(60, 240)
    }

    private fun applySystemBars(layer: AppLayer, isDark: Boolean) {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        val lightIcons = when (layer) {
            AppLayer.Fullscreen -> false
            else -> !isDark
        }
        controller.isAppearanceLightStatusBars = lightIcons
        controller.isAppearanceLightNavigationBars = lightIcons

        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

        when {
            // Fullscreen on all devices: hide both status & navigation bars
            layer == AppLayer.Fullscreen -> {
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            }
            // Landscape (phones and tablets): vertical space is scarce, so hide the status bar
            isLandscape -> {
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.statusBars())
                controller.show(WindowInsetsCompat.Type.navigationBars())
            }
            // Portrait: show system bars normally
            else -> {
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }
}
