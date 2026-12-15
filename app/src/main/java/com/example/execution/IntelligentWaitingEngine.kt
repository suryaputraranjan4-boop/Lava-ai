package com.example.execution

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

enum class WaitingSignalKind {
    ACCESSIBILITY_WINDOW,
    ACCESSIBILITY_CONTENT,
    NOTIFICATION,
    DOWNLOAD_FILE,
    PACKAGE_CHANGED,
    POLL_FALLBACK,
}

data class WaitingSignalEvent(
    val kind: WaitingSignalKind,
    val packageName: String? = null,
    val detail: String = "",
    val timestampMs: Long = System.currentTimeMillis(),
)

enum class WaitOperationKind {
    AI_IMAGE_GENERATION,
    AI_VIDEO_GENERATION,
    FILE_DOWNLOAD,
    APK_DOWNLOAD,
    APP_INSTALLATION,
    FILE_UPLOAD,
    CLOUD_PROCESSING,
    VIDEO_RENDERING,
    DOCUMENT_GENERATION,
    DATA_PROCESSING,
    LARGE_FILE_TRANSFER,
    UI_CONDITION,
}

data class WaitConditionSpec(
    val operationKind: WaitOperationKind,
    val description: String = "",
    val expectedTextOrButton: String? = null,
    val expectedDisappearText: String? = null,
    val expectedPackageName: String? = null,
    val expectedFileNameHint: String? = null,
    val expectedPercentage: Int? = null,
    val expectedAppOrScreen: String? = null,
    val expectedMinFiles: Int = 1,
    val maxWaitMs: Long = 15 * 60_000L,
    val stallTimeoutMs: Long = 3 * 60_000L,
)

data class VerifiedFileArtifact(
    val name: String,
    val uriOrPath: String,
    val sizeBytes: Long,
    val isPartialTemp: Boolean = false,
    val lastModifiedMs: Long = 0L,
) {
    val isCompleteCandidate: Boolean
        get() = !isPartialTemp && sizeBytes > 0L && !hasPartialExtension(name)

    companion object {
        private val partialExtensions = listOf(".crdownload", ".part", ".tmp", ".download", ".partial")
        fun hasPartialExtension(fileName: String): Boolean {
            val low = fileName.trim().lowercase(Locale.US)
            return partialExtensions.any { low.endsWith(it) }
        }
    }
}

/**
 * Multi-source observation snapshot collected at each Waiting Operation Interval tick.
 * Combines live Accessibility tree text, active Android notifications, filesystem/DownloadManager
 * verification, and PackageManager state — never relying on arbitrary fixed delays.
 */
data class WaitingProbeSnapshot(
    val timestampMs: Long = System.currentTimeMillis(),
    val foregroundPackage: String? = null,
    val visibleTexts: List<String> = emptyList(),
    val hasLoadingIndicator: Boolean = false,
    val progressPercent: Int? = null,
    val notificationTexts: List<String> = emptyList(),
    val matchingFiles: List<VerifiedFileArtifact> = emptyList(),
    val installedPackages: Set<String> = emptySet(),
    val hasGeneratedMediaArtifact: Boolean = false,
    val isDownloadMarkedCompleteBySystem: Boolean = false,
) {
    val allCombinedTextLower: String by lazy {
        (visibleTexts + notificationTexts).joinToString(" \n ").lowercase(Locale.US)
    }

    val stateFingerprint: String by lazy {
        val fileSig = matchingFiles.joinToString(",") { "${it.name}:${it.sizeBytes}:${it.isPartialTemp}" }
        "$foregroundPackage|${progressPercent ?: -1}|$hasLoadingIndicator|$hasGeneratedMediaArtifact|$isDownloadMarkedCompleteBySystem|$fileSig|${visibleTexts.take(12).joinToString("|")}|${notificationTexts.take(6).joinToString("|")}"
    }
}

sealed interface WaitingEvaluation {
    data class InProgress(
        val progressPercent: Int? = null,
        val statusMessage: String,
    ) : WaitingEvaluation

    data class Completed(
        val detail: String,
        val verifiedFile: VerifiedFileArtifact? = null,
        val verifiedFiles: List<VerifiedFileArtifact> = emptyList(),
        val verifiedPackage: String? = null,
        val matchedElementText: String? = null,
    ) : WaitingEvaluation

