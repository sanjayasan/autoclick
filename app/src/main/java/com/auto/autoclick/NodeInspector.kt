package com.auto.autoclick

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

data class ScreenBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int
        get() = (right - left).coerceAtLeast(0)

    val height: Int
        get() = (bottom - top).coerceAtLeast(0)
}

data class PriceCandidate(
    val rawText: String,
    val amount: Long,
    val bounds: ScreenBounds
)

data class T1BoxNode(
    val text: String?,
    val contentDescription: String?,
    val isEnabled: Boolean,
    val isClickable: Boolean,
    val bounds: ScreenBounds
) {
    fun primaryLabel(): String? {
        val normText = ClickSchedule.normalizeClaimedText(text)
        if (normText.isNotEmpty()) return normText
        val normDesc = ClickSchedule.normalizeClaimedText(contentDescription)
        if (normDesc.isNotEmpty()) return normDesc
        return null
    }

    fun formatCompact(): String {
        val normText = text?.let { ClickSchedule.normalizeClaimedText(it) }
        val normDesc = contentDescription?.let { ClickSchedule.normalizeClaimedText(it) }
        val textPart = if (!normText.isNullOrEmpty()) "\"$normText\"" else "null"
        val descPart = if (!normDesc.isNullOrEmpty()) " desc=\"$normDesc\"" else ""
        return "$textPart$descPart en=$isEnabled clk=$isClickable [${bounds.left},${bounds.top}][${bounds.right},${bounds.bottom}]"
    }
}

data class T1WindowSnapshot(
    val hasPermissionWindow: Boolean = false,
    val matchedButtonKeyword: String? = null,
    val matchedButtonNode: T1BoxNode? = null,
    val matchedPopupKeyword: String? = null,
    val matchedPopupLabel: String? = null,
    val hasEnabledKlaimInBox: Boolean = false,
    val hasAnyKlaimInBox: Boolean = false,
    val boxNodes: List<T1BoxNode> = emptyList(),
    val boxTexts: List<String> = emptyList(),
    val outsideBoxTexts: List<String> = emptyList(),
    val allVisibleTexts: List<String> = emptyList()
)

data class BoxSwapEvaluation(
    val isSwap: Boolean,
    val remainingCount: Int,
    val initialBoxCount: Int,
    val newTexts: List<String>
)

data class PageSwapEvaluation(
    val isSwap: Boolean,
    val remainingCount: Int,
    val initialAnchorCount: Int,
    val newTexts: List<String>,
    val triggeredByAbsoluteNew: Boolean = false
)

data class CheckoutSnapshot(
    val hasWatchButton: Boolean,
    val buttonBounds: ScreenBounds?,
    val isLoading: Boolean,
    val selectedPrice: PriceCandidate?,
    val anyAnchorVisible: Boolean = true
)

enum class WaitTextDecision {
    WAIT_BUTTON,
    WAIT_PRICE,
    READY,
    ABORT_PRICE_TOO_HIGH
}

data class WaitTextEvaluation(
    val decision: WaitTextDecision,
    val observedPrice: Long? = null
)

class PriceWaitTracker(
    private val waitPrice: Boolean,
    private val maxPriceRp: Long?,
    private val confirmIntervalMs: Long = NodeInspector.PRICE_TOO_HIGH_CONFIRM_INTERVAL_MS,
    private val requiredConsecutiveChecks: Int = NodeInspector.PRICE_TOO_HIGH_CONSECUTIVE_REQUIRED
) {
    private var consecutiveTooHighCount = 0
    private var lastTooHighElapsedMs = 0L

    fun evaluate(snapshot: CheckoutSnapshot, elapsedMs: Long): WaitTextEvaluation {
        if (!snapshot.hasWatchButton) {
            resetTooHigh()
            return WaitTextEvaluation(WaitTextDecision.WAIT_BUTTON)
        }

        if (!waitPrice) {
            resetTooHigh()
            return if (snapshot.isLoading) {
                WaitTextEvaluation(WaitTextDecision.WAIT_BUTTON)
            } else {
                WaitTextEvaluation(WaitTextDecision.READY)
            }
        }

        if (snapshot.isLoading) {
            resetTooHigh()
            return WaitTextEvaluation(WaitTextDecision.WAIT_PRICE)
        }

        val price = snapshot.selectedPrice?.amount
        if (price == null || price <= 0L) {
            resetTooHigh()
            return WaitTextEvaluation(WaitTextDecision.WAIT_PRICE, observedPrice = price)
        }

        if (maxPriceRp == null || price <= maxPriceRp) {
            resetTooHigh()
            return WaitTextEvaluation(WaitTextDecision.READY, observedPrice = price)
        }

        // Price is > 0 and exceeds maxPriceRp: require consecutive confirmation ~150ms apart.
        if (consecutiveTooHighCount == 0) {
            consecutiveTooHighCount = 1
            lastTooHighElapsedMs = elapsedMs
            return WaitTextEvaluation(WaitTextDecision.WAIT_PRICE, observedPrice = price)
        }

        if (elapsedMs - lastTooHighElapsedMs >= confirmIntervalMs) {
            consecutiveTooHighCount++
            lastTooHighElapsedMs = elapsedMs
            if (consecutiveTooHighCount >= requiredConsecutiveChecks) {
                return WaitTextEvaluation(WaitTextDecision.ABORT_PRICE_TOO_HIGH, observedPrice = price)
            }
        }

        return WaitTextEvaluation(WaitTextDecision.WAIT_PRICE, observedPrice = price)
    }

    private fun resetTooHigh() {
        consecutiveTooHighCount = 0
        lastTooHighElapsedMs = 0L
    }
}

data class InspectedNodeInfo(
    val packageName: String?,
    val className: String?,
    val viewIdResourceName: String?,
    val text: String?,
    val contentDescription: String?,
    val isClickable: Boolean,
    val isEnabled: Boolean,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int
        get() = (right - left).coerceAtLeast(0)

    val height: Int
        get() = (bottom - top).coerceAtLeast(0)

    fun format(): String {
        return buildString {
            appendLine("packageName: ${packageName ?: "null"}")
            appendLine("className: ${className ?: "null"}")
            appendLine("viewIdResourceName: ${viewIdResourceName ?: "null"}")
            appendLine("text: ${formatValue(text)}")
            appendLine("contentDescription: ${formatValue(contentDescription)}")
            appendLine("isClickable: $isClickable")
            appendLine("isEnabled: $isEnabled")
            append("boundsInScreen: [$left,$top][$right,$bottom] (${width}x${height})")
        }
    }

    private fun formatValue(value: String?): String {
        if (value == null) return "null"
        val normalized = value.replace("\r", "\\r").replace("\n", "\\n")
        return "\"$normalized\""
    }
}

