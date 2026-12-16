package com.example.control

import com.example.screen.DisplayGeometry
import com.example.screen.PixelBounds
import com.example.screen.ParallelScreenRecognizer
import java.util.Locale

enum class SensitiveGateCategory {
    OTP_VERIFICATION,
    PAYMENT_CHECKOUT,
    PERMISSION_DIALOG,
    NONE,
}

data class SensitiveScreenCheck(
    val isSensitive: Boolean,
    val category: SensitiveGateCategory,
)

data class PreActionValidationRequest(
    val actionLabel: String,
    val pixelX: Int,
    val pixelY: Int,
    val bounds: PixelBounds?,
    val geometry: DisplayGeometry,
    val expectedScreenVersion: Long? = null,
    val actualScreenVersion: Long? = null,
)

data class PreActionValidationResult(
    val allowed: Boolean,
    val reason: String = "",
)

data class PostActionEvaluationResult(
    val verified: Boolean,
    val typedTextVerified: Boolean = false,
    val reason: String = "",
)

object ActionSafetyValidator {

    fun validateBeforeAction(request: PreActionValidationRequest): PreActionValidationResult {
        // 1. Check stale screen version
        if (request.expectedScreenVersion != null && request.actualScreenVersion != null) {
            if (request.actualScreenVersion > request.expectedScreenVersion) {
                return PreActionValidationResult(false, "Stale screen version: expected ${request.expectedScreenVersion}, actual ${request.actualScreenVersion}")
            }
        }

        // 2. Check giant container rejection
        val bounds = request.bounds
        if (bounds != null) {
            val width = bounds.right - bounds.left
            val height = bounds.bottom - bounds.top
            val screenW = request.geometry.widthPx
            val screenH = request.geometry.heightPx
            if (width > screenW * 0.85 && height > screenH * 0.85) {
                return PreActionValidationResult(false, "Rejected giant container bounds ($width x $height)")
            }
        }

        // 3. Out of screen bounds check
        if (request.pixelX < 0 || request.pixelY < 0 || request.pixelX > request.geometry.widthPx || request.pixelY > request.geometry.heightPx) {
            return PreActionValidationResult(false, "Coordinates out of screen bounds (${request.pixelX}, ${request.pixelY})")
        }

        return PreActionValidationResult(true)
    }

    fun detectSensitiveScreen(activePackage: String, visibleTexts: List<String>): SensitiveScreenCheck {
        val joined = visibleTexts.joinToString(" ").lowercase(Locale.US)
        when {
            joined.contains("otp") || joined.contains("verification code") || joined.contains("verify code") -> {
                return SensitiveScreenCheck(true, SensitiveGateCategory.OTP_VERIFICATION)
            }
            joined.contains("pay") || joined.contains("checkout") || joined.contains("payment") || joined.contains("proceed to pay") -> {
                return SensitiveScreenCheck(true, SensitiveGateCategory.PAYMENT_CHECKOUT)
            }
            joined.contains("permission") || joined.contains("allow") || joined.contains("while using the app") -> {
                return SensitiveScreenCheck(true, SensitiveGateCategory.PERMISSION_DIALOG)
            }
        }
        return SensitiveScreenCheck(false, SensitiveGateCategory.NONE)
    }

    fun evaluatePostActionState(
        beforeSnap: ScreenUiSnapshot,
        afterSnap: ScreenUiSnapshot,
        expectedTypedText: String? = null,
    ): PostActionEvaluationResult {
        val screenChanged = beforeSnap.digest != afterSnap.digest || beforeSnap.screenContext != afterSnap.screenContext
        val typedVerified = if (!expectedTypedText.isNullOrBlank()) {
            afterSnap.textPositions.keys.any { text -> text.contains(expectedTypedText, ignoreCase = true) } ||
                afterSnap.screenContext.contains(expectedTypedText, ignoreCase = true)
        } else {
            false
        }

        if (!screenChanged && expectedTypedText == null) {
            return PostActionEvaluationResult(false, false, "UI state unchanged after action execution")
        }

        if (expectedTypedText != null && !typedVerified && !screenChanged) {
            return PostActionEvaluationResult(false, false, "Expected typed text '$expectedTypedText' not verified in UI post-action")
        }

        return PostActionEvaluationResult(true, typedVerified.or(expectedTypedText == null), "Post-action verified successfully")
    }
}

sealed class RecoveryActionDecision {
    data class DismissBlockerAndRetry(val blockerText: String) : RecoveryActionDecision()
    data class ReScanAndRetry(val reason: String) : RecoveryActionDecision()
    data class GiveUp(val reason: String) : RecoveryActionDecision()
}

class ActionRecoveryController(
    private val recognizer: ParallelScreenRecognizer,
    private val maxRecoveryAttempts: Int = 3,
) {

    suspend fun decideRecovery(
        attempt: Int,
        targetQuery: String,
        expectedPackage: String,
        actualPackage: String,
        geometry: DisplayGeometry,
        previousNativeClickUsed: Boolean,
        requiresEditableFocus: Boolean,
        lastFailureReason: String,
        fetchAccessibilityElements: () -> List<UiElementSnapshot>,
        fetchScreenBitmap: () -> android.graphics.Bitmap?,
    ): RecoveryActionDecision {
        if (attempt >= maxRecoveryAttempts) {
            return RecoveryActionDecision.GiveUp("Exceeded maximum recovery attempts ($maxRecoveryAttempts)")
        }

        val a11yElements = fetchAccessibilityElements()
        val blocker = a11yElements.firstOrNull { el ->
            val txt = (el.text ?: el.contentDescription ?: "").lowercase(Locale.US)
            txt.contains("not now") || txt.contains("dismiss") || txt.contains("skip") || txt.contains("close")
        }

        if (blocker != null) {
            return RecoveryActionDecision.DismissBlockerAndRetry(blocker.text ?: blocker.contentDescription ?: "dismiss")
        }

        return RecoveryActionDecision.ReScanAndRetry("Retrying scan and resolution for '$targetQuery' (attempt ${attempt + 1})")
    }
}
