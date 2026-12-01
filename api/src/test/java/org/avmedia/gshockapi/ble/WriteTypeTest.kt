package org.avmedia.gshockapi.ble

import android.bluetooth.BluetoothGattCharacteristic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WriteTypeTest {
    @Test
    fun usesThePreferredWriteTypeWhenSupported() {
        assertEquals(
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            resolveWriteType(true, BluetoothGattCharacteristic.PROPERTY_WRITE),
        )
        assertEquals(
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE,
            resolveWriteType(false, BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE),
        )
    }

    @Test
    fun fallsBackOnlyToAnAdvertisedWriteType() {
        assertEquals(
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE,
            resolveWriteType(true, BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE),
        )
        assertEquals(
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            resolveWriteType(false, BluetoothGattCharacteristic.PROPERTY_WRITE),
        )
        assertNull(resolveWriteType(true, 0))
    }
}
