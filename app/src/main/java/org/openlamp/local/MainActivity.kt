package org.openlamp.local

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Wires the replaceable screen to the Bluetooth controller and Android lifecycle. */
class MainActivity : AppCompatActivity() {
    private lateinit var controller: LampController
    private lateinit var screen: LampScreen
    private lateinit var appearance: ThemeSettings
    private var pendingAction: (() -> Unit)? = null
    private var awaitingBluetoothEnable = false
    private var receiverRegistered = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        val required = requiredBluetoothPermissions()
        val allGranted = required.all { permission ->
            ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
        }
        val permanentlyDenied = !allGranted && required.any { permission ->
            ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED &&
                !shouldShowRequestPermissionRationale(permission)
        }
        controller.setPermissionPermanentlyDenied(permanentlyDenied)
        val readiness = controller.refreshBluetoothReadiness()
        when {
            readiness == BluetoothReadiness.READY -> consumePendingAction()
            readiness == BluetoothReadiness.BLUETOOTH_DISABLED && pendingAction != null -> {
                requestEnableBluetooth()
            }
            !allGranted -> pendingAction = null
        }
    }

    private val enableBluetoothLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val readiness = controller.refreshBluetoothReadiness()
            when (readiness) {
                BluetoothReadiness.READY -> {
                    awaitingBluetoothEnable = false
                    consumePendingAction()
                }
                BluetoothReadiness.BLUETOOTH_DISABLED -> {
                    // Wait for BluetoothAdapter.ACTION_STATE_CHANGED -> STATE_ON.
                    awaitingBluetoothEnable = true
                    controller.setBluetoothEnabling()
                }
                else -> {
                    awaitingBluetoothEnable = false
                    pendingAction = null
                }
            }
        } else {
            awaitingBluetoothEnable = false
            pendingAction = null
            controller.refreshBluetoothReadiness(forceStatusReset = true)
        }
    }

    private val appSettingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        val readiness = controller.refreshBluetoothReadiness()
        when {
            readiness == BluetoothReadiness.READY -> consumePendingAction()
            readiness == BluetoothReadiness.BLUETOOTH_DISABLED && pendingAction != null -> {
                requestEnableBluetooth()
            }
            else -> pendingAction = null
        }
    }

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_ON -> {
                    val readiness = controller.refreshBluetoothReadiness()
                    if (awaitingBluetoothEnable) {
                        awaitingBluetoothEnable = false
                        if (readiness == BluetoothReadiness.READY) {
                            consumePendingAction()
                        }
                    }
                }
                BluetoothAdapter.STATE_OFF,
                BluetoothAdapter.STATE_TURNING_OFF -> {
                    awaitingBluetoothEnable = false
                    pendingAction = null
                    controller.refreshBluetoothReadiness(forceStatusReset = true)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        appearance = ThemeSettings.load(getSharedPreferences(PREFS_APPEARANCE, MODE_PRIVATE))
        // Keep the Activity's full base theme stable; custom palettes belong to the screen.
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)
        controller = LampController(applicationContext, getSharedPreferences(PREFS_CONTROLLER, MODE_PRIVATE))
        renderScreen()
        screen.restoreScroll(savedInstanceState?.getInt(KEY_SCROLL_POSITION) ?: 0)
        controller.onStateChanged = { screen.update(it) }
        if (savedInstanceState == null &&
            controller.checkBluetoothReadiness() == BluetoothReadiness.PERMISSION_REQUIRED
        ) {
            launchBluetoothPermissionRequest()
        }
    }

    private fun renderScreen() {
        screen = LampScreen(
            this,
            controller.state,
            appearance,
            LampScreenCallbacks(
                onPower = { on ->
                    send(
                        if (on) LampCommand.ON else LampCommand.OFF,
                        getString(if (on) R.string.turn_on else R.string.turn_off),
                    )
                },
                onPair = { send(LampCommand.PAIR, getString(R.string.pair_action)) },
                onLightingEdited = { warmth, brightness, gestureEnded ->
                    handleLightingEdited(warmth, brightness, gestureEnded)
                },
                onApplyLighting = { warmth, brightness ->
                    controller.saveLightingValues(warmth, brightness)
                    runWithBluetoothReady { controller.applyLighting(warmth, brightness) }
                },
                onLightingApplyModeSelected = controller::selectLightingApplyMode,
                onTimerSelected = controller::selectTimer,
                onTimerCancelled = {
                    send(LampCommand.timer(0), getString(R.string.cancel_timer))
                },
                onTimer = { minutes ->
                    send(
                        LampCommand.timer(minutes),
                        if (minutes == 0) {
                            getString(R.string.cancel_timer)
                        } else {
                            getString(R.string.timer_action, minutes)
                        },
                    )
                },
                onModeSelected = controller::selectMode,
                onThemeChanged = { next ->
                    if (next != appearance) {
                        appearance = next
                        next.save(getSharedPreferences(PREFS_APPEARANCE, MODE_PRIVATE))
                        screen = screen.withAppearance(next)
                        updateWindowColors()
                    }
                },
                onBluetoothAction = ::handleBluetoothAction,
            ),
        )
        setContentView(screen.root)
        updateWindowColors()
    }

    private fun updateWindowColors() {
        val surface = screen.colors.surface
        val light = ColorUtils.calculateLuminance(surface) > 0.5
        val statusBarStyle = if (light) {
            SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        } else {
            SystemBarStyle.dark(Color.TRANSPARENT)
        }
        val navigationBarStyle = if (light) {
            SystemBarStyle.light(surface, surface)
        } else {
            SystemBarStyle.dark(surface)
        }
        enableEdgeToEdge(statusBarStyle, navigationBarStyle)
    }

    private fun handleLightingEdited(warmth: Int, brightness: Int, gestureEnded: Boolean) {
        when (controller.state.lightingApplyMode) {
            LightingApplyMode.MANUAL -> controller.editLighting(warmth, brightness, gestureEnded)
            LightingApplyMode.ON_RELEASE -> {
                if (gestureEnded) {
                    controller.saveLightingValues(warmth, brightness)
                    runWithBluetoothReady { controller.applyLighting(warmth, brightness) }
                } else {
                    controller.editLighting(warmth, brightness, false)
                }
            }
            LightingApplyMode.WHILE_SLIDING -> {
                if (controller.checkBluetoothReadiness() == BluetoothReadiness.READY) {
                    controller.editLighting(warmth, brightness, gestureEnded)
                } else {
                    controller.saveLightingValues(warmth, brightness)
                    if (gestureEnded) {
                        runWithBluetoothReady { controller.applyLighting(warmth, brightness) }
                    } else {
                        controller.refreshBluetoothReadiness()
                    }
                }
            }
        }
    }

    private fun send(command: LampCommand, action: String) {
        runWithBluetoothReady { controller.send(command, action) }
    }

    private fun handleBluetoothAction() {
        pendingAction = null
        awaitingBluetoothEnable = false
        when (controller.refreshBluetoothReadiness()) {
            BluetoothReadiness.PERMISSION_REQUIRED -> requestBluetoothPermissionsOrGuide()
            BluetoothReadiness.BLUETOOTH_DISABLED -> requestEnableBluetooth()
            BluetoothReadiness.READY,
            BluetoothReadiness.UNSUPPORTED,
            BluetoothReadiness.ADVERTISING_UNAVAILABLE -> Unit
        }
    }

    private fun runWithBluetoothReady(action: () -> Unit) {
        awaitingBluetoothEnable = false
        when (controller.refreshBluetoothReadiness()) {
            BluetoothReadiness.READY -> {
                pendingAction = null
                action()
            }
            BluetoothReadiness.PERMISSION_REQUIRED -> {
                pendingAction = action
                requestBluetoothPermissionsOrGuide()
            }
            BluetoothReadiness.BLUETOOTH_DISABLED -> {
                pendingAction = action
                requestEnableBluetooth()
            }
            BluetoothReadiness.UNSUPPORTED,
            BluetoothReadiness.ADVERTISING_UNAVAILABLE -> {
                pendingAction = null
            }
        }
    }

    private fun requestBluetoothPermissionsOrGuide() {
        if (controller.state.bluetoothPermissionPermanentlyDenied) {
            showPermissionSettingsDialog()
            return
        }
        launchBluetoothPermissionRequest()
    }

    private fun launchBluetoothPermissionRequest() {
        val required = requiredBluetoothPermissions()
        if (required.isNotEmpty() && !controller.hasBluetoothPermissions()) {
            permissionLauncher.launch(required)
        }
    }

    private fun requestEnableBluetooth() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) !=
                PackageManager.PERMISSION_GRANTED
        ) {
            requestBluetoothPermissionsOrGuide()
            return
        }
        try {
            enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        } catch (_: SecurityException) {
            pendingAction = null
            controller.refreshBluetoothReadiness(forceStatusReset = true)
        } catch (_: ActivityNotFoundException) {
            pendingAction = null
            controller.refreshBluetoothReadiness(forceStatusReset = true)
        }
    }

    private fun showPermissionSettingsDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.bluetooth_permission_rationale_title)
            .setMessage(R.string.bluetooth_permission_rationale_message)
            .setPositiveButton(R.string.open_app_settings) { _, _ -> openAppSettings() }
            .setNegativeButton(R.string.close) { _, _ -> pendingAction = null }
            .setOnCancelListener { pendingAction = null }
            .show()
    }

    private fun openAppSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null),
        )
        try {
            appSettingsLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            pendingAction = null
        }
    }

    private fun consumePendingAction() {
        val action = pendingAction ?: return
        pendingAction = null
        if (controller.refreshBluetoothReadiness() == BluetoothReadiness.READY) {
            action()
        }
    }

    override fun onStart() {
        super.onStart()
        if (!receiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                bluetoothStateReceiver,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        }
    }

    override fun onResume() {
        super.onResume()
        if (::screen.isInitialized) screen.startClock()
        if (::controller.isInitialized) {
            val readiness = controller.refreshBluetoothReadiness()
            if (awaitingBluetoothEnable && readiness == BluetoothReadiness.READY) {
                awaitingBluetoothEnable = false
                consumePendingAction()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::screen.isInitialized) {
            outState.putInt(KEY_SCROLL_POSITION, screen.scrollPosition)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        super.onPause()
        if (::controller.isInitialized) controller.cancel()
        if (::screen.isInitialized) screen.stopClock()
    }

    override fun onStop() {
        if (receiverRegistered) {
            unregisterReceiver(bluetoothStateReceiver)
            receiverRegistered = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        pendingAction = null
        if (::controller.isInitialized) controller.cancel()
        if (::screen.isInitialized) screen.dispose()
        super.onDestroy()
    }

    private companion object {
        const val PREFS_APPEARANCE = "appearance"
        const val PREFS_CONTROLLER = "controller"
        const val KEY_SCROLL_POSITION = "scroll_position"
    }
}
