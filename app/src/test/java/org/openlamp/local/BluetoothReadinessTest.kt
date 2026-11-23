package org.openlamp.local

import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.BluetoothLeAdvertiser
import org.junit.Assert.assertEquals
import org.junit.Test

class BluetoothReadinessTest {
    private data class FakeBluetoothEnvironment(
        override val isBleFeatureSupported: Boolean = true,
        override val hasAdapter: Boolean = true,
        override val requiresRuntimePermissions: Boolean = true,
        override val hasRequiredPermissions: Boolean = true,
        override val isBluetoothEnabled: Boolean = true,
        override val hasAdvertiser: Boolean = true,
    ) : BluetoothEnvironment {
        override fun advertiser(): BluetoothLeAdvertiser? = null
    }

    @Test
    fun missingBleFeatureOrAdapterReportsUnsupportedBeforePermissions() {
        assertEquals(
            BluetoothReadiness.UNSUPPORTED,
            evaluateBluetoothReadiness(
                FakeBluetoothEnvironment(
                    isBleFeatureSupported = false,
                    hasRequiredPermissions = false,
                    isBluetoothEnabled = false,
                    hasAdvertiser = false,
                ),
            ),
        )
        assertEquals(
            BluetoothReadiness.UNSUPPORTED,
            evaluateBluetoothReadiness(
                FakeBluetoothEnvironment(
                    hasAdapter = false,
                    hasRequiredPermissions = false,
                    isBluetoothEnabled = false,
                    hasAdvertiser = false,
                ),
            ),
        )
    }

    @Test
    fun missingRuntimePermissionsOnAndroid12PlusReportsPermissionRequiredBeforeBluetoothDisabled() {
        assertEquals(
            BluetoothReadiness.PERMISSION_REQUIRED,
            evaluateBluetoothReadiness(
                FakeBluetoothEnvironment(
                    requiresRuntimePermissions = true,
                    hasRequiredPermissions = false,
                    isBluetoothEnabled = false,
                    hasAdvertiser = false,
                ),
            ),
        )
    }

    @Test
    fun preAndroid12DoesNotRequireRuntimePermissionsAndChecksAdapterState() {
        assertEquals(
            BluetoothReadiness.BLUETOOTH_DISABLED,
            evaluateBluetoothReadiness(
                FakeBluetoothEnvironment(
                    requiresRuntimePermissions = false,
                    hasRequiredPermissions = false,
                    isBluetoothEnabled = false,
                    hasAdvertiser = false,
                ),
            ),
        )
        assertEquals(
            BluetoothReadiness.READY,
            evaluateBluetoothReadiness(
                FakeBluetoothEnvironment(
                    requiresRuntimePermissions = false,
                    hasRequiredPermissions = false,
                    isBluetoothEnabled = true,
                    hasAdvertiser = true,
                ),
            ),
        )
    }

    @Test
    fun disabledBluetoothReportsBluetoothDisabledBeforeMissingAdvertiser() {
        assertEquals(
            BluetoothReadiness.BLUETOOTH_DISABLED,
            evaluateBluetoothReadiness(
                FakeBluetoothEnvironment(
                    isBluetoothEnabled = false,
                    hasAdvertiser = false,
                ),
            ),
        )
    }

    @Test
    fun enabledBluetoothWithoutAdvertiserReportsAdvertisingUnavailable() {
        assertEquals(
            BluetoothReadiness.ADVERTISING_UNAVAILABLE,
            evaluateBluetoothReadiness(
                FakeBluetoothEnvironment(
                    isBluetoothEnabled = true,
                    hasAdvertiser = false,
                ),
            ),
        )
    }

    @Test
    fun allChecksPassingReportsReady() {
        assertEquals(
            BluetoothReadiness.READY,
            evaluateBluetoothReadiness(FakeBluetoothEnvironment()),
        )
    }

    @Test
    fun advertiseFailureCodesMapToDedicatedResources() {
        assertEquals(
            R.string.advertising_data_too_large,
            resolveAdvertiseFailureStringRes(AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE, isBluetoothEnabled = true),
        )
        assertEquals(
            R.string.advertising_too_many,
            resolveAdvertiseFailureStringRes(AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS, isBluetoothEnabled = true),
        )
        assertEquals(
            R.string.advertising_already_started,
            resolveAdvertiseFailureStringRes(AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED, isBluetoothEnabled = true),
        )
        assertEquals(
            R.string.advertising_unavailable,
            resolveAdvertiseFailureStringRes(AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED, isBluetoothEnabled = true),
        )
        assertEquals(
            R.string.advertising_internal_error,
            resolveAdvertiseFailureStringRes(AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR, isBluetoothEnabled = true),
        )
        assertEquals(
            R.string.bluetooth_disabled,
            resolveAdvertiseFailureStringRes(AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR, isBluetoothEnabled = false),
        )
        assertEquals(
            R.string.advertising_failed,
            resolveAdvertiseFailureStringRes(99, isBluetoothEnabled = true),
        )
    }
}