object NodeInspector {
    const val SHOPEE_MAIN_PACKAGE = "com.shopee.id"
    const val SHOPEE_LITE_PACKAGE = "com.shopee.lite.id"
    val SHOPEE_PACKAGES: Set<String> = setOf(SHOPEE_MAIN_PACKAGE, SHOPEE_LITE_PACKAGE)
    val PERMISSION_CONTROLLER_PACKAGES: Set<String> = setOf(
        "com.google.android.permissioncontroller",
        "com.android.permissioncontroller"
    )
    const val LOADING_KEYWORD = "memuat"
    const val REMINDER_TOAST_KEYWORD = "nantikan"
    const val PAGE_CHANGE_MIN_ANCHORS = 3
    const val PAGE_CHANGE_MIN_TEXT_LENGTH = 4
    const val BOX_SWAP_MIN_TEXT_LENGTH = 3
    const val PAGE_CHANGE_MIN_NEW_TEXTS = 2
    const val PAGE_CHANGE_ABS_NEW_TEXTS = 4
    private val PURE_TIMER_OR_NUMBER_REGEX = Regex("^[\\d:.\\s]+$")
    private val IGNORED_WINDOW_CLASS_SUBSTRINGS = listOf("dialog", "toast", "popup", "overlay")
    const val PRICE_TOO_HIGH_CONFIRM_INTERVAL_MS = 150L
    const val PRICE_TOO_HIGH_CONSECUTIVE_REQUIRED = 2

    private const val PRICE_RIGHT_PADDING_PX = 60
    private const val PRICE_TOP_PADDING_PX = 100
    private const val PRICE_BOTTOM_PADDING_PX = 120
    private const val MAX_TRAVERSAL_DEPTH = 64
    private const val MAX_VISITED_NODES = 4_000
    private const val MAX_T1_BOX_NODES = 20
    const val PROBE_LEAVE_BOX_HALF_WIDTH_PX = 200
    const val PROBE_LEAVE_BOX_HALF_HEIGHT_PX = 100
    private const val MAX_PROBE_LEAVE_ANCHORS = 12
    const val KLAIM_BUTTON_KEYWORD = "Klaim"

    private val RUPIAH_PRICE_REGEX = Regex("^Rp\\s?[\\d.]+$", RegexOption.IGNORE_CASE)

    private val RUPIAH_FORMATTER: ThreadLocal<DecimalFormat> = ThreadLocal.withInitial {
        val symbols = DecimalFormatSymbols(Locale.US).apply { groupingSeparator = '.' }
        DecimalFormat("#,##0", symbols)
    }

    /**
     * Returns true when a node matches [targetText] (case-insensitive substring),
     * is enabled, and is visible to the user. Intentionally does NOT require
     * `isClickable == true` because Shopee Lite renders "Buat Pesanan" as a
     * non-clickable TextView inside a clickable parent container.
     */
    internal fun matchesWaitText(
        nodeText: String?,
        targetText: String,
        isEnabled: Boolean,
        isVisibleToUser: Boolean
    ): Boolean {
        if (!isEnabled || !isVisibleToUser) return false
        val needle = targetText.trim()
        if (needle.isEmpty() || nodeText.isNullOrEmpty()) return false
        return nodeText.contains(needle, ignoreCase = true)
    }

    internal fun containsLoadingKeyword(
        nodeText: String?,
        contentDescription: String?,
        isVisibleToUser: Boolean
    ): Boolean {
        if (!isVisibleToUser) return false
        return nodeText?.contains(LOADING_KEYWORD, ignoreCase = true) == true ||
            contentDescription?.contains(LOADING_KEYWORD, ignoreCase = true) == true
    }

    internal fun createCenteredBox(
        centerX: Int,
        centerY: Int,
        halfWidthPx: Int = SplitConfig.T1_CLAIM_BOX_HALF_WIDTH_PX,
        halfHeightPx: Int = SplitConfig.T1_CLAIM_BOX_HALF_HEIGHT_PX
    ): ScreenBounds {
        return ScreenBounds(
            left = centerX - halfWidthPx,
            top = centerY - halfHeightPx,
            right = centerX + halfWidthPx,
            bottom = centerY + halfHeightPx
        )
    }

    internal fun boundsIntersects(a: ScreenBounds, b: ScreenBounds): Boolean {
        return a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom
    }

    internal fun isNodeCenterInBox(nodeBounds: ScreenBounds, box: ScreenBounds): Boolean {
        val cx = (nodeBounds.left + nodeBounds.right) / 2
        val cy = (nodeBounds.top + nodeBounds.bottom) / 2
        return cx in box.left..box.right && cy in box.top..box.bottom
    }

    internal fun isPermissionControllerPackage(packageName: String?): Boolean {
        return packageName != null && packageName in PERMISSION_CONTROLLER_PACKAGES
    }

    internal fun isIgnoredWindowClassName(className: String?): Boolean {
        if (className.isNullOrBlank()) return true
        return IGNORED_WINDOW_CLASS_SUBSTRINGS.any { className.contains(it, ignoreCase = true) }
    }

    internal fun isPageClassChange(initialClassName: String?, newClassName: String?): Boolean {
        if (initialClassName.isNullOrBlank() || newClassName.isNullOrBlank()) return false
        if (isIgnoredWindowClassName(newClassName)) return false
        return newClassName != initialClassName
    }

    /**
     * Shared noise filter for BOX_SWAP and PAGE_SWAP: excludes blank strings, `"memuat"`,
     * anything containing `"Nantikan"` (case-insensitive), and pure timer/number strings
     * matching `^[\d:.\s]+$`.
     */
    internal fun isPageChangeNoiseText(rawOrNormalized: String?): Boolean {
        val normalized = ClickSchedule.normalizeClaimedText(rawOrNormalized)
        if (normalized.isEmpty()) return true
        if (normalized.contains(LOADING_KEYWORD, ignoreCase = true)) return true
        if (normalized.contains(REMINDER_TOAST_KEYWORD, ignoreCase = true)) return true
        return PURE_TIMER_OR_NUMBER_REGEX.matches(normalized)
    }

    internal fun normalizePageAnchorText(raw: String?): String? {
        val normalized = ClickSchedule.normalizeClaimedText(raw)
        if (normalized.length < PAGE_CHANGE_MIN_TEXT_LENGTH) return null
        if (isPageChangeNoiseText(normalized)) return null
        return normalized
    }

    internal fun normalizeBoxSwapText(raw: String?): String? {
        val normalized = ClickSchedule.normalizeClaimedText(raw)
        if (normalized.length < BOX_SWAP_MIN_TEXT_LENGTH) return null
        if (isPageChangeNoiseText(normalized)) return null
        return normalized
    }

    internal fun isIgnoredPageSwapText(normalizedText: String): Boolean {
        return isPageChangeNoiseText(normalizedText)
    }

