package com.auto.autoclick

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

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
    const val SHOPEE_LITE_PACKAGE = "com.shopee.lite.id"
    private const val MAX_TRAVERSAL_DEPTH = 64
    private const val MAX_VISITED_NODES = 2_000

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

    /**
     * Searches interactive accessibility windows scoped to [targetPackage] for a visible,
     * enabled node matching [targetText] (case-insensitive), ignoring accessibility overlays.
     */
    fun findTextInPackage(
        windows: List<AccessibilityWindowInfo>,
        targetPackage: String,
        targetText: String
    ): Boolean {
        val needle = targetText.trim()
        if (needle.isEmpty()) return false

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
                if (searchTextRecursive(root, needle, 0, visited)) {
                    return true
                }
            } finally {
                recycleCompat(root)
            }
        }
        return false
    }

    private fun searchTextRecursive(
        node: AccessibilityNodeInfo,
        needle: String,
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

        if (matchesWaitText(
                nodeText = node.text?.toString(),
                targetText = needle,
                isEnabled = node.isEnabled,
                isVisibleToUser = node.isVisibleToUser
            )
        ) {
            return true
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (visited[0] >= MAX_VISITED_NODES) break
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            try {
                if (searchTextRecursive(child, needle, depth + 1, visited)) {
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