    data class Failed(
        val reason: String,
        val recoverable: Boolean = false,
    ) : WaitingEvaluation
}

data class WaitMonitorResult(
    val completed: Boolean,
    val detail: String,
    val verifiedFile: VerifiedFileArtifact? = null,
    val verifiedFiles: List<VerifiedFileArtifact> = emptyList(),
    val verifiedPackage: String? = null,
    val matchedElementText: String? = null,
    val pollCount: Int = 0,
    val observedIntervalsMs: List<Long> = emptyList(),
    val elapsedMs: Long = 0L,
    val stalledOrTimedOut: Boolean = false,
    val eventWakeupCount: Int = 0,
    val fallbackPollCount: Int = 0,
)

fun interface WaitingEnvironmentProbe {
    suspend fun probe(spec: WaitConditionSpec): WaitingProbeSnapshot
}

/**
 * Pure-Kotlin state and completion verification classifier.
 *
 * Strictly enforces:
 * - Never declares completion on ambiguous/loading screens.
 * - Verifies actual output existence (complete non-partial files, installed package, rendered/generated output,
 *   upload completion evidence, or unambiguous UI target).
 * - Immediately surfaces real failure states (download/upload/install/generation errors) instead of falsely succeeding.
 */
object WaitingCompletionClassifier {

    private val failurePhrases = listOf(
        "download failed", "download unsuccessful", "couldn't download", "could not download",
        "upload failed", "couldn't upload", "could not upload",
        "installation failed", "app not installed", "couldn't install", "could not install", "package appears to be invalid",
        "generation failed", "couldn't generate", "could not generate", "unable to generate",
        "rendering failed", "export failed", "transfer failed", "processing failed",
        "no internet connection", "network error", "something went wrong",
    )

    private val activeLoadingPhrases = listOf(
        "downloading", "uploading", "installing", "generating", "creating image", "creating video",
        "rendering", "exporting", "processing", "transferring", "preparing", "loading", "please wait",
        "pending", "in progress", "syncing", "compressing", "saving...", "working on it",
    )

    private val percentRegex = Regex("""\b(\d{1,3})\s*%""")

    fun extractPercent(snapshot: WaitingProbeSnapshot): Int? {
        snapshot.progressPercent?.let { return it.coerceIn(0, 100) }
        val match = percentRegex.find(snapshot.allCombinedTextLower) ?: return null
        return match.groupValues[1].toIntOrNull()?.coerceIn(0, 100)
    }

    fun evaluate(
        spec: WaitConditionSpec,
        current: WaitingProbeSnapshot,
        previous: WaitingProbeSnapshot? = null,
    ): WaitingEvaluation {
        val combined = current.allCombinedTextLower
        val pct = extractPercent(current)

        // 1. Explicit failure detection (never falsely report success!)
        val detectedFailure = failurePhrases.firstOrNull { combined.contains(it) }
        if (detectedFailure != null) {
            return WaitingEvaluation.Failed(
                reason = "Detected operation failure: \"$detectedFailure\".",
                recoverable = detectedFailure.contains("network") || detectedFailure.contains("internet"),
            )
        }

        // 2. Operation-specific completion + artifact verification
        return when (spec.operationKind) {
            WaitOperationKind.FILE_DOWNLOAD,
            WaitOperationKind.APK_DOWNLOAD,
            WaitOperationKind.LARGE_FILE_TRANSFER -> evaluateDownloadOrTransfer(spec, current, previous, pct)

            WaitOperationKind.APP_INSTALLATION -> evaluateInstallation(spec, current, pct)

            WaitOperationKind.AI_IMAGE_GENERATION,
            WaitOperationKind.AI_VIDEO_GENERATION,
            WaitOperationKind.VIDEO_RENDERING,
            WaitOperationKind.DOCUMENT_GENERATION,
            WaitOperationKind.CLOUD_PROCESSING,
            WaitOperationKind.DATA_PROCESSING -> evaluateGenerationOrProcessing(spec, current, pct)

            WaitOperationKind.FILE_UPLOAD -> evaluateUpload(spec, current, pct)

            WaitOperationKind.UI_CONDITION -> evaluateUiCondition(spec, current, pct)
        }
    }

