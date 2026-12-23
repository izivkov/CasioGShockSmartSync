package org.avmedia.gshockapi.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The main software version in the 0x20 answer of the DW-H5600 family. */
class H5600VersionTest {
    private fun hex(s: String) = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun theMainSoftwareIsValueIndexThree() {
        assertEquals(18, H5600Version.main(hex("20 23 07 00 12 00 00 00 00 00 00 00 00 04 02 01 00 09 00 00")))
        assertEquals(18, H5600Version.main(hex("20 23 07 00 12")))
    }

    @Test
    fun otherFramesAreNotRead() {
        assertNull(H5600Version.main(hex("20 23 07 00")))
        assertNull(H5600Version.main(hex("28 23 07 00 12")))
    }
}