    /**
     * Primary T1 page-change trigger: compares current visible normalized non-noise texts
     * inside the T1 box (length >= 3) against [initialBoxTexts]. Triggers immediately when
     * [initialBoxTexts] was non-empty, ZERO strings remain, AND at least 2 brand-new strings appear.
     */
    internal fun evaluateBoxSwap(
        initialBoxTexts: Collection<String>,
        currentBoxTexts: Collection<String>
    ): BoxSwapEvaluation {
        val initialLower = HashSet<String>()
        for (raw in initialBoxTexts) {
            val norm = normalizeBoxSwapText(raw) ?: continue
            initialLower.add(norm.lowercase(Locale.ROOT))
        }
        if (initialLower.isEmpty()) {
            return BoxSwapEvaluation(
                isSwap = false,
                remainingCount = 0,
                initialBoxCount = 0,
                newTexts = emptyList()
            )
        }

        val currentLower = HashSet<String>()
        val newTexts = mutableListOf<String>()
        val seenNewLower = HashSet<String>()
        for (raw in currentBoxTexts) {
            val norm = normalizeBoxSwapText(raw) ?: continue
            val lower = norm.lowercase(Locale.ROOT)
            currentLower.add(lower)
            if (lower !in initialLower && seenNewLower.add(lower)) {
                newTexts.add(norm)
            }
        }

        var remainingCount = 0
        for (lower in initialLower) {
            if (lower in currentLower) {
                remainingCount++
            }
        }

        val isSwap = remainingCount == 0 && newTexts.size >= PAGE_CHANGE_MIN_NEW_TEXTS
        return BoxSwapEvaluation(
            isSwap = isSwap,
            remainingCount = remainingCount,
            initialBoxCount = initialLower.size,
            newTexts = newTexts
        )
    }

    /**
     * Full-screen fallback for stacked React Native screens or empty initial boxes (e.g. image
     * banners). Triggers when EITHER:
     * - a) `initialAnchors.size >= 3` AND fewer than 40% remain AND >= 2 brand-new non-noise texts (length >= 4) appear, OR
     * - b) >= 4 brand-new non-noise visible normalized texts (length >= 4, NOT in `initialAnchors`) appear.
     */
    internal fun evaluatePageSwap(
        initialAnchors: Collection<String>,
        currentVisibleTexts: Collection<String>
    ): PageSwapEvaluation {
        val initialLower = HashSet<String>(initialAnchors.size * 2)
        for (anchor in initialAnchors) {
            val norm = normalizePageAnchorText(anchor) ?: continue
            initialLower.add(norm.lowercase(Locale.ROOT))
        }

        val currentLower = HashSet<String>()
        val newTexts = mutableListOf<String>()
        val seenNewLower = HashSet<String>()
        for (raw in currentVisibleTexts) {
            val norm = normalizePageAnchorText(raw) ?: continue
            val lower = norm.lowercase(Locale.ROOT)
            currentLower.add(lower)
            if (lower !in initialLower && seenNewLower.add(lower)) {
                newTexts.add(norm)
            }
        }

        var remainingCount = 0
        for (lower in initialLower) {
            if (lower in currentLower) {
                remainingCount++
            }
        }

        val fewerThanFortyPercentRemain = remainingCount * 5 < initialLower.size * 2
        val byRatio = initialLower.size >= PAGE_CHANGE_MIN_ANCHORS &&
            fewerThanFortyPercentRemain &&
            newTexts.size >= PAGE_CHANGE_MIN_NEW_TEXTS
        val byAbsoluteNew = newTexts.size >= PAGE_CHANGE_ABS_NEW_TEXTS

        return PageSwapEvaluation(
            isSwap = byRatio || byAbsoluteNew,
            remainingCount = remainingCount,
            initialAnchorCount = initialLower.size,
            newTexts = newTexts,
            triggeredByAbsoluteNew = !byRatio && byAbsoluteNew
        )
    }

    /**
     * Primary button-state claimed check: normalizes whitespace (so multi-line labels like
     * "Pakai\nNanti" match "Pakai Nanti") and requires case-insensitive EXACT match against
     * `text` or `contentDescription` to avoid false triggers from subtitles.
     * Intentionally does NOT require `isClickable == true`.
     */
    internal fun findMatchingClaimedButtonKeyword(
        nodeText: String?,
        contentDescription: String?,
        isVisibleToUser: Boolean,
        keywords: List<String>
    ): String? {
        if (!isVisibleToUser || keywords.isEmpty()) return null
        val normalizedText = ClickSchedule.normalizeClaimedText(nodeText)
        val normalizedDesc = ClickSchedule.normalizeClaimedText(contentDescription)
        if (normalizedText.isEmpty() && normalizedDesc.isEmpty()) return null
        for (keyword in keywords) {
            val needle = ClickSchedule.normalizeClaimedText(keyword)
            if (needle.isEmpty()) continue
            if (normalizedText.isNotEmpty() && normalizedText.equals(needle, ignoreCase = true)) return keyword
            if (normalizedDesc.isNotEmpty() && normalizedDesc.equals(needle, ignoreCase = true)) return keyword
        }
        return null
    }

    internal fun matchesClaimedButtonKeyword(
        nodeText: String?,
        contentDescription: String?,
        isVisibleToUser: Boolean,
        keywords: List<String>
    ): Boolean {
        return findMatchingClaimedButtonKeyword(nodeText, contentDescription, isVisibleToUser, keywords) != null
    }

    /**
     * Checks whether a visible node's normalized `text` or `contentDescription` equals "Klaim"
     * (case-insensitive). Used by the "Pause while claiming" guard.
     */
    internal fun matchesKlaimButtonKeyword(
        nodeText: String?,
        contentDescription: String?,
        isVisibleToUser: Boolean
    ): Boolean {
        if (!isVisibleToUser) return false
        val normalizedText = ClickSchedule.normalizeClaimedText(nodeText)
        val normalizedDesc = ClickSchedule.normalizeClaimedText(contentDescription)
        return (normalizedText.isNotEmpty() && normalizedText.equals(KLAIM_BUTTON_KEYWORD, ignoreCase = true)) ||
            (normalizedDesc.isNotEmpty() && normalizedDesc.equals(KLAIM_BUTTON_KEYWORD, ignoreCase = true))
    }

    /**
     * Fast-path popup/toast claimed check: normalizes whitespace and performs case-insensitive
     * substring (`contains`) match against `text` or `contentDescription`.
     */
    internal fun findMatchingClaimedPopupKeyword(
        nodeText: String?,
        contentDescription: String?,
        isVisibleToUser: Boolean,
        keywords: List<String>
    ): String? {
        if (!isVisibleToUser || keywords.isEmpty()) return null
        val normalizedText = ClickSchedule.normalizeClaimedText(nodeText)
        val normalizedDesc = ClickSchedule.normalizeClaimedText(contentDescription)
        if (normalizedText.isEmpty() && normalizedDesc.isEmpty()) return null
        for (keyword in keywords) {
            val needle = ClickSchedule.normalizeClaimedText(keyword)
            if (needle.isEmpty()) continue
            if (normalizedText.isNotEmpty() && normalizedText.contains(needle, ignoreCase = true)) return keyword
            if (normalizedDesc.isNotEmpty() && normalizedDesc.contains(needle, ignoreCase = true)) return keyword
        }
        return null
    }

