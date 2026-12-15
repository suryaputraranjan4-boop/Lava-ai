package com.example

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.ScreenShare
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.model.GoogleConnectorService
import com.example.model.LavaCommand
import com.example.model.PermissionGrantState
import com.example.ui.LavaViewModel
import com.example.ui.screens.ApiKeySetupScreen
import com.example.ui.screens.AppsAndSettingsScreen
import com.example.ui.screens.ConnectorsScreen
import com.example.ui.screens.LavaInitializationView
import com.example.ui.screens.LavaPermissionStates
import com.example.ui.screens.PermissionSetupScreen
import com.example.ui.screens.ScreenControlScreen
import com.example.ui.screens.VoiceStageScreen
import com.example.ui.screens.VoiceStudioScreen
import com.example.ui.theme.LavaMonoLabelStyle
import com.example.ui.theme.LavaTheme
import kotlinx.coroutines.launch

private enum class OnboardingStep {
    PERMISSIONS,
    API_KEY,
    INITIALIZING,
}

private enum class LavaDestination(
    val title: String,
    val icon: ImageVector,
    val testTag: String,
) {
    HOME("LAVA Home", Icons.Filled.GraphicEq, "drawer_item_home"),
    VOICE_STUDIO("Voice Studio", Icons.Filled.RecordVoiceOver, "drawer_item_voice_studio"),
    CONNECTORS("Connectors", Icons.Filled.Cloud, "drawer_item_connectors"),
    SCREEN("Screen & Execution Log", Icons.Filled.ScreenShare, "drawer_item_screen"),
    PERMISSIONS("Permissions Setup", Icons.Filled.Security, "drawer_item_permissions"),
    API_KEY("Gemini API Key", Icons.Filled.Key, "drawer_item_api_key"),
    CONTROL("Audio & Apps", Icons.Filled.Tune, "drawer_item_control"),
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.Transparent.toArgb()),
            navigationBarStyle = SystemBarStyle.dark(Color.Transparent.toArgb()),
        )
        setContent {
            LavaTheme {
                LavaRootApp(activity = this)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LavaRootApp(
    activity: ComponentActivity,
    viewModel: LavaViewModel = viewModel(),
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    var currentDestination by rememberSaveable { mutableStateOf(LavaDestination.HOME) }
    var onboardingStep by rememberSaveable { mutableStateOf(OnboardingStep.PERMISSIONS) }
    var pendingStartSessionAfterMic by rememberSaveable { mutableStateOf(false) }

    // Real Android permission tracking (never simulated or faked)
    var hasMicPermission by rememberSaveable {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var micRequestedBefore by rememberSaveable { mutableStateOf(false) }
    var micAwaitingApproval by rememberSaveable { mutableStateOf(false) }

    var hasNotificationPermission by rememberSaveable {
        mutableStateOf(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
        )
    }
    var notifRequestedBefore by rememberSaveable { mutableStateOf(false) }
    var notifAwaitingApproval by rememberSaveable { mutableStateOf(false) }

    var accessibilityAwaitingApproval by rememberSaveable { mutableStateOf(false) }
    var screenShareAwaitingApproval by rememberSaveable { mutableStateOf(false) }
    var screenShareDeniedOnce by rememberSaveable { mutableStateOf(false) }
    var hasOverlayPermission by rememberSaveable {
        mutableStateOf(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Settings.canDrawOverlays(context)
            } else {
                true
            }
        )
    }
    var overlayAwaitingApproval by rememberSaveable { mutableStateOf(false) }
    var notificationListenerAwaitingApproval by rememberSaveable { mutableStateOf(false) }
    var contactsRequestedBefore by rememberSaveable { mutableStateOf(false) }
    var contactsAwaitingApproval by rememberSaveable { mutableStateOf(false) }
    var calendarRequestedBefore by rememberSaveable { mutableStateOf(false) }
    var calendarAwaitingApproval by rememberSaveable { mutableStateOf(false) }
    var pendingVisualizationAfterShare by rememberSaveable { mutableStateOf(false) }
    var pendingOAuthServiceKey by rememberSaveable { mutableStateOf<String?>(null) }

    // Automatically refresh ALL real Android permission states on ON_RESUME when returning from Settings
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasMicPermission = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                hasNotificationPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) == PackageManager.PERMISSION_GRANTED
                } else {
                    true
                }
                hasOverlayPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    Settings.canDrawOverlays(context)
                } else {
                    true
                }
                viewModel.refreshAllPermissionStatuses()
                accessibilityAwaitingApproval = false
                overlayAwaitingApproval = false
                notificationListenerAwaitingApproval = false
                micAwaitingApproval = false
                notifAwaitingApproval = false
                contactsAwaitingApproval = false
                calendarAwaitingApproval = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Wire in-app PRESS_BACK handling back to LavaSessionController
    DisposableEffect(currentDestination) {
        viewModel.registerLocalBackHandler {
            if (currentDestination != LavaDestination.HOME) {
                currentDestination = LavaDestination.HOME
                true
            } else {
                false
            }
        }
        onDispose { viewModel.registerLocalBackHandler(null) }
    }

    BackHandler(enabled = drawerState.isOpen) {
        scope.launch { drawerState.close() }
    }

    BackHandler(enabled = !drawerState.isOpen && currentDestination != LavaDestination.HOME) {
        currentDestination = LavaDestination.HOME
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = { granted ->
            micAwaitingApproval = false
            micRequestedBefore = true
            hasMicPermission = granted
            if (granted && pendingStartSessionAfterMic) {
                pendingStartSessionAfterMic = false
                viewModel.startSession()
            } else {
                pendingStartSessionAfterMic = false
            }
        }
    )

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = { granted ->
            notifAwaitingApproval = false
            notifRequestedBefore = true
            hasNotificationPermission = granted
        }
    )

    val mediaProjectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
        onResult = { result ->
            screenShareAwaitingApproval = false
            val data = result.data
            if (result.resultCode == Activity.RESULT_OK && data != null) {
                screenShareDeniedOnce = false
                viewModel.startScreenSharing(result.resultCode, data)
                if (pendingVisualizationAfterShare && hasOverlayPermission) {
                    pendingVisualizationAfterShare = false
                    if (viewModel.activateVisualizationOverlay()) {
                        activity.moveTaskToBack(true)
                    }
                } else {
                    pendingVisualizationAfterShare = false
                }
            } else {
                pendingVisualizationAfterShare = false
                screenShareDeniedOnce = true
            }
        }
    )

    val contactsPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = {
            contactsAwaitingApproval = false
            contactsRequestedBefore = true
            viewModel.refreshAllPermissionStatuses()
        }
    )

    val calendarPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
        onResult = {
            calendarAwaitingApproval = false
            calendarRequestedBefore = true
            viewModel.refreshAllPermissionStatuses()
        }
    )

    val storageFolderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
        onResult = { uri ->
            if (uri != null) {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                runCatching {
                    context.contentResolver.takePersistableUriPermission(uri, flags)
                }
                viewModel.onStorageFolderGranted(uri)
            }
        }
    )

    val googleOAuthConsentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult(),
        onResult = { result ->
            val service = pendingOAuthServiceKey?.let { GoogleConnectorService.fromKey(it) }
            pendingOAuthServiceKey = null
            if (service != null) {
                viewModel.handleGoogleOAuthConsentResult(service, result.resultCode, result.data)
            }
        }
    )

    LaunchedEffect(viewModel) {
        viewModel.oauthConsentEvents.collect { consentEvent ->
            pendingOAuthServiceKey = consentEvent.service.key
            runCatching {
                val req = IntentSenderRequest.Builder(consentEvent.intentSender).build()
                googleOAuthConsentLauncher.launch(req)
            }.onFailure {
                pendingOAuthServiceKey = null
                viewModel.handleGoogleOAuthConsentResult(consentEvent.service, Activity.RESULT_CANCELED, null)
            }
        }
    }

    val requestMicPermission: () -> Unit = {
        if (!hasMicPermission) {
            micAwaitingApproval = true
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    val requestNotificationPermission: () -> Unit = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission) {
            notifAwaitingApproval = true
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val openAccessibilitySettings: () -> Unit = {
        accessibilityAwaitingApproval = true
        try {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            accessibilityAwaitingApproval = false
        }
    }

    val openNotificationListenerSettings: () -> Unit = {
        notificationListenerAwaitingApproval = true
        try {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            notificationListenerAwaitingApproval = false
        }
    }

    val requestFolderAccess: () -> Unit = {
        runCatching {
            storageFolderPickerLauncher.launch(null)
        }
    }

    val requestContactsPermission: () -> Unit = {
        if (!uiState.isContactsPermissionGranted) {
            contactsAwaitingApproval = true
            contactsPermissionLauncher.launch(Manifest.permission.READ_CONTACTS)
        }
    }

    val requestCalendarPermission: () -> Unit = {
        if (!uiState.isCalendarPermissionGranted) {
            calendarAwaitingApproval = true
            calendarPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_CALENDAR,
                    Manifest.permission.WRITE_CALENDAR,
                )
            )
        }
    }

    val openAppSettings: () -> Unit = {
        try {
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null)
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
        }
    }

    val openOverlaySettings: () -> Unit = {
        overlayAwaitingApproval = true
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            overlayAwaitingApproval = false
        }
    }

    val requestScreenShare: () -> Unit = {
        screenShareAwaitingApproval = true
        try {
            mediaProjectionLauncher.launch(viewModel.createScreenShareConsentIntent())
        } catch (_: Exception) {
            screenShareAwaitingApproval = false
        }
    }

    val launchOrToggleLiveVisualization: () -> Unit = {
        when {
            uiState.isVisualizationOverlayActive -> {
                viewModel.closeVisualizationOverlay()
            }
            !hasOverlayPermission -> {
                openOverlaySettings()
            }
            !uiState.isScreenSharing -> {
                pendingVisualizationAfterShare = true
                requestScreenShare()
            }
            else -> {
                if (viewModel.activateVisualizationOverlay()) {
                    // Keep the user's underlying app (e.g. Wikipedia/Chrome) visible underneath Lava's overlay.
                    activity.moveTaskToBack(true)
                }
            }
        }
    }

    val startSessionWithPermissions: () -> Unit = {
        if (hasMicPermission) {
            viewModel.startSession()
        } else {
            pendingStartSessionAfterMic = true
            requestMicPermission()
        }
    }

    // Compute exact real Android permission states
    val micState = when {
        hasMicPermission -> PermissionGrantState.GRANTED
        micAwaitingApproval -> PermissionGrantState.AWAITING_APPROVAL
        micRequestedBefore && !ActivityCompat.shouldShowRequestPermissionRationale(
            activity,
            Manifest.permission.RECORD_AUDIO
        ) -> PermissionGrantState.REQUIRES_MANUAL_SETTINGS
        micRequestedBefore -> PermissionGrantState.DENIED
        else -> PermissionGrantState.NOT_REQUESTED
    }

    val notifState = when {
        hasNotificationPermission -> PermissionGrantState.GRANTED
        notifAwaitingApproval -> PermissionGrantState.AWAITING_APPROVAL
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            notifRequestedBefore &&
            !ActivityCompat.shouldShowRequestPermissionRationale(
                activity,
                Manifest.permission.POST_NOTIFICATIONS
            ) -> PermissionGrantState.REQUIRES_MANUAL_SETTINGS
        notifRequestedBefore -> PermissionGrantState.DENIED
        else -> PermissionGrantState.NOT_REQUESTED
    }

    val accessibilityState = when {
        uiState.isAccessibilityEnabled -> PermissionGrantState.GRANTED
        accessibilityAwaitingApproval -> PermissionGrantState.AWAITING_APPROVAL
        else -> PermissionGrantState.REQUIRES_MANUAL_SETTINGS
    }

    val screenShareState = when {
        uiState.isScreenSharing -> PermissionGrantState.GRANTED
        screenShareAwaitingApproval -> PermissionGrantState.AWAITING_APPROVAL
        screenShareDeniedOnce -> PermissionGrantState.DENIED
        else -> PermissionGrantState.NOT_REQUESTED
    }

    val overlayState = when {
        hasOverlayPermission -> PermissionGrantState.GRANTED
        overlayAwaitingApproval -> PermissionGrantState.AWAITING_APPROVAL
        else -> PermissionGrantState.REQUIRES_MANUAL_SETTINGS
    }

    val backgroundState = when {
        hasMicPermission && hasNotificationPermission -> PermissionGrantState.GRANTED
        hasMicPermission && !hasNotificationPermission -> PermissionGrantState.REQUIRES_MANUAL_SETTINGS
        else -> PermissionGrantState.NOT_REQUESTED
    }

    val notificationListenerState = when {
        uiState.isNotificationListenerEnabled -> PermissionGrantState.GRANTED
        notificationListenerAwaitingApproval -> PermissionGrantState.AWAITING_APPROVAL
        else -> PermissionGrantState.REQUIRES_MANUAL_SETTINGS
    }

    val fileAccessState = when {
        uiState.isFileAccessGranted -> PermissionGrantState.GRANTED
        else -> PermissionGrantState.NOT_REQUESTED
    }

    val contactsState = when {
        uiState.isContactsPermissionGranted -> PermissionGrantState.GRANTED
        contactsAwaitingApproval -> PermissionGrantState.AWAITING_APPROVAL
        contactsRequestedBefore && !ActivityCompat.shouldShowRequestPermissionRationale(
            activity,
            Manifest.permission.READ_CONTACTS,
        ) -> PermissionGrantState.REQUIRES_MANUAL_SETTINGS
        contactsRequestedBefore -> PermissionGrantState.DENIED
        else -> PermissionGrantState.NOT_REQUESTED
    }

    val calendarState = when {
        uiState.isCalendarPermissionGranted -> PermissionGrantState.GRANTED
        calendarAwaitingApproval -> PermissionGrantState.AWAITING_APPROVAL
        calendarRequestedBefore && !ActivityCompat.shouldShowRequestPermissionRationale(
            activity,
            Manifest.permission.READ_CALENDAR,
        ) -> PermissionGrantState.REQUIRES_MANUAL_SETTINGS
        calendarRequestedBefore -> PermissionGrantState.DENIED
        else -> PermissionGrantState.NOT_REQUESTED
    }

    val permissionStates = LavaPermissionStates(
        microphone = micState,
        accessibility = accessibilityState,
        screenSharing = screenShareState,
        displayOverlay = overlayState,
        notifications = notifState,
        backgroundService = backgroundState,
        notificationListener = notificationListenerState,
        fileAccess = fileAccessState,
        grantedFoldersCount = uiState.grantedFoldersCount,
        contacts = contactsState,
        calendar = calendarState,
    )

    // Hold blank obsidian frame briefly until DataStore resolves onboarding flag to avoid flash
    if (!uiState.isPreferencesLoaded) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
        )
        return
    }

    // First-Launch Two-Step Setup Flow: Step 1 (Permissions) -> Step 2 (Gemini API Key) -> Initialize
    if (!uiState.preferences.onboardingCompleted) {
        BackHandler(enabled = onboardingStep == OnboardingStep.API_KEY) {
            onboardingStep = OnboardingStep.PERMISSIONS
        }
        AnimatedContent(
            targetState = onboardingStep,
            transitionSpec = {
                val forward = targetState.ordinal >= initialState.ordinal
                val enterSlide = slideInHorizontally(
                    animationSpec = tween(280, easing = FastOutSlowInEasing),
                    initialOffsetX = { fullWidth -> if (forward) fullWidth / 6 else -fullWidth / 6 },
                )
                val exitSlide = slideOutHorizontally(
                    animationSpec = tween(220, easing = FastOutSlowInEasing),
                    targetOffsetX = { fullWidth -> if (forward) -fullWidth / 8 else fullWidth / 8 },
                )
                (fadeIn(tween(260, easing = FastOutSlowInEasing)) + enterSlide) togetherWith
                    (fadeOut(tween(180, easing = FastOutSlowInEasing)) + exitSlide)
            },
            label = "onboarding_step_transition",
        ) { step ->
            when (step) {
                OnboardingStep.PERMISSIONS -> PermissionSetupScreen(
                    states = permissionStates,
                    isFirstLaunch = true,
                    onRequestMicrophone = requestMicPermission,
                    onOpenAccessibilitySettings = openAccessibilitySettings,
                    onRequestScreenSharing = requestScreenShare,
                    onOpenOverlaySettings = openOverlaySettings,
                    onRequestNotifications = requestNotificationPermission,
                    onOpenNotificationListenerSettings = openNotificationListenerSettings,
                    onRequestFolderAccess = requestFolderAccess,
                    onRequestContacts = requestContactsPermission,
                    onRequestCalendar = requestCalendarPermission,
                    onOpenAppSettings = openAppSettings,
                    onFinishSetup = {
                        onboardingStep = OnboardingStep.API_KEY
                    },
                )

                OnboardingStep.API_KEY -> ApiKeySetupScreen(
                    savedUserApiKey = uiState.preferences.customGeminiApiKey,
                    isApiKeyConfigured = uiState.isApiKeyConfigured,
                    isFirstLaunch = true,
                    onBack = { onboardingStep = OnboardingStep.PERMISSIONS },
                    onSaveAndContinue = { enteredKey ->
                        if (enteredKey.isNotEmpty()) {
                            viewModel.saveCustomGeminiApiKey(enteredKey)
                        }
                        onboardingStep = OnboardingStep.INITIALIZING
                    },
                    onSkipForNow = {
                        onboardingStep = OnboardingStep.INITIALIZING
                    },
                )

                OnboardingStep.INITIALIZING -> LavaInitializationView(
                    states = permissionStates,
                    onComplete = {
                        viewModel.setOnboardingCompleted(true)
                        if (hasMicPermission && uiState.isApiKeyConfigured) {
                            viewModel.startSession()
                        }
                    },
                )
            }
        }
        return
    }

    // Main LAVA Navigation Drawer + Cinematic Home / Sub-screens
    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet(
                drawerContainerColor = MaterialTheme.colorScheme.surface,
                drawerContentColor = MaterialTheme.colorScheme.onSurface,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 20.dp),
                ) {
                    Text(
                        text = "LAVA",
                        style = MaterialTheme.typography.headlineMedium.copy(
                            letterSpacing = 6.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "AI ASSISTANT",
                        style = LavaMonoLabelStyle.copy(letterSpacing = 3.sp),
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f))
                    Spacer(modifier = Modifier.height(12.dp))

                    LavaDestination.entries.forEach { destination ->
                        NavigationDrawerItem(
                            label = { Text(destination.title) },
                            selected = currentDestination == destination,
                            onClick = {
                                currentDestination = destination
                                scope.launch { drawerState.close() }
                            },
                            icon = {
                                Icon(
                                    imageVector = destination.icon,
                                    contentDescription = null,
                                )
                            },
                            colors = NavigationDrawerItemDefaults.colors(
                                selectedContainerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                                selectedIconColor = MaterialTheme.colorScheme.primary,
                                selectedTextColor = MaterialTheme.colorScheme.onSurface,
                            ),
                            modifier = Modifier
                                .padding(vertical = 3.dp)
                                .testTag(destination.testTag),
                        )
                    }

                    Spacer(modifier = Modifier.height(6.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))
                    Spacer(modifier = Modifier.height(6.dp))

                    // Live On-Screen Visualization Overlay activator (NOT a separate in-app whiteboard page)
                    NavigationDrawerItem(
                        label = {
                            Text(
                                if (uiState.isVisualizationOverlayActive) {
                                    "Stop Live Visualization"
                                } else {
                                    "Visualization"
                                }
                            )
                        },
                        selected = uiState.isVisualizationOverlayActive,
                        onClick = {
                            scope.launch { drawerState.close() }
                            launchOrToggleLiveVisualization()
                        },
                        icon = {
                            Icon(
                                imageVector = Icons.Filled.Layers,
                                contentDescription = null,
                            )
                        },
                        badge = {
                            Text(
                                text = if (uiState.isVisualizationOverlayActive) "ON" else "LIVE",
                                style = LavaMonoLabelStyle,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        },
                        colors = NavigationDrawerItemDefaults.colors(
                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                            selectedIconColor = MaterialTheme.colorScheme.primary,
                            selectedTextColor = MaterialTheme.colorScheme.onSurface,
                        ),
                        modifier = Modifier
                            .padding(vertical = 3.dp)
                            .testTag("drawer_item_visualization"),
                    )
                }
            }
        },
    ) {
        AnimatedContent(
            targetState = currentDestination,
            transitionSpec = {
                val enteringHome = targetState == LavaDestination.HOME
                val enter = fadeIn(tween(260, easing = FastOutSlowInEasing)) +
                    scaleIn(
                        initialScale = if (enteringHome) 0.985f else 0.975f,
                        animationSpec = tween(260, easing = FastOutSlowInEasing),
                    )
                val exit = fadeOut(tween(180, easing = FastOutSlowInEasing))
                enter togetherWith exit
            },
            label = "main_destination_transition",
        ) { destination ->
            when (destination) {
                LavaDestination.HOME -> VoiceStageScreen(
                    uiState = uiState,
                    onOpenDrawer = { scope.launch { drawerState.open() } },
                    onStartSession = startSessionWithPermissions,
                    onReconnectSession = {
                        if (hasMicPermission) {
                            viewModel.reconnectSession()
                        } else {
                            startSessionWithPermissions()
                        }
                    },
                    onStopSession = viewModel::stopSession,
                    onInterruptNow = viewModel::interruptAssistantNow,
                    onToggleMute = viewModel::toggleMute,
                    onRequestScreenShare = requestScreenShare,
                    onStopScreenShare = viewModel::stopScreenSharing,
                    onToggleLiveVisualization = launchOrToggleLiveVisualization,
                    onSubmitCommand = viewModel::submitTextCommand,
                    onOpenApiKeySetup = { currentDestination = LavaDestination.API_KEY },
                )

                LavaDestination.VOICE_STUDIO -> SecondaryScreenScaffold(
                    title = "Voice Studio",
                    onBack = { currentDestination = LavaDestination.HOME },
                ) { contentModifier ->
                    val onSelectVoiceStable = remember(viewModel) { viewModel::setSelectedVoiceName }
                    val onSelectStyleStable = remember(viewModel) { viewModel::setConversationStyle }
                    val configuredApiKey = remember(uiState.preferences.customGeminiApiKey, uiState.isApiKeyConfigured) {
                        viewModel.getConfiguredApiKey()
                    }
                    VoiceStudioScreen(
                        selectedVoiceName = uiState.preferences.selectedVoiceName,
                        conversationStyle = uiState.preferences.conversationStyle,
                        apiKey = configuredApiKey,
                        onSelectVoice = onSelectVoiceStable,
                        onSelectConversationStyle = onSelectStyleStable,
                        modifier = contentModifier,
                    )
                }

                LavaDestination.CONNECTORS -> SecondaryScreenScaffold(
                    title = "Connectors",
                    onBack = { currentDestination = LavaDestination.HOME },
                ) { contentModifier ->
                    ConnectorsScreen(
                        connectedEmail = uiState.connectedGoogleEmail,
                        serviceStatuses = uiState.googleServiceStatuses,
                        onConnectService = viewModel::connectGoogleService,
                        onDisconnectService = viewModel::disconnectGoogleService,
                        modifier = contentModifier,
                    )
                }

                LavaDestination.PERMISSIONS -> PermissionSetupScreen(
                    states = permissionStates,
                    isFirstLaunch = false,
                    onRequestMicrophone = requestMicPermission,
                    onOpenAccessibilitySettings = openAccessibilitySettings,
                    onRequestScreenSharing = requestScreenShare,
                    onOpenOverlaySettings = openOverlaySettings,
                    onRequestNotifications = requestNotificationPermission,
                    onOpenNotificationListenerSettings = openNotificationListenerSettings,
                    onRequestFolderAccess = requestFolderAccess,
                    onRequestContacts = requestContactsPermission,
                    onRequestCalendar = requestCalendarPermission,
                    onOpenAppSettings = openAppSettings,
                    onFinishSetup = { currentDestination = LavaDestination.HOME },
                )

                LavaDestination.API_KEY -> ApiKeySetupScreen(
                    savedUserApiKey = uiState.preferences.customGeminiApiKey,
                    isApiKeyConfigured = uiState.isApiKeyConfigured,
                    isFirstLaunch = false,
                    onBack = { currentDestination = LavaDestination.HOME },
                    onSaveAndContinue = { enteredKey ->
                        viewModel.saveCustomGeminiApiKey(enteredKey)
                        currentDestination = LavaDestination.HOME
                        if (enteredKey.isNotEmpty() && hasMicPermission && !uiState.isSessionActive) {
                            viewModel.startSession()
                        }
                    },
                )

                LavaDestination.SCREEN -> SecondaryScreenScaffold(
                    title = "Screen & Execution Log",
                    onBack = { currentDestination = LavaDestination.HOME },
                ) { contentModifier ->
                    ScreenControlScreen(
                        uiState = uiState,
                        onRequestScreenShare = requestScreenShare,
                        onStopScreenShare = viewModel::stopScreenSharing,
                        onCaptureFrameNow = viewModel::captureScreenFrameNow,
                        onSetContinuousObserve = viewModel::setContinuousScreenObserve,
                        onExecuteDirectCommand = viewModel::executeDirectCommand,
                        modifier = contentModifier,
                    )
                }

                LavaDestination.CONTROL -> SecondaryScreenScaffold(
                    title = "Audio & Apps",
                    onBack = { currentDestination = LavaDestination.HOME },
                ) { contentModifier ->
                    AppsAndSettingsScreen(
                        uiState = uiState,
                        hasMicPermission = hasMicPermission,
                        hasNotificationPermission = hasNotificationPermission,
                        onRequestMicPermission = requestMicPermission,
                        onRequestNotificationPermission = requestNotificationPermission,
                        onSetLanguageMode = viewModel::setLanguageMode,
                        onSetBargeInSensitivity = viewModel::setBargeInSensitivity,
                        onSetContinuousListening = viewModel::setContinuousListening,
                        onSetVoiceRepliesEnabled = viewModel::setVoiceRepliesEnabled,
                        onSetScreenIntervalMs = viewModel::setScreenIntervalMs,
                        onSetWaitingOperationIntervalMs = viewModel::setWaitingOperationIntervalMs,
                        onRefreshApps = viewModel::refreshInstalledApps,
                        onLaunchApp = { app ->
                            viewModel.executeDirectCommand(
                                LavaCommand.OpenApp(packageName = app.packageName, appLabel = app.label)
                            )
                        },
                        modifier = contentModifier,
                    )
                }
            }
        }
    }

    // Explicit user confirmation dialog for consequential autonomous actions
    val pendingConfirm = uiState.pendingConfirmation
    if (pendingConfirm != null) {
        AlertDialog(
            onDismissRequest = viewModel::rejectPendingConfirmation,
            title = { Text(pendingConfirm.title) },
            text = { Text(pendingConfirm.description) },
            confirmButton = {
                Button(
                    onClick = viewModel::approvePendingConfirmation,
                    modifier = Modifier.testTag("confirm_action_approve"),
                ) {
                    Text(pendingConfirm.confirmLabel)
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = viewModel::rejectPendingConfirmation,
                    modifier = Modifier.testTag("confirm_action_cancel"),
                ) {
                    Text("Cancel")
                }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SecondaryScreenScaffold(
    title: String,
    onBack: () -> Unit,
    content: @Composable (Modifier) -> Unit,
) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(title, style = MaterialTheme.typography.titleLarge) },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("secondary_back_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back to LAVA Home",
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    titleContentColor = MaterialTheme.colorScheme.onBackground,
                ),
            )
        },
    ) { innerPadding ->
        content(Modifier.padding(innerPadding))
    }
}
