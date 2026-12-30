package com.folotoy.passportrecorder

import android.Manifest
import com.folotoy.passportrecorder.ui.scanPermissions
import org.junit.Assert.assertEquals
import org.junit.Test

class ScanPermissionsTest {
    @Test
    fun bluetoothDoesNotDependOnAudioLibraryOrNotificationAccess() {
        for (sdk in 26..30) {
            assertEquals(listOf(Manifest.permission.ACCESS_FINE_LOCATION), scanPermissions(sdk))
        }
        for (sdk in 31..36) {
            assertEquals(
                listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT),
                scanPermissions(sdk)
            )
        }
    }
}