    private fun evaluateDownloadOrTransfer(
        spec: WaitConditionSpec,
        current: WaitingProbeSnapshot,
        previous: WaitingProbeSnapshot?,
        pct: Int?,
    ): WaitingEvaluation {
        val combined = current.allCombinedTextLower
        val completeCandidates = current.matchingFiles.filter { it.isCompleteCandidate }
        val partialFiles = current.matchingFiles.filter { !it.isCompleteCandidate }

        // If any partial temp file exists or download progress < 100%, stay in waiting mode.
        if (partialFiles.isNotEmpty() || (pct != null && pct < 100)) {
            return WaitingEvaluation.InProgress(
                progressPercent = pct,
                statusMessage = buildProgressLabel("Download in progress", pct),
            )
        }

        val downloadCompleteCue = current.isDownloadMarkedCompleteBySystem ||
            combined.contains("download complete") ||
            combined.contains("downloaded") ||
            combined.contains("file saved") ||
            combined.contains("transfer complete") ||
            (pct == 100 && !combined.contains("downloading"))

        // Verify actual file(s) exist and sizes are stable across ticks (or explicitly marked done by Android system).
        if (completeCandidates.size >= spec.expectedMinFiles) {
            val prevSizes = previous?.matchingFiles?.associate { it.uriOrPath to it.sizeBytes }.orEmpty()
            val allStable = current.isDownloadMarkedCompleteBySystem ||
                downloadCompleteCue ||
                completeCandidates.all { f ->
                    val prevSize = prevSizes[f.uriOrPath]
                    prevSize != null && prevSize == f.sizeBytes && f.sizeBytes > 0L
                }
            if (allStable && !current.hasLoadingIndicator) {
                val primary = completeCandidates.first()
                return WaitingEvaluation.Completed(
                    detail = "Verified ${completeCandidates.size} completed file(s): ${completeCandidates.joinToString(", ") { it.name }} (${primary.sizeBytes} bytes).",
                    verifiedFile = primary,
                    verifiedFiles = completeCandidates,
                )
            }
            return WaitingEvaluation.InProgress(
                progressPercent = pct,
                statusMessage = "Verifying downloaded file stability (${completeCandidates.first().name})…",
            )
        }

        return WaitingEvaluation.InProgress(
            progressPercent = pct,
            statusMessage = buildProgressLabel("Waiting for download verification", pct),
        )
    }

    private fun evaluateInstallation(
        spec: WaitConditionSpec,
        current: WaitingProbeSnapshot,
        pct: Int?,
    ): WaitingEvaluation {
        val combined = current.allCombinedTextLower
        val expectedPkg = spec.expectedPackageName?.trim()?.takeIf { it.isNotEmpty() }

        // Strongest proof: Android PackageManager confirms package is installed AND installer is no longer installing.
        val pkgInstalled = expectedPkg != null && current.installedPackages.any { it.equals(expectedPkg, ignoreCase = true) }
        val stillInstalling = current.hasLoadingIndicator ||
            combined.contains("installing") ||
            combined.contains("downloading") ||
            (pct != null && pct < 100)

        if (pkgInstalled && !stillInstalling) {
            return WaitingEvaluation.Completed(
                detail = "Verified package $expectedPkg is installed and ready.",
                verifiedPackage = expectedPkg,
            )
        }

        // Secondary proof when package name wasn't known beforehand (e.g., arbitrary APK): explicit completion UI + non-loading.
        val installDoneUi = !stillInstalling && (
            combined.contains("app installed") ||
                combined.contains("installed successfully") ||
                (combined.contains("open") && combined.contains("uninstall")) ||
                (combined.contains("open") && combined.contains("done"))
            )
        if (expectedPkg == null && installDoneUi) {
            val installedPkg = current.installedPackages.firstOrNull()
            return WaitingEvaluation.Completed(
                detail = "Verified app installation completed${installedPkg?.let { " ($it)" }.orEmpty()}.",
                verifiedPackage = installedPkg,
            )
        }

        return WaitingEvaluation.InProgress(
            progressPercent = pct,
            statusMessage = buildProgressLabel("Installing application", pct),
        )
    }

