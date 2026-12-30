package com.auto.autoclick

/**
 * Lightweight bounded logger for the last Split Voucher T1 "Until claimed" run.
 * Keeps header/config lines pinned and drops oldest middle event lines so the
 * final output stays within [MAX_LINES] lines.
 */
class T1RunLogger(private val maxLines: Int = MAX_LINES) {

    private val lock = Any()
    private val configLines = mutableListOf<String>()
    private val eventLines = ArrayDeque<String>()
    private var initPageLineIndex = -1
    private var initialAnchorCount: Int = 0
    private var droppedLines = 0
    private var lastNonEmptyLabels: List<String> = emptyList()
    private val seenNonEmptyLabels = LinkedHashSet<String>()
    private var lastExitSummary: String? = null
    private var finishedText: String? = null

    fun start(
        t1X: Int,
        t1Y: Int,
        box: ScreenBounds,
        intervalMs: Long,
        maxMs: Long,
        pauseWhileClaiming: Boolean,
        triggerOnPageChange: Boolean,
        buttonKeywords: List<String>,
        popupKeywords: List<String>
    ) {
        synchronized(lock) {
            configLines.clear()
            eventLines.clear()
            initPageLineIndex = -1
            initialAnchorCount = 0
            droppedLines = 0
            lastNonEmptyLabels = emptyList()
            seenNonEmptyLabels.clear()
            lastExitSummary = null
            finishedText = null

            configLines.add("=== T1 Debug Log ===")
            configLines.add("T1: ($t1X,$t1Y) box=[${box.left},${box.top}][${box.right},${box.bottom}]")
            configLines.add(
                "cfg: interval=${intervalMs}ms max=${maxMs}ms " +
                    "pauseWhileClaiming=$pauseWhileClaiming triggerOnPageChange=$triggerOnPageChange"
            )
            configLines.add("btnKw: ${buttonKeywords.joinToString(", ")}")
            configLines.add("popKw: ${if (popupKeywords.isEmpty()) "(none)" else popupKeywords.joinToString(", ")}")
            if (triggerOnPageChange) {
                initPageLineIndex = configLines.size
                configLines.add("initPage: preSnap=pending boxTexts=0 anchors=0 class=(none)")
            }
        }
    }

    fun setInitialPageSnapshot(
        anchorCount: Int,
        className: String?,
        sampleAnchors: List<String> = emptyList(),
        preSnapshotBeforeTarget: Boolean = false,
        boxTextCount: Int = 0,
        snapshotRelMs: Long? = null,
        preSnapLabel: String? = null
    ) {
        synchronized(lock) {
            initialAnchorCount = anchorCount
            val classLabel = className?.takeIf { it.isNotBlank() } ?: "(none)"
            val relSuffix = snapshotRelMs?.let { "(${formatRelMs(it)})" } ?: ""
            val snapStatus = preSnapLabel
                ?: if (preSnapshotBeforeTarget) "beforeT0$relSuffix" else "afterTap1$relSuffix"
            val samplePart = if (sampleAnchors.isEmpty()) {
                ""
            } else {
                " sample=" + sampleAnchors.take(MAX_SAMPLE_ANCHORS).joinToString(", ") { "\"$it\"" }
            }
            val line = "initPage: preSnap=$snapStatus boxTexts=$boxTextCount anchors=$anchorCount class=$classLabel$samplePart"
            if (initPageLineIndex in configLines.indices) {
                configLines[initPageLineIndex] = line
            } else {
                initPageLineIndex = configLines.size
                configLines.add(line)
            }
            finishedText = null
        }
    }

    fun log(relMs: Long, message: String) {
        synchronized(lock) {
            appendEventLineLocked("${formatRelMs(relMs)} $message")
        }
    }

    fun logToast(relMs: Long, text: String) {
        val clean = ClickSchedule.normalizeClaimedText(text)
        if (clean.isEmpty()) return
        synchronized(lock) {
            appendEventLineLocked("${formatRelMs(relMs)} NOTIF \"$clean\"")
        }
    }

