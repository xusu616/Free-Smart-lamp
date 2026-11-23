package org.openlamp.local

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import java.security.SecureRandom
import java.util.Locale

enum class BluetoothReadiness {
    READY,
    UNSUPPORTED,
    PERMISSION_REQUIRED,
    BLUETOOTH_DISABLED,
    ADVERTISING_UNAVAILABLE,
}

data class LampState(
    val mode: Int = 4,
    val warmth: Int = 50,
    val brightness: Int = 100,
    val lightingApplyMode: LightingApplyMode = LightingApplyMode.MANUAL,
    val timerMinutes: Int = 30,
    val timerDeadline: Long = 0,
    val status: String = "",
    val bluetoothReadiness: BluetoothReadiness = BluetoothReadiness.READY,
    val bluetoothPermissionPermanentlyDenied: Boolean = false,
    val busy: Boolean = false,
    val sendingLighting: Boolean = false,
    val transmissionId: Int = 0,
    val sendDurationMillis: Long = 0,
)

internal interface BluetoothEnvironment {
    val isBleFeatureSupported: Boolean
    val hasAdapter: Boolean
    val requiresRuntimePermissions: Boolean
    val hasRequiredPermissions: Boolean
    val isBluetoothEnabled: Boolean
    val hasAdvertiser: Boolean
    fun advertiser(): BluetoothLeAdvertiser?
}

internal fun requiredBluetoothPermissions(): Array<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        arrayOf(
            Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.BLUETOOTH_CONNECT,
        )
    } else {
        emptyArray()
    }

internal fun evaluateBluetoothReadiness(env: BluetoothEnvironment): BluetoothReadiness = when {
    !env.isBleFeatureSupported || !env.hasAdapter -> BluetoothReadiness.UNSUPPORTED
    env.requiresRuntimePermissions && !env.hasRequiredPermissions -> BluetoothReadiness.PERMISSION_REQUIRED
    !env.isBluetoothEnabled -> BluetoothReadiness.BLUETOOTH_DISABLED
    !env.hasAdvertiser -> BluetoothReadiness.ADVERTISING_UNAVAILABLE
    else -> BluetoothReadiness.READY
}

@StringRes
internal fun resolveAdvertiseFailureStringRes(errorCode: Int, isBluetoothEnabled: Boolean): Int =
    when (errorCode) {
        AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE -> R.string.advertising_data_too_large
        AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> R.string.advertising_too_many
        AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED -> R.string.advertising_already_started
        AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> R.string.advertising_unavailable
        AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR -> {
            if (!isBluetoothEnabled) R.string.bluetooth_disabled else R.string.advertising_internal_error
        }
        else -> R.string.advertising_failed
    }

private class AndroidBluetoothEnvironment(private val context: Context) : BluetoothEnvironment {
    private val adapter
        get() = context.getSystemService(BluetoothManager::class.java)?.adapter

    override val isBleFeatureSupported: Boolean
        get() = context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)

    override val hasAdapter: Boolean
        get() = adapter != null

    override val requiresRuntimePermissions: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    override val hasRequiredPermissions: Boolean
        get() = requiredBluetoothPermissions().all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }

    override val isBluetoothEnabled: Boolean
        get() = adapter?.isEnabled == true

    override val hasAdvertiser: Boolean
        get() = advertiser() != null

    override fun advertiser(): BluetoothLeAdvertiser? =
        adapter?.takeIf { it.isEnabled }?.bluetoothLeAdvertiser
}