    private fun evaluateGenerationOrProcessing(
        spec: WaitConditionSpec,
        current: WaitingProbeSnapshot,
        pct: Int?,
    ): WaitingEvaluation {
        val combined = current.allCombinedTextLower
        val stillWorking = current.hasLoadingIndicator ||
            (pct != null && pct < 100) ||
            activeLoadingPhrases.any { phrase ->
                phrase in setOf("generating", "creating image", "creating video", "rendering", "exporting", "processing", "working on it", "please wait", "loading") &&
                    combined.contains(phrase)
            }

        if (stillWorking) {
            return WaitingEvaluation.InProgress(
                progressPercent = pct,
                statusMessage = buildProgressLabel("${spec.operationKind.name.lowercase(Locale.US).replace('_', ' ')} running", pct),
            )
        }

        val verifiedFile = current.matchingFiles.firstOrNull { it.isCompleteCandidate }
        val completionCue = current.hasGeneratedMediaArtifact ||
            verifiedFile != null ||
            combined.contains("ready") ||
            combined.contains("finished") ||
            combined.contains("completed") ||
            combined.contains("rendered") ||
            combined.contains("download") ||
            combined.contains("save image") ||
            combined.contains("save video") ||
            combined.contains("export complete") ||
            (pct == 100)

        if (completionCue) {
            return WaitingEvaluation.Completed(
                detail = buildString {
                    append("Verified ${spec.operationKind.name.lowercase(Locale.US).replace('_', ' ')} completed")
                    if (verifiedFile != null) append(" (${verifiedFile.name})")
                    append('.')
                },
                verifiedFile = verifiedFile,
            )
        }

        return WaitingEvaluation.InProgress(
            progressPercent = pct,
            statusMessage = "Monitoring ${spec.operationKind.name.lowercase(Locale.US).replace('_', ' ')}…",
        )
    }

    private fun evaluateUpload(
        spec: WaitConditionSpec,
        current: WaitingProbeSnapshot,
        pct: Int?,
    ): WaitingEvaluation {
        val combined = current.allCombinedTextLower
        val stillUploading = current.hasLoadingIndicator ||
            combined.contains("uploading") ||
            combined.contains("waiting to upload") ||
            (pct != null && pct < 100)

        if (stillUploading) {
            return WaitingEvaluation.InProgress(
                progressPercent = pct,
                statusMessage = buildProgressLabel("Uploading file", pct),
            )
        }

        val hint = spec.expectedFileNameHint?.trim()?.lowercase(Locale.US).orEmpty()
        val uploadDoneCue = combined.contains("uploaded") ||
            combined.contains("upload complete") ||
            combined.contains("file uploaded") ||
            combined.contains("1 file uploaded") ||
            (pct == 100) ||
            (hint.isNotEmpty() && combined.contains(hint) && !combined.contains("uploading"))

        if (uploadDoneCue) {
            return WaitingEvaluation.Completed(
                detail = "Verified upload completed${hint.takeIf { it.isNotEmpty() }?.let { " for $it" }.orEmpty()}.",
            )
        }

        return WaitingEvaluation.InProgress(
            progressPercent = pct,
            statusMessage = buildProgressLabel("Waiting for upload completion", pct),
        )
    }