    fun recordBoxLabels(nodes: List<T1BoxNode>) {
        val labels = nodes.mapNotNull { it.primaryLabel() }.distinct()
        synchronized(lock) {
            lastNonEmptyLabels = labels
            for (label in labels) {
                if (seenNonEmptyLabels.size < MAX_UNIQUE_LABELS) {
                    seenNonEmptyLabels.add(label)
                }
            }
        }
    }

    fun logBox(relMs: Long, tag: String, nodes: List<T1BoxNode>) {
        val summary = if (nodes.isEmpty()) {
            "(empty)"
        } else {
            nodes.take(MAX_BOX_NODES_PER_LINE).joinToString(" | ") { it.formatCompact() } +
                if (nodes.size > MAX_BOX_NODES_PER_LINE) " (+${nodes.size - MAX_BOX_NODES_PER_LINE} more)" else ""
        }
        synchronized(lock) {
            appendEventLineLocked("${formatRelMs(relMs)} box[$tag]: $summary")
        }
    }

    fun finish(relMs: Long, exitReason: String) {
        synchronized(lock) {
            lastExitSummary = exitReason
            appendEventLineLocked("${formatRelMs(relMs)} EXIT: $exitReason")
            finishedText = formatLocked()
        }
    }

    fun getLogText(): String? {
        synchronized(lock) {
            if (configLines.isEmpty() && eventLines.isEmpty()) return null
            return finishedText ?: formatLocked()
        }
    }

    fun getLineCount(): Int {
        synchronized(lock) {
            if (configLines.isEmpty() && eventLines.isEmpty()) return 0
            val omitLine = if (droppedLines > 0) 1 else 0
            return configLines.size + omitLine + eventLines.size
        }
    }

    fun getInitialAnchorCount(): Int {
        synchronized(lock) {
            return initialAnchorCount
        }
    }

    fun getExitSummary(): String? {
        synchronized(lock) {
            return lastExitSummary
        }
    }

    /**
     * Short snippet for the `T1:FAIL (...)` status line, e.g.:
     * - `saw: "Pakai Nanti"`
     * - `box empty`
     */
    fun buildFailSnippet(): String {
        val candidates = synchronized(lock) {
            if (lastNonEmptyLabels.isNotEmpty()) {
                lastNonEmptyLabels
            } else {
                seenNonEmptyLabels.toList()
            }
        }
        if (candidates.isEmpty()) {
            return "box empty"
        }
        val joined = candidates.joinToString(", ")
        val truncated = if (joined.length > MAX_FAIL_SNIPPET_CHARS) {
            joined.take(MAX_FAIL_SNIPPET_CHARS - 1).trimEnd() + "…"
        } else {
            joined
        }
        return "saw: \"$truncated\""
    }

    private fun appendEventLineLocked(line: String) {
        val reservedForOmitLine = 1
        val eventBudget = (maxLines - configLines.size - reservedForOmitLine).coerceAtLeast(1)
        if (eventLines.size >= eventBudget) {
            eventLines.removeFirst()
            droppedLines++
        }
        eventLines.addLast(line)
        finishedText = null
    }

    private fun formatLocked(): String {
        return buildString {
            for (line in configLines) {
                appendLine(line)
            }
            if (droppedLines > 0) {
                appendLine("... ($droppedLines earlier lines omitted) ...")
            }
            for (line in eventLines) {
                appendLine(line)
            }
        }.trimEnd('\n')
    }

    private fun formatRelMs(relMs: Long): String {
        return if (relMs >= 0L) "+${relMs}ms" else "${relMs}ms"
    }

    companion object {
        const val MAX_LINES = 120
        private const val MAX_BOX_NODES_PER_LINE = 6
        private const val MAX_UNIQUE_LABELS = 16
        private const val MAX_SAMPLE_ANCHORS = 5
        private const val MAX_FAIL_SNIPPET_CHARS = 24
    }
}