    internal fun matchesClaimedPopupKeyword(
        nodeText: String?,
        contentDescription: String?,
        isVisibleToUser: Boolean,
        keywords: List<String>
    ): Boolean {
        return findMatchingClaimedPopupKeyword(nodeText, contentDescription, isVisibleToUser, keywords) != null
    }

    internal fun findMatchingClaimedToastSince(
        toasts: List<Pair<String, Long>>,
        minElapsedMs: Long,
        keywords: List<String>
    ): Pair<String, String>? {
        if (keywords.isEmpty() || toasts.isEmpty()) return null
        for ((text, elapsedMs) in toasts) {
            if (elapsedMs < minElapsedMs) continue
            val hit = findMatchingClaimedPopupKeyword(
                nodeText = text,
                contentDescription = null,
                isVisibleToUser = true,
                keywords = keywords
            )
            if (hit != null) {
                return hit to ClickSchedule.normalizeClaimedText(text)
            }
        }
        return null
    }

    internal fun matchesClaimedToastSince(
        toasts: List<Pair<String, Long>>,
        minElapsedMs: Long,
        keywords: List<String>
    ): Boolean {
        return findMatchingClaimedToastSince(toasts, minElapsedMs, keywords) != null
    }

    internal fun isTextViewClass(className: String?): Boolean {
        return className?.endsWith("TextView") == true
    }

    /**
     * Parses a trimmed Shopee Lite rupiah label matching `^Rp\s?[\d.]+$` (case-insensitive)
     * into a numeric Long (e.g., "Rp52.000" -> 52000L, "Rp0" -> 0L). Returns null for non-matching
     * labels such as "Hemat Rp10.000" or labels with no digits.
     */
    internal fun parseRupiahPrice(rawText: String?): Long? {
        val trimmed = rawText?.trim().orEmpty()
        if (trimmed.isEmpty() || !RUPIAH_PRICE_REGEX.matches(trimmed)) {
            return null
        }
        val digits = trimmed.filter { it.isDigit() }
        if (digits.isEmpty()) return null
        return digits.toLongOrNull()
    }

    internal fun formatRupiah(amount: Long): String {
        val safeAmount = amount.coerceAtLeast(0L)
        return "Rp" + RUPIAH_FORMATTER.get()!!.format(safeAmount)
    }

    internal fun isInBottomBarPriceStrip(
        nodeBounds: ScreenBounds,
        buttonBounds: ScreenBounds
    ): Boolean {
        return nodeBounds.right <= buttonBounds.left + PRICE_RIGHT_PADDING_PX &&
            nodeBounds.top >= buttonBounds.top - PRICE_TOP_PADDING_PX &&
            nodeBounds.bottom <= buttonBounds.bottom + PRICE_BOTTOM_PADDING_PX
    }

    internal fun selectBottomBarPrice(
        candidates: List<PriceCandidate>,
        buttonBounds: ScreenBounds?
    ): PriceCandidate? {
        if (buttonBounds == null || candidates.isEmpty()) return null
        return candidates
            .filter { isInBottomBarPriceStrip(it.bounds, buttonBounds) }
            .maxByOrNull { it.bounds.height }
    }

    /**
     * Scans ALL interactive accessibility windows belonging to [targetPackage] (ignoring
     * accessibility overlays) to capture:
     * - whether the watch button text is visible & enabled and its bounds (picking bottom-most if duplicated),
     * - whether any visible node in any window of [targetPackage] contains "memuat",
     * - the bold bottom-bar total price TextView beside the watch button when candidates are present.
     */
    fun scanCheckoutWindows(
        windows: List<AccessibilityWindowInfo>,
        targetPackage: String,
        targetText: String,
        collectPrices: Boolean
    ): CheckoutSnapshot {
        val needle = targetText.trim()
        val state = CheckoutScanState(
            needle = needle,
            collectPrices = collectPrices
        )

        for (window in windows) {
            if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                continue
            }

            val root = runCatching { window.root }.getOrNull() ?: continue
            try {
                if (root.packageName?.toString() != targetPackage) {
                    continue
                }
                val visited = IntArray(1)
                scanCheckoutRecursive(root, depth = 0, visited = visited, state = state)
            } finally {
                recycleCompat(root)
            }
        }

        val btnBounds = state.buttonBounds
        val selectedPrice = if (collectPrices) {
            selectBottomBarPrice(state.priceCandidates, btnBounds)
        } else {
            null
        }