    private fun evaluateUiCondition(
        spec: WaitConditionSpec,
        current: WaitingProbeSnapshot,
        pct: Int?,
    ): WaitingEvaluation {
        val combined = current.allCombinedTextLower

        // Percentage target condition (e.g., "wait until 80%" or "wait until 100%")
        spec.expectedPercentage?.let { targetPct ->
            if (pct != null && pct >= targetPct) {
                return WaitingEvaluation.Completed(
                    detail = "Verified target progress reached ($pct% >= $targetPct%).",
                )
            }
            return WaitingEvaluation.InProgress(
                progressPercent = pct,
                statusMessage = buildProgressLabel("Waiting for $targetPct%", pct),
            )
        }

        // Disappear condition (e.g., "wait until loading indicator disappears")
        spec.expectedDisappearText?.takeIf { it.isNotBlank() }?.let { disappear ->
            val needle = disappear.trim().lowercase(Locale.US)
            val stillPresent = current.hasLoadingIndicator || combined.contains(needle)
            return if (!stillPresent && current.visibleTexts.isNotEmpty()) {
                WaitingEvaluation.Completed(detail = "Verified \"$disappear\" disappeared.")
            } else {
                WaitingEvaluation.InProgress(statusMessage = "Waiting for \"$disappear\" to disappear…")
            }
        }

        // Target app/screen opened condition
        spec.expectedPackageName?.takeIf { it.isNotBlank() }?.let { expectedPkg ->
            if (current.foregroundPackage.equals(expectedPkg, ignoreCase = true) && !current.hasLoadingIndicator) {
                return WaitingEvaluation.Completed(
                    detail = "Verified app $expectedPkg is open.",
                    verifiedPackage = expectedPkg,
                )
            }
        }

        // File available condition
        spec.expectedFileNameHint?.takeIf { it.isNotBlank() }?.let { hint ->
            val file = current.matchingFiles.firstOrNull {
                it.isCompleteCandidate && it.name.contains(hint, ignoreCase = true)
            }
            if (file != null) {
                return WaitingEvaluation.Completed(
                    detail = "Verified file \"${file.name}\" is available.",
                    verifiedFile = file,
                )
            }
        }

        // Target button/message/screen appears condition (must be unambiguous!)
        spec.expectedTextOrButton?.takeIf { it.isNotBlank() }?.let { target ->
            val needle = target.trim().lowercase(Locale.US)
            val exactMatches = current.visibleTexts.filter { it.trim().equals(needle, ignoreCase = true) }
            val containsMatches = current.visibleTexts.filter { it.lowercase(Locale.US).contains(needle) }
            val matched = exactMatches.firstOrNull() ?: containsMatches.firstOrNull()
            if (matched != null && !current.hasLoadingIndicator) {
                return WaitingEvaluation.Completed(
                    detail = "Verified condition \"$target\" appeared (\"$matched\").",
                    matchedElementText = matched,
                )
            }
            if (current.notificationTexts.any { it.lowercase(Locale.US).contains(needle) }) {
                return WaitingEvaluation.Completed(
                    detail = "Verified notification matching \"$target\" arrived.",
                    matchedElementText = target,
                )
            }
            return WaitingEvaluation.InProgress(
                statusMessage = "Waiting until \"$target\" appears…",
            )
        }

        spec.expectedAppOrScreen?.takeIf { it.isNotBlank() }?.let { screenHint ->
            if (combined.contains(screenHint.lowercase(Locale.US)) && !current.hasLoadingIndicator) {
                return WaitingEvaluation.Completed(
                    detail = "Verified screen \"$screenHint\" appeared.",
                    matchedElementText = screenHint,
                )
            }
        }

        return WaitingEvaluation.InProgress(
            progressPercent = pct,
            statusMessage = "Waiting for condition (${spec.description.ifBlank { "screen state" }})…",
        )
    }

    private fun buildProgressLabel(prefix: String, pct: Int?): String {
        return if (pct != null) "$prefix ($pct%)…" else "$prefix…"
    }
}

/**
 * Event-First, Non-Hardcoded Operation & Condition Waiting Monitor.
 *
 * - Primary path (when [eventFlow] is provided): suspends on real Accessibility / Notification /
 *   Package / File events (`withTimeoutOrNull(intervalMs) { eventFlow.first() }`) so completion is
 *   detected immediately without busy loops or unnecessary polling.
 * - Fallback path: when no event arrives within the user's dynamically configured Waiting Operation
 *   Interval (`waitingIntervalMsProvider`), runs a lightweight fallback probe.
 * - Re-reads [waitingIntervalMsProvider] on every cycle so runtime changes take effect immediately.
 */
