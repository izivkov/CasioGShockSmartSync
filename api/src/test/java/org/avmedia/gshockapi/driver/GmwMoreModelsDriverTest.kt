package org.avmedia.gshockapi.driver

/**
 * The other names of the model table on the GMW-B5000 frames, as model entries in gmw.json: the GW names (as
 * GW-B5600), the GCW_B5000 names (as GCW-B5000) and the DW-B5600 (the same values without auto light). Each is checked
 * against today's code with its own model info ([StandardGolden]), the GMW-B5000 names too.
 */
class GmwMoreModelsDriverTest : StandardGolden(NAMES, "gmw", Drivers.GMW_FILE) {
    companion object {
        val NAMES = listOf(
            "GMW-B5000", "MRG-B5000", "GCW-B5000", "GW-B5600", "GW-B5600#",
            "GW-B5000", "GWR-B1000", "GWG-B1000", "GWR-B3000",
            "GMW-B5000#", "MRG-B5000#", "TRN-50", "PRJ-BW002",
            "DW-B5600",
        ).map { "CASIO $it" }
    }
}