        return CheckoutSnapshot(
            hasWatchButton = btnBounds != null,
            buttonBounds = btnBounds,
            isLoading = state.isLoading,
            selectedPrice = selectedPrice
        )
    }

    /**
     * Pure selector for the UI Checkout Probe target package: prefers a Shopee package
     * whose window contains the probe pin coordinates, otherwise falls back to whichever
     * Shopee package is currently visible.
     */
    internal fun selectShopeePackageForProbe(
        windowsAtPoint: List<String>,
        allVisibleShopeePackages: List<String>
    ): String? {
        return windowsAtPoint.firstOrNull { it in SHOPEE_PACKAGES }
            ?: allVisibleShopeePackages.firstOrNull { it in SHOPEE_PACKAGES }
    }

    /**
     * Returns true if the inspected node looks like the `"Buat Pesanan"` order button.
     * Used as a safety guard so the UI Checkout Probe never accidentally taps it.
     */
    internal fun isOrderButtonNode(info: InspectedNodeInfo?): Boolean {
        if (info == null) return false
        val needle = SplitConfig.DEFAULT_WAIT_TEXT
        return info.text?.contains(needle, ignoreCase = true) == true ||
            info.contentDescription?.contains(needle, ignoreCase = true) == true
    }

    /**
     * Detects which Shopee package (`com.shopee.id` or `com.shopee.lite.id`) owns the window
     * at raw screen coordinates ([targetX], [targetY]), falling back to whichever Shopee
     * package is currently visible in non-overlay interactive windows.
     */
    fun detectShopeePackageAt(
        windows: List<AccessibilityWindowInfo>,
        ownPackageName: String,
        targetX: Int,
        targetY: Int
    ): String? {
        val windowBounds = Rect()
        val ordered = windows.sortedByDescending { it.layer }
        val atPoint = mutableListOf<String>()
        val allVisible = mutableListOf<String>()

        for (window in ordered) {
            if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                continue
            }
            val root = runCatching { window.root }.getOrNull() ?: continue
            try {
                runCatching { root.refresh() }
                val pkg = root.packageName?.toString() ?: continue
                if (pkg == ownPackageName) continue
                if (pkg in SHOPEE_PACKAGES) {
                    allVisible.add(pkg)
                    window.getBoundsInScreen(windowBounds)
                    if (windowBounds.contains(targetX, targetY)) {
                        atPoint.add(pkg)
                    }
                }
            } finally {
                recycleCompat(root)
            }
        }

        return selectShopeePackageForProbe(
            windowsAtPoint = atPoint,
            allVisibleShopeePackages = allVisible
        )
    }

    /**
     * Pure selector for probe leave-detection anchors (`tLeave`): prefers the exact text or
     * contentDescription of the tapped node under the probe pin when non-empty; otherwise falls
     * back to distinct non-empty visible texts captured in the `±200x±100px` pre-tap box.
     * Returned strings are whitespace-normalized and lowercased for fast poll matching.
     */
    internal fun selectProbeLeaveAnchors(
        nodeAtPinText: String?,
        nodeAtPinDesc: String?,
        boxTexts: Collection<String>
    ): Set<String> {
        val normText = ClickSchedule.normalizeClaimedText(nodeAtPinText)
        if (normText.isNotEmpty()) {
            return setOf(normText.lowercase(Locale.ROOT))
        }
        val normDesc = ClickSchedule.normalizeClaimedText(nodeAtPinDesc)
        if (normDesc.isNotEmpty()) {
            return setOf(normDesc.lowercase(Locale.ROOT))
        }
        val anchors = LinkedHashSet<String>()
        for (raw in boxTexts) {
            val norm = ClickSchedule.normalizeClaimedText(raw)
            if (norm.isNotEmpty()) {
                anchors.add(norm.lowercase(Locale.ROOT))
                if (anchors.size >= MAX_PROBE_LEAVE_ANCHORS) break
            }
        }
        return anchors
    }

    /**
     * Snapshots distinct visible non-empty texts intersecting a bounding box centered on
     * ([centerX], [centerY]) with half-extents ([halfWidthPx], [halfHeightPx]), scoped
     * strictly to [targetPackage] (excluding [ownPackageName] and accessibility overlays).
     */
    fun captureProbeAnchorTexts(
        windows: List<AccessibilityWindowInfo>,
        targetPackage: String,
        ownPackageName: String,
        centerX: Int,
        centerY: Int,
        halfWidthPx: Int = PROBE_LEAVE_BOX_HALF_WIDTH_PX,
        halfHeightPx: Int = PROBE_LEAVE_BOX_HALF_HEIGHT_PX
    ): List<String> {
        val box = createCenteredBox(centerX, centerY, halfWidthPx, halfHeightPx)
        val boxRect = Rect(box.left, box.top, box.right, box.bottom)
        val windowRect = Rect()
        val rect = Rect()
        val collected = mutableListOf<String>()
        val seenLower = HashSet<String>()

        for (window in windows) {
            if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                continue
            }
            val root = runCatching { window.root }.getOrNull() ?: continue
            try {
                val initialPkg = root.packageName?.toString()
                if (initialPkg == ownPackageName || initialPkg != targetPackage) {
                    continue
                }
                runCatching { root.refresh() }
                val rootPkg = root.packageName?.toString()
                if (rootPkg == ownPackageName || rootPkg != targetPackage) {
                    continue
                }
                window.getBoundsInScreen(windowRect)
                if (!Rect.intersects(windowRect, boxRect)) {
                    continue
                }
                val visited = IntArray(1)
                collectProbeAnchorsRecursive(root, boxRect, rect, depth = 0, visited = visited, seenLower = seenLower, out = collected)
            } finally {
                recycleCompat(root)
            }
        }
        return collected
    }

    private fun collectProbeAnchorsRecursive(
        node: AccessibilityNodeInfo,
        boxRect: Rect,
        rect: Rect,
        depth: Int,
        visited: IntArray,
        seenLower: HashSet<String>,
        out: MutableList<String>
    ) {
        if (depth > MAX_TRAVERSAL_DEPTH || visited[0] >= MAX_VISITED_NODES || out.size >= MAX_PROBE_LEAVE_ANCHORS) {
            return
        }
        visited[0]++

        if (!node.isVisibleToUser) {
            return
        }

        node.getBoundsInScreen(rect)
        val intersectsBox = !rect.isEmpty && Rect.intersects(rect, boxRect)
        if (depth > 0 && !intersectsBox && !rect.isEmpty) {
            return
        }

        if (intersectsBox) {
            val normText = ClickSchedule.normalizeClaimedText(node.text?.toString())
            if (normText.isNotEmpty() && seenLower.add(normText.lowercase(Locale.ROOT))) {
                out.add(normText)
            } else if (normText.isEmpty()) {
                val normDesc = ClickSchedule.normalizeClaimedText(node.contentDescription?.toString())
                if (normDesc.isNotEmpty() && seenLower.add(normDesc.lowercase(Locale.ROOT))) {
                    out.add(normDesc)
                }
            }
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (visited[0] >= MAX_VISITED_NODES || out.size >= MAX_PROBE_LEAVE_ANCHORS) break
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            try {
                collectProbeAnchorsRecursive(child, boxRect, rect, depth + 1, visited, seenLower, out)
            } finally {
                recycleCompat(child)
            }
        }
    }

    /**
     * Like [scanCheckoutWindows], but scoped strictly to [targetPackage] (excluding
     * [ownPackageName] and accessibility overlays) and performs best-effort `root.refresh()`
     * without ever dropping a window when `refresh()` returns false.
     *
     * When [anchorTextsLower] is non-empty, also reports via [CheckoutSnapshot.anyAnchorVisible]
     * whether any of those pre-tap normalized lowercase anchor texts remain visible in the same
     * single traversal pass (used to record `tLeave`).
     */
    fun scanCheckoutWindowsForProbe(
        windows: List<AccessibilityWindowInfo>,
        targetPackage: String,
        ownPackageName: String,
        targetText: String = SplitConfig.DEFAULT_WAIT_TEXT,
        collectPrices: Boolean = true,
        anchorTextsLower: Set<String> = emptySet()
    ): CheckoutSnapshot {
        val needle = targetText.trim()
        val state = CheckoutScanState(
            needle = needle,
            collectPrices = collectPrices,
            anchorTextsLower = anchorTextsLower
        )

        for (window in windows) {
            if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                continue
            }

            val root = runCatching { window.root }.getOrNull() ?: continue
            try {
                val initialPkg = root.packageName?.toString()
                if (initialPkg == ownPackageName || initialPkg != targetPackage) {
                    continue
                }
                // Best-effort refresh so cached trees stay current; never drop if refresh() returns false.
                runCatching { root.refresh() }
                val rootPkg = root.packageName?.toString()
                if (rootPkg == ownPackageName || rootPkg != targetPackage) {
                    continue
                }
                val visited = IntArray(1)
                scanCheckoutRecursive(root, depth = 0, visited = visited, state = state)
            } finally {
                recycleCompat(root)
            }
        }

        val btnBounds = state.buttonBounds
        val selectedPrice = if (collectPrices) {
            selectBottomBarPrice(state.priceCandidates, btnBounds)
        } else {
            null
        }

        return CheckoutSnapshot(
            hasWatchButton = btnBounds != null,
            buttonBounds = btnBounds,
            isLoading = state.isLoading,
            selectedPrice = selectedPrice,
            anyAnchorVisible = if (anchorTextsLower.isEmpty()) true else state.anyAnchorVisible
        )
    }

    /**
     * Checks whether any visible node in any window belonging to [targetPackage]
     * contains the loading keyword ("memuat", case-insensitive).
     */
    fun hasLoadingTextInPackage(
        windows: List<AccessibilityWindowInfo>,
        targetPackage: String
    ): Boolean {
        for (window in windows) {
            if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                continue
            }

            val root = runCatching { window.root }.getOrNull() ?: continue
            try {
                if (root.packageName?.toString() != targetPackage) {
                    continue
                }
                val visited = IntArray(1)
                if (searchLoadingRecursive(root, depth = 0, visited = visited)) {
                    return true
                }
            } finally {
                recycleCompat(root)
            }
        }
        return false
    }

    /**
     * Checks whether any active non-overlay accessibility window belongs to Android's
     * Permission Controller package.
     */
    fun hasPermissionControllerWindow(windows: List<AccessibilityWindowInfo>): Boolean {
        for (window in windows) {
            if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                continue
            }
            val root = runCatching { window.root }.getOrNull() ?: continue
            try {
                if (isPermissionControllerPackage(root.packageName?.toString())) {
                    return true
                }
            } finally {
                recycleCompat(root)
            }
        }
        return false
    }

    /**
     * Single-pass T1 scan over all non-overlay interactive windows:
     * - Detects Permission Controller windows (`hasPermissionWindow`).
     * - Scoped to [targetPackage] (excluding [ownPackageName]), collects visible nodes with
     *   non-empty `text` or `contentDescription` whose `boundsInScreen` intersects the T1 box
     *   via [Rect.intersects] (NOT center-point containment).
     * - Checks exact button-state keyword match in the T1 box without requiring `isClickable`.
     * - Checks "Klaim" node presence and enabled state in the T1 box for the pause guard.
     * - Checks optional popup/toast substring match across all windows of [targetPackage].
     */
    fun scanT1Windows(
        windows: List<AccessibilityWindowInfo>,
        targetPackage: String,
        ownPackageName: String,
        centerX: Int,
        centerY: Int,
        buttonKeywords: List<String>,
        popupKeywords: List<String>,
        collectVisibleTexts: Boolean = false,
        halfWidthPx: Int = SplitConfig.T1_CLAIM_BOX_HALF_WIDTH_PX,
        halfHeightPx: Int = SplitConfig.T1_CLAIM_BOX_HALF_HEIGHT_PX
    ): T1WindowSnapshot {
        val box = createCenteredBox(centerX, centerY, halfWidthPx, halfHeightPx)
        val boxRect = Rect(box.left, box.top, box.right, box.bottom)
        val windowRect = Rect()
        val scanFullTree = popupKeywords.isNotEmpty() || collectVisibleTexts
        val state = T1ScanState(
            boxRect = boxRect,
            buttonKeywords = buttonKeywords,
            popupKeywords = popupKeywords,
            collectVisibleTexts = collectVisibleTexts
        )

        for (window in windows) {
            if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                continue
            }

            val root = runCatching { window.root }.getOrNull() ?: continue
            try {
                val initialPkg = root.packageName?.toString()
                if (isPermissionControllerPackage(initialPkg)) {
                    state.hasPermissionWindow = true
                    continue
                }
                if (initialPkg == ownPackageName || initialPkg != targetPackage) {
                    continue
                }

                // Best-effort refresh so cached trees stay fresh, but never drop a com.shopee.id
                // root when refresh() returns false (common on React Native / transition frames).
                runCatching { root.refresh() }

                val rootPkg = root.packageName?.toString()
                if (isPermissionControllerPackage(rootPkg)) {
                    state.hasPermissionWindow = true
                    continue
                }
                if (rootPkg == ownPackageName || rootPkg != targetPackage) {
                    continue
                }

                window.getBoundsInScreen(windowRect)
                val windowIntersectsBox = Rect.intersects(windowRect, boxRect)
                if (!windowIntersectsBox && !scanFullTree) {
                    continue
                }

                val visited = IntArray(1)
                scanT1Recursive(
                    node = root,
                    windowIntersectsBox = windowIntersectsBox,
                    scanFullTree = scanFullTree,
                    depth = 0,
                    visited = visited,
                    state = state
                )
            } finally {
                recycleCompat(root)
            }
        }

        return T1WindowSnapshot(
            hasPermissionWindow = state.hasPermissionWindow,
            matchedButtonKeyword = state.matchedButtonKeyword,
            matchedButtonNode = state.matchedButtonNode,
            matchedPopupKeyword = state.matchedPopupKeyword,
            matchedPopupLabel = state.matchedPopupLabel,
            hasEnabledKlaimInBox = state.hasEnabledKlaimInBox,
            hasAnyKlaimInBox = state.hasAnyKlaimInBox,
            boxNodes = state.boxNodes,
            boxTexts = state.boxTexts,
            outsideBoxTexts = state.outsideBoxTexts,
            allVisibleTexts = state.allVisibleTexts
        )
    }

    private class T1ScanState(
        val boxRect: Rect,
        val buttonKeywords: List<String>,
        val popupKeywords: List<String>,
        val collectVisibleTexts: Boolean,
        var hasPermissionWindow: Boolean = false,
        var matchedButtonKeyword: String? = null,
        var matchedButtonNode: T1BoxNode? = null,
        var matchedPopupKeyword: String? = null,
        var matchedPopupLabel: String? = null,
        var hasEnabledKlaimInBox: Boolean = false,
        var hasAnyKlaimInBox: Boolean = false,
        val boxNodes: MutableList<T1BoxNode> = mutableListOf(),
        val boxTexts: MutableList<String> = mutableListOf(),
        val boxTextsLower: HashSet<String> = HashSet(),
        val outsideBoxTexts: MutableList<String> = mutableListOf(),
        val outsideBoxTextsLower: HashSet<String> = HashSet(),
        val allVisibleTexts: MutableList<String> = mutableListOf(),
        val allVisibleTextsLower: HashSet<String> = HashSet(),
        val rect: Rect = Rect()
    )

    private fun scanT1Recursive(
        node: AccessibilityNodeInfo,
        windowIntersectsBox: Boolean,
        scanFullTree: Boolean,
        depth: Int,
        visited: IntArray,
        state: T1ScanState
    ) {
        if (depth > MAX_TRAVERSAL_DEPTH || visited[0] >= MAX_VISITED_NODES) {
            return
        }
        visited[0]++

        if (!node.isVisibleToUser) {
            return
        }

        var intersectsBox = false
        var rectIsEmpty = true
        if (windowIntersectsBox) {
            node.getBoundsInScreen(state.rect)
            rectIsEmpty = state.rect.isEmpty
            intersectsBox = !rectIsEmpty && Rect.intersects(state.rect, state.boxRect)
            if (depth > 0 && !intersectsBox && !rectIsEmpty && !scanFullTree) {
                return
            }
        }

        val textStr = node.text?.toString()
        val descStr = node.contentDescription?.toString()

        if (state.collectVisibleTexts) {
            collectPageTextCandidate(textStr, intersectsBox, state)
            collectPageTextCandidate(descStr, intersectsBox, state)
        }

        if (intersectsBox) {
            val normText = ClickSchedule.normalizeClaimedText(textStr)
            val normDesc = ClickSchedule.normalizeClaimedText(descStr)
            if (normText.isNotEmpty() || normDesc.isNotEmpty()) {
                val bounds = ScreenBounds(
                    left = state.rect.left,
                    top = state.rect.top,
                    right = state.rect.right,
                    bottom = state.rect.bottom
                )
                val enabled = node.isEnabled
                val boxNode = T1BoxNode(
                    text = textStr,
                    contentDescription = descStr,
                    isEnabled = enabled,
                    isClickable = node.isClickable,
                    bounds = bounds
                )
                if (state.boxNodes.size < MAX_T1_BOX_NODES) {
                    state.boxNodes.add(boxNode)
                }

                if (state.matchedButtonKeyword == null && state.buttonKeywords.isNotEmpty()) {
                    val btnHit = findMatchingClaimedButtonKeyword(
                        nodeText = textStr,
                        contentDescription = descStr,
                        isVisibleToUser = true,
                        keywords = state.buttonKeywords
                    )
                    if (btnHit != null) {
                        state.matchedButtonKeyword = btnHit
                        state.matchedButtonNode = boxNode
                    }
                }

                if (matchesKlaimButtonKeyword(textStr, descStr, isVisibleToUser = true)) {
                    state.hasAnyKlaimInBox = true
                    if (enabled) {
                        state.hasEnabledKlaimInBox = true
                    }
                }
            }
        }

        if (state.matchedPopupKeyword == null && state.popupKeywords.isNotEmpty()) {
            val popupHit = findMatchingClaimedPopupKeyword(
                nodeText = textStr,
                contentDescription = descStr,
                isVisibleToUser = true,
                keywords = state.popupKeywords
            )
            if (popupHit != null) {
                state.matchedPopupKeyword = popupHit
                val label = ClickSchedule.normalizeClaimedText(textStr)
                    .ifEmpty { ClickSchedule.normalizeClaimedText(descStr) }
                state.matchedPopupLabel = label
            }
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (visited[0] >= MAX_VISITED_NODES) break
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            try {
                scanT1Recursive(
                    node = child,
                    windowIntersectsBox = windowIntersectsBox,
                    scanFullTree = scanFullTree,
                    depth = depth + 1,
                    visited = visited,
                    state = state
                )
            } finally {
                recycleCompat(child)
            }
        }
    }

    private fun collectPageTextCandidate(
        raw: String?,
        intersectsBox: Boolean,
        state: T1ScanState
    ) {
        if (intersectsBox) {
            val boxNorm = normalizeBoxSwapText(raw)
            if (boxNorm != null && state.boxTextsLower.add(boxNorm.lowercase(Locale.ROOT))) {
                state.boxTexts.add(boxNorm)
            }
        }
        val norm = normalizePageAnchorText(raw) ?: return
        val lower = norm.lowercase(Locale.ROOT)
        if (state.allVisibleTextsLower.add(lower)) {
            state.allVisibleTexts.add(norm)
        }
        if (!intersectsBox && state.outsideBoxTextsLower.add(lower)) {
            state.outsideBoxTexts.add(norm)
        }
    }

    /**
     * Primary claimed check: returns true when any visible node belonging to [targetPackage]
     * (excluding [ownPackageName] and accessibility overlay windows) whose `boundsInScreen`
     * INTERSECTS a box centered on ([centerX], [centerY]) with half-extents ([halfWidthPx],
     * [halfHeightPx]) matches any of [keywords] (whitespace-normalized, case-insensitive exact
     * match against `text` or `contentDescription`).
     */
    fun hasClaimedKeywordInBox(
        windows: List<AccessibilityWindowInfo>,
        targetPackage: String,
        ownPackageName: String,
        centerX: Int,
        centerY: Int,
        keywords: List<String>,
        halfWidthPx: Int = SplitConfig.T1_CLAIM_BOX_HALF_WIDTH_PX,
        halfHeightPx: Int = SplitConfig.T1_CLAIM_BOX_HALF_HEIGHT_PX
    ): Boolean {
        if (keywords.isEmpty()) return false
        return scanT1Windows(
            windows = windows,
            targetPackage = targetPackage,
            ownPackageName = ownPackageName,
            centerX = centerX,
            centerY = centerY,
            buttonKeywords = keywords,
            popupKeywords = emptyList(),
            halfWidthPx = halfWidthPx,
            halfHeightPx = halfHeightPx
        ).matchedButtonKeyword != null
    }

    /**
     * Fast-path popup/toast claimed check: scans ALL non-overlay windows belonging to
     * [targetPackage] (excluding [ownPackageName], with NO bounding box restriction) for any
     * visible node whose `text` or `contentDescription` matches [keywords] via
     * whitespace-normalized case-insensitive substring (`contains`) match.
     */
    fun hasClaimedPopupKeywordInWindows(
        windows: List<AccessibilityWindowInfo>,
        targetPackage: String,
        ownPackageName: String,
        keywords: List<String>
    ): Boolean {
        if (keywords.isEmpty()) return false
        for (window in windows) {
            if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                continue
            }

            val root = runCatching { window.root }.getOrNull() ?: continue
            try {
                val rootPkg = root.packageName?.toString()
                if (rootPkg == ownPackageName || rootPkg != targetPackage) {
                    continue
                }
                val visited = IntArray(1)
                if (searchClaimedPopupRecursive(root, keywords, depth = 0, visited = visited)) {
                    return true
                }
            } finally {
                recycleCompat(root)
            }
        }
        return false
    }

    private fun searchClaimedPopupRecursive(
        node: AccessibilityNodeInfo,
        keywords: List<String>,
        depth: Int,
        visited: IntArray
    ): Boolean {
        if (depth > MAX_TRAVERSAL_DEPTH || visited[0] >= MAX_VISITED_NODES) {
            return false
        }
        visited[0]++

        if (!node.isVisibleToUser) {
            return false
        }

        if (matchesClaimedPopupKeyword(
                nodeText = node.text?.toString(),
                contentDescription = node.contentDescription?.toString(),
                isVisibleToUser = true,
                keywords = keywords
            )
        ) {
            return true
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (visited[0] >= MAX_VISITED_NODES) break
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            try {
                if (searchClaimedPopupRecursive(child, keywords, depth + 1, visited)) {
                    return true
                }
            } finally {
                recycleCompat(child)
            }
        }
        return false
    }

    private class CheckoutScanState(
        val needle: String,
        val collectPrices: Boolean,
        val anchorTextsLower: Set<String> = emptySet(),
        var buttonBounds: ScreenBounds? = null,
        var isLoading: Boolean = false,
        var anyAnchorVisible: Boolean = false,
        val priceCandidates: MutableList<PriceCandidate> = mutableListOf(),
        val rect: Rect = Rect()
    )

    private fun scanCheckoutRecursive(
        node: AccessibilityNodeInfo,
        depth: Int,
        visited: IntArray,
        state: CheckoutScanState
    ) {
        if (depth > MAX_TRAVERSAL_DEPTH || visited[0] >= MAX_VISITED_NODES) {
            return
        }
        visited[0]++

        if (!node.isVisibleToUser) {
            return
        }

        val textStr = node.text?.toString()
        val descStr = node.contentDescription?.toString()

        if (!state.anyAnchorVisible && state.anchorTextsLower.isNotEmpty()) {
            val normText = ClickSchedule.normalizeClaimedText(textStr)
            if (normText.isNotEmpty() && normText.lowercase(Locale.ROOT) in state.anchorTextsLower) {
                state.anyAnchorVisible = true
            } else {
                val normDesc = ClickSchedule.normalizeClaimedText(descStr)
                if (normDesc.isNotEmpty() && normDesc.lowercase(Locale.ROOT) in state.anchorTextsLower) {
                    state.anyAnchorVisible = true
                }
            }
        }

        if (!state.isLoading && containsLoadingKeyword(textStr, descStr, isVisibleToUser = true)) {
            state.isLoading = true
        }

        if (state.needle.isNotEmpty() && matchesWaitText(
                nodeText = textStr,
                targetText = state.needle,
                isEnabled = node.isEnabled,
                isVisibleToUser = true
            )
        ) {
            node.getBoundsInScreen(state.rect)
            val bounds = ScreenBounds(state.rect.left, state.rect.top, state.rect.right, state.rect.bottom)
            val current = state.buttonBounds
            if (current == null || bounds.bottom >= current.bottom) {
                state.buttonBounds = bounds
            }
        }

        if (state.collectPrices && isTextViewClass(node.className?.toString())) {
            val parsedAmount = parseRupiahPrice(textStr)
            if (parsedAmount != null) {
                node.getBoundsInScreen(state.rect)
                val bounds = ScreenBounds(state.rect.left, state.rect.top, state.rect.right, state.rect.bottom)
                state.priceCandidates.add(
                    PriceCandidate(
                        rawText = textStr!!.trim(),
                        amount = parsedAmount,
                        bounds = bounds
                    )
                )
            }
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (visited[0] >= MAX_VISITED_NODES) break
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            try {
                scanCheckoutRecursive(child, depth + 1, visited, state)
            } finally {
                recycleCompat(child)
            }
        }
    }

    private fun searchLoadingRecursive(
        node: AccessibilityNodeInfo,
        depth: Int,
        visited: IntArray
    ): Boolean {
        if (depth > MAX_TRAVERSAL_DEPTH || visited[0] >= MAX_VISITED_NODES) {
            return false
        }
        visited[0]++

        if (!node.isVisibleToUser) {
            return false
        }

        if (containsLoadingKeyword(
                nodeText = node.text?.toString(),
                contentDescription = node.contentDescription?.toString(),
                isVisibleToUser = true
            )
        ) {
            return true
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (visited[0] >= MAX_VISITED_NODES) break
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            try {
                if (searchLoadingRecursive(child, depth + 1, visited)) {
                    return true
                }
            } finally {
                recycleCompat(child)
            }
        }
        return false
    }

    /**
     * Inspects all interactive accessibility windows from [windows], skipping [ownPackageName]
     * and accessibility overlay windows, and returns the deepest visible node containing
     * raw screen coordinates ([targetX], [targetY]).
     */
    fun inspectAt(
        windows: List<AccessibilityWindowInfo>,
        ownPackageName: String,
        targetX: Int,
        targetY: Int
    ): InspectedNodeInfo? {
        val windowBounds = Rect()
        val orderedWindows = windows.sortedByDescending { it.layer }

        for (window in orderedWindows) {
            if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                continue
            }

            window.getBoundsInScreen(windowBounds)
            if (!windowBounds.contains(targetX, targetY)) {
                continue
            }

            val root = runCatching { window.root }.getOrNull() ?: continue
            try {
                if (root.packageName?.toString() == ownPackageName) {
                    continue
                }

                val state = SearchState()
                searchDeepestHit(
                    node = root,
                    targetX = targetX,
                    targetY = targetY,
                    depth = 0,
                    order = 0,
                    state = state
                )

                val winner = state.best?.info
                if (winner != null) {
                    return winner
                }
            } finally {
                recycleCompat(root)
            }
        }

        return null
    }

    private class Candidate(
        val info: InspectedNodeInfo,
        val depth: Int,
        val order: Int,
        val area: Long
    )

    private class SearchState {
        var visitedNodes = 0
        var best: Candidate? = null
        val rect = Rect()
    }

    private fun searchDeepestHit(
        node: AccessibilityNodeInfo,
        targetX: Int,
        targetY: Int,
        depth: Int,
        order: Int,
        state: SearchState
    ) {
        if (depth > MAX_TRAVERSAL_DEPTH || state.visitedNodes >= MAX_VISITED_NODES) {
            return
        }
        state.visitedNodes++

        if (!node.isVisibleToUser) {
            return
        }

        node.getBoundsInScreen(state.rect)
        val containsPoint = state.rect.contains(targetX, targetY)
        if (!containsPoint && depth > 0) {
            return
        }

        if (containsPoint) {
            val left = state.rect.left
            val top = state.rect.top
            val right = state.rect.right
            val bottom = state.rect.bottom
            val area = (right - left).toLong().coerceAtLeast(0L) *
                (bottom - top).toLong().coerceAtLeast(0L)
            val candidate = Candidate(
                info = InspectedNodeInfo(
                    packageName = node.packageName?.toString(),
                    className = node.className?.toString(),
                    viewIdResourceName = node.viewIdResourceName,
                    text = node.text?.toString(),
                    contentDescription = node.contentDescription?.toString(),
                    isClickable = node.isClickable,
                    isEnabled = node.isEnabled,
                    left = left,
                    top = top,
                    right = right,
                    bottom = bottom
                ),
                depth = depth,
                order = order,
                area = area
            )
            if (isBetterCandidate(candidate, state.best)) {
                state.best = candidate
            }
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (state.visitedNodes >= MAX_VISITED_NODES) break
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            try {
                searchDeepestHit(
                    node = child,
                    targetX = targetX,
                    targetY = targetY,
                    depth = depth + 1,
                    order = i,
                    state = state
                )
            } finally {
                recycleCompat(child)
            }
        }
    }

    private fun isBetterCandidate(candidate: Candidate, current: Candidate?): Boolean {
        if (current == null) return true
        return when {
            candidate.depth != current.depth -> candidate.depth > current.depth
            candidate.area != current.area -> candidate.area < current.area
            else -> candidate.order >= current.order
        }
    }

    private fun recycleCompat(node: AccessibilityNodeInfo?) {
        if (node == null) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            @Suppress("DEPRECATION")
            node.recycle()
        }
    }
}