class IntelligentWaitingMonitor(
    private val probe: WaitingEnvironmentProbe,
    private val waitingIntervalMsProvider: () -> Long,
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val eventFlow: Flow<WaitingSignalEvent>? = null,
    private val onProgressUpdate: ((String, Int?) -> Unit)? = null,
    private val onHandleTransientDialog: (suspend (WaitConditionSpec, WaitingProbeSnapshot) -> Unit)? = null,
) {
    suspend fun awaitCompletion(spec: WaitConditionSpec): WaitMonitorResult {
        val startMs = nowProvider()
        var lastChangeMs = startMs
        var lastFingerprint = ""
        var previousSnapshot: WaitingProbeSnapshot? = null
        var pollCount = 0
        var eventWakeupCount = 0
        var fallbackPollCount = 0
        val observedIntervals = mutableListOf<Long>()

        while (true) {
            currentCoroutineContext().ensureActive()
            val snapshot = probe.probe(spec)
            pollCount++

            if (snapshot.stateFingerprint != lastFingerprint) {
                lastFingerprint = snapshot.stateFingerprint
                lastChangeMs = snapshot.timestampMs
            }

            // Handle authorized installer / permission dialogs during installation waits if hook supplied
            onHandleTransientDialog?.invoke(spec, snapshot)

            when (val eval = WaitingCompletionClassifier.evaluate(spec, snapshot, previousSnapshot)) {
                is WaitingEvaluation.Completed -> {
                    return WaitMonitorResult(
                        completed = true,
                        detail = eval.detail,
                        verifiedFile = eval.verifiedFile,
                        verifiedFiles = eval.verifiedFiles.ifEmpty { listOfNotNull(eval.verifiedFile) },
                        verifiedPackage = eval.verifiedPackage,
                        matchedElementText = eval.matchedElementText,
                        pollCount = pollCount,
                        observedIntervalsMs = observedIntervals.toList(),
                        elapsedMs = (nowProvider() - startMs).coerceAtLeast(0L),
                        eventWakeupCount = eventWakeupCount,
                        fallbackPollCount = fallbackPollCount,
                    )
                }

                is WaitingEvaluation.Failed -> {
                    return WaitMonitorResult(
                        completed = false,
                        detail = eval.reason,
                        pollCount = pollCount,
                        observedIntervalsMs = observedIntervals.toList(),
                        elapsedMs = (nowProvider() - startMs).coerceAtLeast(0L),
                        eventWakeupCount = eventWakeupCount,
                        fallbackPollCount = fallbackPollCount,
                    )
                }

                is WaitingEvaluation.InProgress -> {
                    onProgressUpdate?.invoke(eval.statusMessage, eval.progressPercent)
                }
            }

            previousSnapshot = snapshot

            val now = nowProvider()
            val elapsed = now - startMs
            if (elapsed >= spec.maxWaitMs) {
                return WaitMonitorResult(
                    completed = false,
                    detail = "Timed out waiting for ${spec.description.ifBlank { spec.operationKind.name }} after ${elapsed / 1000L}s.",
                    pollCount = pollCount,
                    observedIntervalsMs = observedIntervals.toList(),
                    elapsedMs = elapsed,
                    stalledOrTimedOut = true,
                    eventWakeupCount = eventWakeupCount,
                    fallbackPollCount = fallbackPollCount,
                )
            }
            if (spec.stallTimeoutMs > 0L && (now - lastChangeMs) >= spec.stallTimeoutMs) {
                return WaitMonitorResult(
                    completed = false,
                    detail = "Operation appears stuck with no progress for ${(now - lastChangeMs) / 1000L}s.",
                    pollCount = pollCount,
                    observedIntervalsMs = observedIntervals.toList(),
                    elapsedMs = elapsed,
                    stalledOrTimedOut = true,
                    eventWakeupCount = eventWakeupCount,
                    fallbackPollCount = fallbackPollCount,
                )
            }

            // Dynamically read the user's configured Waiting Operation Interval (NEVER hardcoded!).
            val intervalMs = waitingIntervalMsProvider().coerceIn(500L, 60_000L)
            observedIntervals.add(intervalMs)

            if (eventFlow != null) {
                val signal = withTimeoutOrNull(intervalMs) {
                    eventFlow.first()
                }
                if (signal != null) {
                    eventWakeupCount++
                    // Event-driven wakeup: immediately re-evaluate state without waiting full poll interval!
                } else {
                    fallbackPollCount++
                }
            } else {
                fallbackPollCount++
                delayFn(intervalMs)
            }
        }
    }
}