/** Owns preferences and Bluetooth. It has no dependency on any UI widget or Activity. */
class LampController private constructor(
    private val context: Context,
    private val prefs: SharedPreferences,
    private val bluetoothEnv: BluetoothEnvironment,
) {
    constructor(context: Context, prefs: SharedPreferences) : this(
        context = context.applicationContext ?: context,
        prefs = prefs,
        bluetoothEnv = AndroidBluetoothEnvironment(context.applicationContext ?: context),
    )

    private val handler = Handler(Looper.getMainLooper())
    private val random = SecureRandom()
    private var advertiser: BluetoothLeAdvertiser? = null
    private var activeCallback: AdvertiseCallback? = null
    private var generation = 0
    private val lightingUpdates = LightingUpdates()
    private val controllerId: Int
    var onStateChanged: (LampState) -> Unit = {}
    var state: LampState
        private set

    init {
        if (!prefs.contains(PREF_ID)) {
            var id: Int
            do {
                id = random.nextInt(0x1000000) and 0xFFFFF0FF.toInt()
            } while (id == 0)
            prefs.edit { putInt(PREF_ID, id) }
        }
        controllerId = prefs.getInt(PREF_ID, 0)
        if (prefs.getInt(PREF_PROTOCOL_REVISION, 0) < CURRENT_PROTOCOL_REVISION) {
            prefs.edit {
                putInt(PREF_MODE, DEFAULT_MODE)
                putInt(PREF_PROTOCOL_REVISION, CURRENT_PROTOCOL_REVISION)
            }
        }
        val initialReadiness = evaluateBluetoothReadiness(bluetoothEnv)
        val applyModeName = prefs.getString(PREF_LIGHTING_APPLY_MODE, null)
        state = LampState(
            mode = prefs.getInt(PREF_MODE, DEFAULT_MODE).coerceIn(0, 4),
            warmth = prefs.getInt(PREF_WARMTH, DEFAULT_WARMTH).coerceIn(0, 100),
            brightness = prefs.getInt(PREF_BRIGHTNESS, DEFAULT_BRIGHTNESS).coerceIn(1, 100),
            lightingApplyMode = LightingApplyMode.entries.firstOrNull { it.name == applyModeName }
                ?: LightingApplyMode.MANUAL,
            timerMinutes = prefs.getInt(PREF_TIMER_MINUTES, DEFAULT_TIMER_MINUTES).coerceIn(1, 720),
            timerDeadline = prefs.getLong(PREF_TIMER_DEADLINE, 0L),
            status = statusForReadiness(initialReadiness),
            bluetoothReadiness = initialReadiness,
        )
    }

    fun selectMode(mode: Int) {
        if (state.busy) return
        require(mode in 0..4)
        prefs.edit { putInt(PREF_MODE, mode) }
        update(state.copy(mode = mode))
    }

    fun selectLightingApplyMode(mode: LightingApplyMode) {
        if (state.busy && !state.sendingLighting) return
        lightingUpdates.discardPending()
        prefs.edit { putString(PREF_LIGHTING_APPLY_MODE, mode.name) }
        update(state.copy(lightingApplyMode = mode))
    }

    fun saveLightingValues(warmth: Int, brightness: Int) {
        if (state.busy && !state.sendingLighting) return
        saveLighting(LightingValues(warmth, brightness))
    }

    fun editLighting(warmth: Int, brightness: Int, gestureEnded: Boolean) {
        if (state.busy && !state.sendingLighting) return
        val values = LightingValues(warmth, brightness)
        saveLighting(values)
        when (state.lightingApplyMode) {
            LightingApplyMode.MANUAL -> Unit
            LightingApplyMode.ON_RELEASE -> if (gestureEnded) queueLighting(values, preview = false)
            LightingApplyMode.WHILE_SLIDING -> queueLighting(values, preview = !gestureEnded)
        }
    }

    fun applyLighting(warmth: Int, brightness: Int) {
        if (state.busy && !state.sendingLighting) return
        val values = LightingValues(warmth, brightness)
        saveLighting(values)
        queueLighting(values, preview = false)
    }

    private fun saveLighting(values: LightingValues) {
        val (warmth, brightness) = values
        if (state.warmth == warmth && state.brightness == brightness) return
        prefs.edit {
            putInt(PREF_WARMTH, warmth)
            putInt(PREF_BRIGHTNESS, brightness)
        }
        update(state.copy(warmth = warmth, brightness = brightness))
    }

    private fun queueLighting(values: LightingValues, preview: Boolean) {
        lightingUpdates.offer(LightingUpdate(values, preview))
        if (!state.busy) sendNextLighting()
    }

    private fun sendNextLighting() {
        val next = lightingUpdates.take() ?: return
        val started = sendNow(
            command = LampCommand.temperature(next.values.warmth, next.values.brightness),
            action = context.getString(R.string.lighting_action),
            preview = next.preview,
            lighting = true,
        )
        if (!started) {
            lightingUpdates.clear()
            if (state.busy || state.sendingLighting) {
                update(state.copy(busy = false, sendingLighting = false))
            }
        }
    }

    fun selectTimer(minutes: Int) {
        if (state.busy) return
        require(minutes in 1..720)
        prefs.edit { putInt(PREF_TIMER_MINUTES, minutes) }
        update(state.copy(timerMinutes = minutes))
    }

    fun hasBluetoothPermissions(): Boolean =
        !bluetoothEnv.requiresRuntimePermissions || bluetoothEnv.hasRequiredPermissions

    fun checkBluetoothReadiness(): BluetoothReadiness = evaluateBluetoothReadiness(bluetoothEnv)

    fun setPermissionPermanentlyDenied(denied: Boolean) {
        val readiness = checkBluetoothReadiness()
        val nextDenied = denied && readiness == BluetoothReadiness.PERMISSION_REQUIRED
        if (state.bluetoothPermissionPermanentlyDenied != nextDenied || state.bluetoothReadiness != readiness) {
            update(
                state.copy(
                    bluetoothReadiness = readiness,
                    bluetoothPermissionPermanentlyDenied = nextDenied,
                    status = if (readiness == BluetoothReadiness.READY) state.status else statusForReadiness(readiness),
                ),
            )
        }
    }

    fun setBluetoothEnabling() {
        if (state.busy) return
        if (checkBluetoothReadiness() == BluetoothReadiness.BLUETOOTH_DISABLED) {
            update(
                state.copy(
                    bluetoothReadiness = BluetoothReadiness.BLUETOOTH_DISABLED,
                    status = context.getString(R.string.bluetooth_enabling),
                ),
            )
        }
    }

    fun refreshBluetoothReadiness(forceStatusReset: Boolean = false): BluetoothReadiness {
        val readiness = checkBluetoothReadiness()
        val permanentlyDenied =
            state.bluetoothPermissionPermanentlyDenied && readiness == BluetoothReadiness.PERMISSION_REQUIRED
        if (state.busy) {
            if (readiness != BluetoothReadiness.READY) {
                cancelInternal()
                update(
                    state.copy(
                        busy = false,
                        sendingLighting = false,
                        bluetoothReadiness = readiness,
                        bluetoothPermissionPermanentlyDenied = permanentlyDenied,
                        status = statusForReadiness(readiness),
                    ),
                )
            } else if (state.bluetoothReadiness != readiness || state.bluetoothPermissionPermanentlyDenied != permanentlyDenied) {
                update(
                    state.copy(
                        bluetoothReadiness = readiness,
                        bluetoothPermissionPermanentlyDenied = permanentlyDenied,
                    ),
                )
            }
            return readiness
        }

        if (readiness != BluetoothReadiness.READY) {
            val enablingStatus = context.getString(R.string.bluetooth_enabling)
            val preserveEnablingStatus =
                !forceStatusReset &&
                    readiness == BluetoothReadiness.BLUETOOTH_DISABLED &&
                    state.status == enablingStatus
            val nextStatus = if (preserveEnablingStatus) enablingStatus else statusForReadiness(readiness)
            if (state.bluetoothReadiness != readiness ||
                state.bluetoothPermissionPermanentlyDenied != permanentlyDenied ||
                state.status != nextStatus
            ) {
                update(
                    state.copy(
                        bluetoothReadiness = readiness,
                        bluetoothPermissionPermanentlyDenied = permanentlyDenied,
                        status = nextStatus,
                    ),
                )
            }
        } else {
            val becameReady = state.bluetoothReadiness != BluetoothReadiness.READY
            val wasEnabling = state.status == context.getString(R.string.bluetooth_enabling)
            if (forceStatusReset || becameReady || wasEnabling || state.bluetoothPermissionPermanentlyDenied) {
                update(
                    state.copy(
                        bluetoothReadiness = BluetoothReadiness.READY,
                        bluetoothPermissionPermanentlyDenied = false,
                        status = context.getString(R.string.ready),
                    ),
                )
            }
        }
        return readiness
    }

    fun send(command: LampCommand, action: String) {
        if (state.busy) return
        lightingUpdates.clear()
        sendNow(command, action)
    }

    private fun sendNow(
        command: LampCommand,
        action: String,
        preview: Boolean = false,
        lighting: Boolean = false,
    ): Boolean {
        val readiness = refreshBluetoothReadiness()
        if (readiness != BluetoothReadiness.READY) {
            return false
        }
        val activeAdvertiser = bluetoothEnv.advertiser()
        if (activeAdvertiser == null) {
            refreshBluetoothReadiness(forceStatusReset = true)
            return false
        }
        stopAdvertisement()
        advertiser = activeAdvertiser

        val sequence = (prefs.getInt(PREF_SEQUENCE, 0) + 1) and 255
        prefs.edit { putInt(PREF_SEQUENCE, sequence) }

        val packets = mutableListOf<AdvertiseData>()
        try {
            val variants = if (state.mode == 0) AUTO_MODE_VARIANTS else listOf(state.mode)
            for (variant in variants) {
                var data: AdvertiseData? = null
                for (attempt in 0 until MAX_PACKET_ATTEMPTS) {
                    val candidate = advertisingData(
                        LampCodec.encode(variant, command, controllerId, sequence, 1 + random.nextInt(0xFFF5)),
                    )
                    if (candidate != null) {
                        data = candidate
                        break
                    }
                }
                packets.add(checkNotNull(data) { context.getString(R.string.packet_failed) })
            }
        } catch (error: Exception) {
            update(state.copy(status = context.getString(R.string.encoding_failed, error.message)))
            return false
        }

        val isPairing = command.code == LampCommand.CODE_PAIR
        val repeats = when {
            preview -> 1
            isPairing -> 8 / packets.size
            else -> maxOf(1, 4 / packets.size)
        }
        val transmission = List(repeats) { packets }.flatten()
        val holdMillis = when {
            preview -> PREVIEW_HOLD_MILLIS
            isPairing -> PAIRING_HOLD_MILLIS
            // One duration budget for the whole operation, including all retries and gaps.
            else -> (CONTROL_SEND_DURATION_MILLIS / transmission.size - PACKET_GAP_MILLIS).coerceAtLeast(1L)
        }
        val token = ++generation
        update(
            state.copy(
                busy = true,
                sendingLighting = lighting,
                transmissionId = token,
                status = context.getString(R.string.sending, action),
                sendDurationMillis = transmission.size * (holdMillis + PACKET_GAP_MILLIS),
            ),
        )
        startPacket(transmission, 0, command, action, token, holdMillis)
        return true
    }

    private fun advertisingData(payload: ByteArray): AdvertiseData? {
        val builder = AdvertiseData.Builder().setIncludeDeviceName(false).setIncludeTxPowerLevel(false)
        val seen = mutableSetOf<Int>()
        for (i in payload.indices step 2) {
            val word = (payload[i].toInt() and 255) or ((payload[i + 1].toInt() and 255) shl 8)
            if (!seen.add(word)) return null
            builder.addServiceUuid(ParcelUuid.fromString(String.format(Locale.ROOT, "%08x-0000-1000-8000-00805f9b34fb", word)))
        }
        return builder.build()
    }

    private fun startPacket(
        packets: List<AdvertiseData>,
        index: Int,
        command: LampCommand,
        action: String,
        token: Int,
        holdMillis: Long,
    ) {
        if (token != generation) return
        // A newer slider position can replace remaining retries of an older position.
        // In automatic compatibility mode, finish one pass through all four variants.
        val superseded = state.sendingLighting &&
            lightingUpdates.hasPending &&
            index > 0 &&
            (state.mode != 0 || index == packets.size)
        if (index == packets.size || superseded) {
            if (state.sendingLighting) {
                lightingUpdates.finish()
                if (lightingUpdates.hasPending) {
                    sendNextLighting()
                    return
                }
            }
            var completed = state.copy(
                busy = false,
                sendingLighting = false,
                status = context.getString(
                    if (command.code == LampCommand.CODE_PAIR) R.string.sent_pairing else R.string.sent,
                    action,
                ),
            )
            if (command.code == LampCommand.CODE_TIMER) {
                val minutes = command.arg0 or (command.arg1 shl 8)
                val deadline = if (minutes == 0) 0L else System.currentTimeMillis() + minutes * 60_000L
                prefs.edit { putLong(PREF_TIMER_DEADLINE, deadline) }
                completed = completed.copy(timerDeadline = deadline)
            }
            Log.i(TAG, "Advertising completed: $action")
            update(completed)
            return
        }

        if (!hasBluetoothPermissions() || !bluetoothEnv.isBluetoothEnabled) {
            refreshBluetoothReadiness()
            return
        }

        val currentAdvertiser = advertiser
        if (currentAdvertiser == null) {
            refreshBluetoothReadiness()
            return
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(ADVERTISE_TIMEOUT_MILLIS)
            .build()

        lateinit var callback: AdvertiseCallback
        val watchdog = Runnable {
            if (token == generation && activeCallback === callback) {
                fail(context.getString(R.string.advertising_timeout))
            }
        }
        callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                handler.post {
                    handler.removeCallbacks(watchdog)
                    if (token != generation || activeCallback !== callback) {
                        stopAdvertiserCallback(callback)
                        return@post
                    }
                    Log.i(TAG, "Advertising started: $action, packet $index")
                    handler.postDelayed(
                        {
                            if (token != generation) return@postDelayed
                            stopAdvertisement()
                            handler.postDelayed(
                                { startPacket(packets, index + 1, command, action, token, holdMillis) },
                                PACKET_GAP_MILLIS,
                            )
                        },
                        holdMillis,
                    )
                }
            }

            override fun onStartFailure(errorCode: Int) {
                handler.post {
                    handler.removeCallbacks(watchdog)
                    if (token != generation || activeCallback !== callback) return@post
                    activeCallback = null
                    Log.e(TAG, "Advertising failed: $action, errorCode=$errorCode")
                    val nextReadiness = if (errorCode == ADVERTISE_FAILED_FEATURE_UNSUPPORTED) {
                        BluetoothReadiness.ADVERTISING_UNAVAILABLE
                    } else {
                        checkBluetoothReadiness()
                    }
                    fail(advertiseFailureMessage(errorCode), nextReadiness)
                }
            }
        }
        activeCallback = callback
        handler.postDelayed(watchdog, WATCHDOG_TIMEOUT_MILLIS)
        try {
            startAdvertisingSafely(currentAdvertiser, settings, packets[index], callback)
        } catch (_: SecurityException) {
            handler.removeCallbacks(watchdog)
            activeCallback = null
            refreshBluetoothReadiness()
        } catch (error: IllegalStateException) {
            handler.removeCallbacks(watchdog)
            activeCallback = null
            if (!bluetoothEnv.isBluetoothEnabled) {
                refreshBluetoothReadiness()
            } else {
                fail(context.getString(R.string.send_failed, error.message ?: error.javaClass.simpleName))
            }
        } catch (error: RuntimeException) {
            handler.removeCallbacks(watchdog)
            activeCallback = null
            fail(context.getString(R.string.send_failed, error.message ?: error.javaClass.simpleName))
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertisingSafely(
        targetAdvertiser: BluetoothLeAdvertiser,
        settings: AdvertiseSettings,
        data: AdvertiseData,
        callback: AdvertiseCallback,
    ) {
        if (!hasAdvertisePermission()) throw SecurityException("Missing BLUETOOTH_ADVERTISE permission")
        targetAdvertiser.startAdvertising(settings, data, callback)
    }

    @SuppressLint("MissingPermission")
    private fun stopAdvertiserCallback(callback: AdvertiseCallback) {
        if (!hasAdvertisePermission()) return
        try {
            advertiser?.stopAdvertising(callback)
        } catch (_: RuntimeException) {
            // Ignore when adapter was turned off or already stopped.
        }
    }

    private fun hasAdvertisePermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) ==
                PackageManager.PERMISSION_GRANTED

    private fun stopAdvertisement() {
        activeCallback?.let(::stopAdvertiserCallback)
        activeCallback = null
    }

    private fun advertiseFailureMessage(errorCode: Int): String {
        val resId = resolveAdvertiseFailureStringRes(errorCode, bluetoothEnv.isBluetoothEnabled)
        return when (resId) {
            R.string.advertising_internal_error,
            R.string.advertising_failed -> context.getString(resId, errorCode)
            else -> context.getString(resId)
        }
    }

    private fun statusForReadiness(readiness: BluetoothReadiness): String = when (readiness) {
        BluetoothReadiness.READY -> context.getString(R.string.ready)
        BluetoothReadiness.UNSUPPORTED -> context.getString(R.string.bluetooth_unsupported)
        BluetoothReadiness.PERMISSION_REQUIRED -> context.getString(R.string.permission_required)
        BluetoothReadiness.BLUETOOTH_DISABLED -> context.getString(R.string.bluetooth_disabled)
        BluetoothReadiness.ADVERTISING_UNAVAILABLE -> context.getString(R.string.advertising_unavailable)
    }

    private fun fail(
        message: String,
        readiness: BluetoothReadiness = checkBluetoothReadiness(),
    ) {
        cancelInternal()
        update(
            state.copy(
                busy = false,
                sendingLighting = false,
                bluetoothReadiness = readiness,
                status = message,
            ),
        )
    }

    private fun cancelInternal() {
        ++generation
        lightingUpdates.clear()
        handler.removeCallbacksAndMessages(null)
        stopAdvertisement()
    }

    fun cancel() {
        cancelInternal()
        if (state.busy) {
            update(
                state.copy(
                    busy = false,
                    sendingLighting = false,
                    status = context.getString(R.string.send_paused),
                ),
            )
        }
    }

    private fun update(next: LampState) {
        state = next
        onStateChanged(next)
    }

    private companion object {
        const val TAG = "OpenLamp"
        const val PREF_ID = "id"
        const val PREF_PROTOCOL_REVISION = "protocol_revision"
        const val PREF_MODE = "mode"
        const val PREF_WARMTH = "warmth"
        const val PREF_BRIGHTNESS = "brightness"
        const val PREF_LIGHTING_APPLY_MODE = "lighting_apply_mode"
        const val PREF_TIMER_MINUTES = "timer_minutes"
        const val PREF_TIMER_DEADLINE = "timer_deadline"
        const val PREF_SEQUENCE = "sequence"

        const val CURRENT_PROTOCOL_REVISION = 1
        const val DEFAULT_MODE = 4
        const val DEFAULT_WARMTH = 50
        const val DEFAULT_BRIGHTNESS = 100
        const val DEFAULT_TIMER_MINUTES = 30
        const val MAX_PACKET_ATTEMPTS = 64
        const val ADVERTISE_TIMEOUT_MILLIS = 2000
        const val WATCHDOG_TIMEOUT_MILLIS = 2500L

        val AUTO_MODE_VARIANTS = listOf(4, 2, 3, 1)

        // Normal controls use four broadcasts totaling 500 ms; the UI reads this estimate.
        const val CONTROL_SEND_DURATION_MILLIS = 500L
        const val PREVIEW_HOLD_MILLIS = 160L
        const val PAIRING_HOLD_MILLIS = 500L
        const val PACKET_GAP_MILLIS = 20L
    }
}
