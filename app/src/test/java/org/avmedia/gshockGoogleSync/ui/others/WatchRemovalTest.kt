package org.avmedia.gshockGoogleSync.ui.others

import java.io.File
import org.avmedia.gshockGoogleSync.ui.others.PreConnectionViewModel.DeviceItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The (-) of a watch removes it from the list at once and unpairs it, whatever the spelling of its stored address. */
class WatchRemovalTest {
    private val vm = File("src/main/java/org/avmedia/gshockGoogleSync/ui/others/PreConnectionViewModel.kt").readText()

    private val ga = DeviceItem("GA-B2100", "AA:BB:CC:DD:EE:01", isLastUsed = true)
    private val gw = DeviceItem("GW-B5600", "aa:bb:cc:dd:ee:02")

    @Test fun anAddressIsTheSameInAnySpelling() {
        assertEquals(normalizedAddress("AA:BB:CC:DD:EE:01"), normalizedAddress("aa:bb:cc:dd:ee:01"))
        assertEquals(normalizedAddress("AA:BB:CC:DD:EE:01"), normalizedAddress("AABBCCDDEE01"))
    }

    @Test fun theListWithoutAWatchKeepsTheOthers() {
        assertEquals(listOf(gw), listOf(ga, gw).without("aa:bb:cc:dd:ee:01"))
        assertEquals(listOf(ga), listOf(ga, gw).without("AA:BB:CC:DD:EE:02"))
    }

    @Test fun aWatchThatIsNotInTheListChangesNothing() {
        assertEquals(listOf(ga, gw), listOf(ga, gw).without("AA:BB:CC:DD:EE:99"))
    }

    @Test fun theListIsUpdatedBeforeTheUnpairingStarts() {
        val removal = vm.substringAfter("fun disassociate(").substringBefore("fun onPairingTriggered")
        assertTrue(removal.indexOf("_pairedDevices.update { it.without(address) }") in 0 until removal.indexOf("viewModelScope.launch"))
    }

    @Test fun theStoredAddressIsRemovedInBothSpellingsAndTheAssociationWithIt() {
        val removal = vm.substringAfter("fun disassociate(").substringBefore("fun onPairingTriggered")
        assertTrue("api.disassociate(context, sanitized)" in removal)
        assertTrue("listOf(address, sanitized).distinct().forEach { LocalDataStorage.removeDeviceAddress(context, it) }" in removal)
    }

    @Test fun aRemovedWatchStaysOutOfTheListUntilItIsPairedAgain() {
        assertTrue(".filter { normalizedAddress(it) !in removedAddresses }" in vm)
        assertTrue("removedAddresses.remove(normalizedAddress(address))" in vm.substringAfter("fun setDevice(").substringBefore("@SuppressLint"))
    }
}