package org.avmedia.gshockapi.driver

import java.io.File
import org.avmedia.gshockapi.io.ProfileCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The weight unit and energy unit of the H5600 family (0x45 byte 1, bits 0x08 and 0x10), on the profile the DW-H5600 sends. */
class H5600ProfileUnitsTest {
    private val file = DataFile.load(File("src/main/resources/" + Drivers.H5600_FILE).readText()).getOrThrow()
    private val driver = H5600Driver(file)

    private fun hex(s: String) = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()
    private fun hex(b: ByteArray?) = b?.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    /** Profile as read: male, metric (180 cm, 80 kg, born 1990-01-01). */
    private val profile = hex("45 00 7F FE 7F FF 6F E6 FE FE 00")

    /** The same after the wrist was set to right. */
    private val right = hex("45 02 7F FE 7F FF 6F E6 FE FE 00")

    @Test fun theWeightUnitIsBitThreeAndTheNumberStays() {
        val s = driver.frameSetting(Keys.WEIGHT_UNIT.id)!!
        assertEquals(0x45, s.code)
        assertEquals(setOf(1), s.touched)
        assertEquals("kg", s.decode(profile))
        val lb = s.encode(profile, "lb")!!
        assertEquals("45 08 7F FE 7F FF 6F E6 FE FE 00", hex(lb))
        assertEquals("lb", s.decode(lb))
        assertEquals(hex(profile), hex(s.encode(lb, "kg")))
        // Wrist and sex stay.
        assertEquals("45 0A 7F FE 7F FF 6F E6 FE FE 00", hex(s.encode(right, "lb")))
        // The weight is still 80 kg: the number is pounds only with the imperial length bit.
        assertEquals(80, ProfileCodec.parse(lb)!!.weightKg)
        assertEquals(180, ProfileCodec.parse(lb)!!.heightCm)
        assertNull(s.encode(profile, "st"))
        assertNull(s.decode(hex("45 00 8A")))
    }

    @Test fun theEnergyUnitIsBitFour() {
        val s = driver.frameSetting(Keys.ENERGY_UNIT.id)!!
        assertEquals(setOf(1), s.touched)
        assertEquals("kcal", s.decode(profile))
        val kj = s.encode(profile, "kj")!!
        assertEquals("45 10 7F FE 7F FF 6F E6 FE FE 00", hex(kj))
        assertEquals("kj", s.decode(kj))
        assertEquals(hex(profile), hex(s.encode(kj, "kcal")))
        assertEquals("45 12 7F FE 7F FF 6F E6 FE FE 00", hex(s.encode(right, "kj")))
        assertEquals("kg", driver.frameSetting(Keys.WEIGHT_UNIT.id)!!.decode(kj))
        assertNull(s.encode(profile, "joule"))
    }

    @Test fun bothAreCapabilitiesOfTheFamily() {
        for (name in listOf("CASIO GBX-H5600", "CASIO DW-H5600")) {
            assertTrue(name, Keys.WEIGHT_UNIT.id in Drivers.capabilities(name))
            assertTrue(name, Keys.ENERGY_UNIT.id in Drivers.capabilities(name))
        }
    }
}
