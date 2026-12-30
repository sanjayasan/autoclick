package com.auto.autoclick

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.textview.MaterialTextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var accessibilityStatusBadge: MaterialTextView
    private lateinit var accessibilitySettingsButton: MaterialButton
    private lateinit var batteryStatusBadge: MaterialTextView
    private lateinit var batteryOptimizationButton: MaterialButton
    private lateinit var floatingWindowPromptText: MaterialTextView

    private lateinit var launchBasicCard: MaterialCardView
    private lateinit var launchBasicActiveBadge: MaterialTextView
    private lateinit var launchBasicButton: MaterialButton

    private lateinit var launchSplitCard: MaterialCardView
    private lateinit var launchSplitActiveBadge: MaterialTextView
    private lateinit var launchSplitButton: MaterialButton

    private var uiScope: CoroutineScope? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val rootScrollView = findViewById<View>(R.id.rootScrollView)
        ViewCompat.setOnApplyWindowInsetsListener(rootScrollView) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(
                left = systemBars.left,
                top = systemBars.top,
                right = systemBars.right,
                bottom = systemBars.bottom
            )
            insets
        }

        accessibilityStatusBadge = findViewById(R.id.accessibilityStatusBadge)
        accessibilitySettingsButton = findViewById(R.id.accessibilitySettingsButton)
        batteryStatusBadge = findViewById(R.id.batteryStatusBadge)
        batteryOptimizationButton = findViewById(R.id.batteryOptimizationButton)
        floatingWindowPromptText = findViewById(R.id.floatingWindowPromptText)

        launchBasicCard = findViewById(R.id.launchBasicCard)
        launchBasicActiveBadge = findViewById(R.id.launchBasicActiveBadge)
        launchBasicButton = findViewById(R.id.launchBasicButton)

        launchSplitCard = findViewById(R.id.launchSplitCard)
        launchSplitActiveBadge = findViewById(R.id.launchSplitActiveBadge)
        launchSplitButton = findViewById(R.id.launchSplitButton)

        accessibilitySettingsButton.setOnClickListener {
            openAccessibilitySettings()
        }

        batteryOptimizationButton.setOnClickListener {
            openBatteryOptimizationSettings()
        }

        val toggleBasic = View.OnClickListener { toggleOverlay(OverlayKind.BASIC) }
        launchBasicCard.setOnClickListener(toggleBasic)
        launchBasicButton.setOnClickListener(toggleBasic)

        val toggleSplit = View.OnClickListener { toggleOverlay(OverlayKind.SPLIT) }
        launchSplitCard.setOnClickListener(toggleSplit)
        launchSplitButton.setOnClickListener(toggleSplit)
    }

    override fun onStart() {
        super.onStart()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        uiScope = scope
        scope.launch {
            combine(
                AutoClickAccessibilityService.isServiceConnected,
                AutoClickAccessibilityService.activeOverlay
            ) { connected, activeOverlay ->
                connected to activeOverlay
            }.collect { (connected, activeOverlay) ->
                updateServiceUi(connected, activeOverlay)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateServiceUi(
            AutoClickAccessibilityService.isServiceConnected.value,
            AutoClickAccessibilityService.activeOverlay.value
        )
        updateBatteryStatusUi()
    }

    override fun onStop() {
        uiScope?.cancel()
        uiScope = null
        super.onStop()
    }

    private fun toggleOverlay(kind: OverlayKind) {
        if (!AutoClickAccessibilityService.toggleOverlay(kind)) {
            Toast.makeText(
                this,
                R.string.floating_window_open_failed,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun updateServiceUi(connected: Boolean, activeOverlay: OverlayKind?) {
        if (connected) {
            accessibilityStatusBadge.setText(R.string.accessibility_status_active)
            applyPillColors(
                accessibilityStatusBadge,
                com.google.android.material.R.attr.colorPrimaryContainer,
                com.google.android.material.R.attr.colorOnPrimaryContainer
            )
            floatingWindowPromptText.visibility = View.GONE
        } else {
            accessibilityStatusBadge.setText(R.string.accessibility_status_inactive)
            applyPillColors(
                accessibilityStatusBadge,
                com.google.android.material.R.attr.colorErrorContainer,
                com.google.android.material.R.attr.colorOnErrorContainer
            )
            floatingWindowPromptText.visibility = View.VISIBLE
        }

        updateLauncherRow(
            card = launchBasicCard,
            activeBadge = launchBasicActiveBadge,
            button = launchBasicButton,
            serviceConnected = connected,
            isActive = connected && activeOverlay == OverlayKind.BASIC
        )
        updateLauncherRow(
            card = launchSplitCard,
            activeBadge = launchSplitActiveBadge,
            button = launchSplitButton,
            serviceConnected = connected,
            isActive = connected && activeOverlay == OverlayKind.SPLIT
        )
    }

    private fun updateLauncherRow(
        card: MaterialCardView,
        activeBadge: MaterialTextView,
        button: MaterialButton,
        serviceConnected: Boolean,
        isActive: Boolean
    ) {
        card.isEnabled = serviceConnected
        card.alpha = if (serviceConnected) 1.0f else 0.55f
        button.isEnabled = serviceConnected
        button.setText(if (isActive) R.string.launcher_action_close else R.string.launcher_action_open)

        if (isActive) {
            activeBadge.visibility = View.VISIBLE
            applyPillColors(
                activeBadge,
                com.google.android.material.R.attr.colorPrimaryContainer,
                com.google.android.material.R.attr.colorOnPrimaryContainer
            )
        } else {
            activeBadge.visibility = View.GONE
        }
    }

    private fun updateBatteryStatusUi() {
        val powerManager = getSystemService(POWER_SERVICE) as? PowerManager
        val isIgnoring = powerManager?.isIgnoringBatteryOptimizations(packageName) == true
        if (isIgnoring) {
            batteryStatusBadge.setText(R.string.battery_status_unrestricted)
            applyPillColors(
                batteryStatusBadge,
                com.google.android.material.R.attr.colorPrimaryContainer,
                com.google.android.material.R.attr.colorOnPrimaryContainer
            )
            batteryOptimizationButton.setText(R.string.battery_action_settings)
        } else {
            batteryStatusBadge.setText(R.string.battery_status_optimized)
            applyPillColors(
                batteryStatusBadge,
                com.google.android.material.R.attr.colorSurfaceVariant,
                com.google.android.material.R.attr.colorOnSurfaceVariant
            )
            batteryOptimizationButton.setText(R.string.battery_action_allow)
        }
    }

    private fun applyPillColors(view: MaterialTextView, backgroundAttr: Int, textAttr: Int) {
        val backgroundColor = MaterialColors.getColor(view, backgroundAttr)
        val textColor = MaterialColors.getColor(view, textAttr)
        ViewCompat.setBackgroundTintList(view, ColorStateList.valueOf(backgroundColor))
        view.setTextColor(textColor)
    }

    private fun openAccessibilitySettings() {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        if (!launchSafely(intent)) {
            launchSafely(Intent(Settings.ACTION_SETTINGS)) || showSettingsError()
        }
    }

    private fun openBatteryOptimizationSettings() {
        val powerManager = getSystemService(POWER_SERVICE) as? PowerManager
        val isIgnoring = powerManager?.isIgnoringBatteryOptimizations(packageName) == true
        val opened = if (!isIgnoring) {
            val requestIntent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            launchSafely(requestIntent) ||
                launchSafely(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } else {
            launchSafely(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
        if (!opened) {
            showSettingsError()
        }
    }

    private fun launchSafely(intent: Intent): Boolean {
        return try {
            startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }

    private fun showSettingsError(): Boolean {
        Toast.makeText(this, R.string.settings_open_failed, Toast.LENGTH_SHORT).show()
        return false
    }
}
