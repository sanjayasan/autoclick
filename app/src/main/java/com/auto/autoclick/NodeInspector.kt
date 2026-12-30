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

data class CheckoutSnapshot(
    val hasWatchButton: Boolean,
    val buttonBounds: ScreenBounds?,
    val isLoading: Boolean,
    val selectedPrice: PriceCandidate?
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
    val PERMISSION_CONTROLLER_PACKAGES: Set<String> = setOf(
        "com.google.android.permissioncontroller",
        "com.android.permissioncontroller"
    )
    const val LOADING_KEYWORD = "memuat"
    const val PRICE_TOO_HIGH_CONFIRM_INTERVAL_MS = 150L
    const val PRICE_TOO_HIGH_CONSECUTIVE_REQUIRED = 2

    private const val PRICE_RIGHT_PADDING_PX = 60
    private const val PRICE_TOP_PADDING_PX = 100
    private const val PRICE_BOTTOM_PADDING_PX = 120
    private const val MAX_TRAVERSAL_DEPTH = 64
    private const val MAX_VISITED_NODES = 4_000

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
        return a.left <= b.right && a.right >= b.left && a.top <= b.bottom && a.bottom >= b.top
    }

    internal fun isNodeCenterInBox(nodeBounds: ScreenBounds, box: ScreenBounds): Boolean {
        val cx = (nodeBounds.left + nodeBounds.right) / 2
        val cy = (nodeBounds.top + nodeBounds.bottom) / 2
        return cx in box.left..box.right && cy in box.top..box.bottom
    }

    internal fun isPermissionControllerPackage(packageName: String?): Boolean {
        return packageName != null && packageName in PERMISSION_CONTROLLER_PACKAGES
    }

    /**
     * Primary button-state claimed check: normalizes whitespace (so multi-line labels like
     * "Pakai\nNanti" match "Pakai Nanti") and requires case-insensitive EXACT match against
     * `text` or `contentDescription` to avoid false triggers from subtitles.
     */
    internal fun matchesClaimedButtonKeyword(
        nodeText: String?,
        contentDescription: String?,
        isVisibleToUser: Boolean,
        keywords: List<String>
    ): Boolean {
        if (!isVisibleToUser || keywords.isEmpty()) return false
        val normalizedText = ClickSchedule.normalizeClaimedText(nodeText)
        val normalizedDesc = ClickSchedule.normalizeClaimedText(contentDescription)
        if (normalizedText.isEmpty() && normalizedDesc.isEmpty()) return false
        for (keyword in keywords) {
            val needle = ClickSchedule.normalizeClaimedText(keyword)
            if (needle.isEmpty()) continue
            if (normalizedText.isNotEmpty() && normalizedText.equals(needle, ignoreCase = true)) return true
            if (normalizedDesc.isNotEmpty() && normalizedDesc.equals(needle, ignoreCase = true)) return true
        }
        return false
    }

    /**
     * Fast-path popup/toast claimed check: normalizes whitespace and performs case-insensitive
     * substring (`contains`) match against `text` or `contentDescription`.
     */
    internal fun matchesClaimedPopupKeyword(
        nodeText: String?,
        contentDescription: String?,
        isVisibleToUser: Boolean,
        keywords: List<String>
    ): Boolean {
        if (!isVisibleToUser || keywords.isEmpty()) return false
        val normalizedText = ClickSchedule.normalizeClaimedText(nodeText)
        val normalizedDesc = ClickSchedule.normalizeClaimedText(contentDescription)
        if (normalizedText.isEmpty() && normalizedDesc.isEmpty()) return false
        for (keyword in keywords) {
            val needle = ClickSchedule.normalizeClaimedText(keyword)
            if (needle.isEmpty()) continue
            if (normalizedText.isNotEmpty() && normalizedText.contains(needle, ignoreCase = true)) return true
            if (normalizedDesc.isNotEmpty() && normalizedDesc.contains(needle, ignoreCase = true)) return true
        }
        return false
    }

    internal fun matchesClaimedToastSince(
        toasts: List<Pair<String, Long>>,
        minElapsedMs: Long,
        keywords: List<String>
    ): Boolean {
        if (keywords.isEmpty() || toasts.isEmpty()) return false
        for ((text, elapsedMs) in toasts) {
            if (elapsedMs < minElapsedMs) continue
            if (matchesClaimedPopupKeyword(
                    nodeText = text,
                    contentDescription = null,
                    isVisibleToUser = true,
                    keywords = keywords
                )
            ) {
                return true
            }
        }
        return false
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
        val box = createCenteredBox(centerX, centerY, halfWidthPx, halfHeightPx)
        val windowRect = Rect()
        val nodeRect = Rect()

        for (window in windows) {
            if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                continue
            }

            window.getBoundsInScreen(windowRect)
            val windowBounds = ScreenBounds(windowRect.left, windowRect.top, windowRect.right, windowRect.bottom)
            if (!boundsIntersects(windowBounds, box)) {
                continue
            }

            val root = runCatching { window.root }.getOrNull() ?: continue
            try {
                val rootPkg = root.packageName?.toString()
                if (rootPkg == ownPackageName || rootPkg != targetPackage) {
                    continue
                }
                val visited = IntArray(1)
                if (searchClaimedButtonRecursive(root, box, keywords, depth = 0, visited = visited, rect = nodeRect)) {
                    return true
                }
            } finally {
                recycleCompat(root)
            }
        }
        return false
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

    private fun searchClaimedButtonRecursive(
        node: AccessibilityNodeInfo,
        box: ScreenBounds,
        keywords: List<String>,
        depth: Int,
        visited: IntArray,
        rect: Rect
    ): Boolean {
        if (depth > MAX_TRAVERSAL_DEPTH || visited[0] >= MAX_VISITED_NODES) {
            return false
        }
        visited[0]++

        if (!node.isVisibleToUser) {
            return false
        }

        node.getBoundsInScreen(rect)
        val nodeBounds = ScreenBounds(rect.left, rect.top, rect.right, rect.bottom)
        val intersectsBox = boundsIntersects(nodeBounds, box)
        if (depth > 0 && !intersectsBox) {
            return false
        }

        if (intersectsBox &&
            matchesClaimedButtonKeyword(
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
                if (searchClaimedButtonRecursive(child, box, keywords, depth + 1, visited, rect)) {
                    return true
                }
            } finally {
                recycleCompat(child)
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
        var buttonBounds: ScreenBounds? = null,
        var isLoading: Boolean = false,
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
