package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.LavaSessionPhase
import com.example.ui.components.LavaVoiceOrb
import com.example.ui.theme.LavaMonoLabelStyle
import com.example.ui.theme.LavaThemeTokens

/**
 * Dedicated LAVA Gemini API Key Setup screen (Step 2 of first-launch onboarding,
 * and also accessible anytime from the navigation drawer).
 *
 * Lets the user enter and save their own Gemini API key on-device to power LAVA's
 * real-time voice conversation, screen vision, and phone control brain.
 */
@Composable
fun ApiKeySetupScreen(
    savedUserApiKey: String,
    isApiKeyConfigured: Boolean,
    isFirstLaunch: Boolean,
    onBack: (() -> Unit)?,
    onSaveAndContinue: (String) -> Unit,
    onSkipForNow: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colorScheme = MaterialTheme.colorScheme
    val extended = LavaThemeTokens.extendedColors
    val context = LocalContext.current

    var keyInput by rememberSaveable(savedUserApiKey) { mutableStateOf(savedUserApiKey) }
    var showKey by rememberSaveable { mutableStateOf(false) }
    var validationError by rememberSaveable { mutableStateOf<String?>(null) }

    val trimmedInput = keyInput.trim()
    val hasEnteredKey = trimmedInput.isNotEmpty()
    val canActivate = hasEnteredKey || isApiKeyConfigured

    fun validateAndSubmit() {
        val candidate = keyInput.trim()
        if (candidate.isEmpty()) {
            if (isApiKeyConfigured) {
                validationError = null
                onSaveAndContinue("")
                return
            }
            validationError = "Please paste your Gemini API key to activate LAVA's AI brain."
            return
        }
        if (candidate.length < 20 || candidate.contains(" ")) {
            validationError = "That doesn't look like a valid Gemini API key. Check for missing characters or spaces."
            return
        }
        validationError = null
        onSaveAndContinue(candidate)
    }

    Box(
        contentAlignment = Alignment.TopCenter,
        modifier = modifier
            .fillMaxSize()
            .background(colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        // Subtle top molten atmospheric illumination matching LAVA identity
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(260.dp)
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            colorScheme.primary.copy(alpha = 0.22f),
                            Color.Transparent,
                        )
                    )
                )
        )

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 640.dp),
        ) {
            // Optional top back row
            if (onBack != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("api_key_setup_back_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                            tint = colorScheme.onBackground,
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (isFirstLaunch) "STEP 2 OF 2 • AI BRAIN" else "GEMINI API KEY",
                        style = LavaMonoLabelStyle.copy(letterSpacing = 2.sp),
                        color = colorScheme.primary,
                    )
                }
            }

            LazyColumn(
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.weight(1f),
            ) {
                item {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        LavaVoiceOrb(
                            phase = if (canActivate) LavaSessionPhase.LISTENING else LavaSessionPhase.IDLE,
                            isSessionActive = canActivate,
                            isMuted = false,
                            micAmplitude = if (canActivate) 0.25f else 0f,
                            speechAmplitude = 0f,
                            onPrimaryTap = {},
                            showScientificGrid = false,
                            modifier = Modifier.size(116.dp),
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "LAVA",
                            style = MaterialTheme.typography.headlineMedium.copy(
                                letterSpacing = 6.sp,
                                fontWeight = FontWeight.Bold,
                            ),
                            color = colorScheme.onBackground,
                        )
                        Text(
                            text = "ACTIVATE GEMINI AI BRAIN",
                            style = LavaMonoLabelStyle.copy(letterSpacing = 2.5.sp),
                            color = colorScheme.primary,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Enter your personal Gemini API key so LAVA can power live voice conversations, understand your screen, and control apps for you.",
                            style = MaterialTheme.typography.bodySmall,
                            color = colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }

                // Primary translucent glass card for API key entry
                item {
                    Surface(
                        shape = RoundedCornerShape(22.dp),
                        color = colorScheme.surfaceContainer.copy(alpha = 0.80f),
                        border = BorderStroke(
                            1.dp,
                            if (isApiKeyConfigured) {
                                extended.liveMint.copy(alpha = 0.45f)
                            } else {
                                colorScheme.primary.copy(alpha = 0.38f)
                            },
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Surface(
                                        shape = CircleShape,
                                        color = colorScheme.primary.copy(alpha = 0.16f),
                                        modifier = Modifier.size(36.dp),
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(
                                                imageVector = Icons.Filled.Key,
                                                contentDescription = null,
                                                tint = colorScheme.primary,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    }
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Text(
                                        text = "Gemini API Key",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = colorScheme.onSurface,
                                    )
                                }

                                Surface(
                                    shape = CircleShape,
                                    color = if (isApiKeyConfigured) {
                                        extended.liveMintContainer
                                    } else {
                                        extended.bargeInContainer
                                    },
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                    ) {
                                        if (isApiKeyConfigured) {
                                            Icon(
                                                imageVector = Icons.Filled.CheckCircle,
                                                contentDescription = null,
                                                tint = extended.liveMint,
                                                modifier = Modifier.size(12.dp),
                                            )
                                            Spacer(modifier = Modifier.width(4.dp))
                                        }
                                        Text(
                                            text = if (isApiKeyConfigured) "READY" else "REQUIRED",
                                            style = LavaMonoLabelStyle,
                                            color = if (isApiKeyConfigured) {
                                                extended.liveMint
                                            } else {
                                                extended.bargeInAmber
                                            },
                                        )
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(14.dp))

                            OutlinedTextField(
                                value = keyInput,
                                onValueChange = {
                                    keyInput = it
                                    if (validationError != null) validationError = null
                                },
                                label = { Text("Paste Gemini API Key (AIza...)") },
                                placeholder = { Text("AIzaSy...") },
                                singleLine = true,
                                isError = validationError != null,
                                visualTransformation = if (showKey) {
                                    VisualTransformation.None
                                } else {
                                    PasswordVisualTransformation()
                                },
                                trailingIcon = {
                                    IconButton(
                                        onClick = { showKey = !showKey },
                                        modifier = Modifier
                                            .size(48.dp)
                                            .testTag("toggle_api_key_visibility_button"),
                                    ) {
                                        Icon(
                                            imageVector = if (showKey) {
                                                Icons.Filled.VisibilityOff
                                            } else {
                                                Icons.Filled.Visibility
                                            },
                                            contentDescription = if (showKey) {
                                                "Hide Gemini API key"
                                            } else {
                                                "Show Gemini API key"
                                            },
                                            tint = colorScheme.onSurfaceVariant,
                                        )
                                    }
                                },
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Password,
                                    imeAction = ImeAction.Done,
                                    autoCorrectEnabled = false,
                                ),
                                keyboardActions = KeyboardActions(
                                    onDone = { validateAndSubmit() }
                                ),
                                shape = RoundedCornerShape(14.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedContainerColor = colorScheme.surfaceContainerLowest,
                                    unfocusedContainerColor = colorScheme.surfaceContainerLowest,
                                    focusedBorderColor = colorScheme.primary,
                                    unfocusedBorderColor = colorScheme.outline,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("gemini_api_key_input"),
                            )

                            if (validationError != null) {
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = validationError.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = extended.restrictedRose,
                                )
                            } else if (isApiKeyConfigured && savedUserApiKey.isEmpty() && !hasEnteredKey) {
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = "A built-in Gemini key is already active. You can continue directly or enter your own key to override it.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = extended.liveMint,
                                )
                            }

                            Spacer(modifier = Modifier.height(12.dp))

                            OutlinedButton(
                                onClick = {
                                    try {
                                        val intent = Intent(
                                            Intent.ACTION_VIEW,
                                            Uri.parse("https://aistudio.google.com/apikey")
                                        ).apply {
                                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        }
                                        context.startActivity(intent)
                                    } catch (_: Exception) {
                                    }
                                },
                                border = BorderStroke(1.dp, colorScheme.primary.copy(alpha = 0.45f)),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("get_gemini_api_key_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                    contentDescription = null,
                                    tint = colorScheme.primary,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "Get Free API Key from Google AI Studio",
                                    color = colorScheme.onSurface,
                                )
                            }
                        }
                    }
                }

                // Local storage privacy reassurance card
                item {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = colorScheme.surfaceContainerLow.copy(alpha = 0.85f),
                        border = BorderStroke(1.dp, colorScheme.outline.copy(alpha = 0.40f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            verticalAlignment = Alignment.Top,
                            modifier = Modifier.padding(14.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Lock,
                                contentDescription = null,
                                tint = colorScheme.secondary,
                                modifier = Modifier
                                    .padding(top = 2.dp)
                                    .size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = "Stored Privately on Your Device",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = colorScheme.onSurface,
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = "Your Gemini API key stays locally on this phone and connects directly to Google's Gemini Live API. You can change or remove it anytime from the navigation drawer.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            // Bottom primary activation CTA
            Surface(
                color = colorScheme.background.copy(alpha = 0.94f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                ) {
                    Button(
                        onClick = { validateAndSubmit() },
                        shape = RoundedCornerShape(18.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colorScheme.primary,
                            contentColor = colorScheme.onPrimary,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp)
                            .testTag("save_activate_api_key_button"),
                    ) {
                        Text(
                            text = when {
                                isFirstLaunch && hasEnteredKey -> "Save Key & Activate LAVA"
                                isFirstLaunch -> "Activate LAVA"
                                hasEnteredKey -> "Save Gemini API Key"
                                else -> "Return to LAVA"
                            },
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    }

                    if (isFirstLaunch && onSkipForNow != null && !canActivate) {
                        Spacer(modifier = Modifier.height(4.dp))
                        TextButton(
                            onClick = onSkipForNow,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("skip_api_key_setup_button"),
                        ) {
                            Text(
                                text = "Skip for now (AI brain stays paused)",
                                style = MaterialTheme.typography.bodySmall,
                                color = colorScheme.onSurfaceVariant,
                            )
                        }
                    } else if (!isFirstLaunch && savedUserApiKey.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        TextButton(
                            onClick = {
                                keyInput = ""
                                validationError = null
                                onSaveAndContinue("")
                            },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("clear_saved_api_key_button"),
                        ) {
                            Text(
                                text = "Clear Saved Key",
                                style = MaterialTheme.typography.bodySmall,
                                color = extended.restrictedRose,
                            )
                        }
                    }
                }
            }
        }
    }
}
