package org.avmedia.gshockapi.driver

/**
 * The two-city StandardProtocol models in standard.json (model table GA, GST, MSG, GB001, GPR, GBD, EQB, GBD_800),
 * each checked against today's code with its own model info ([StandardGolden]).
 */
class StandardDriverTest : StandardGolden(NAMES, "standard", Drivers.STANDARD_FILE) {
    companion object {
        val NAMES = listOf(
            "GA-B001", "GA-B010", "GA-B2100", "GB-5600A", "GB-5600B", "GB-6900A", "GB-6900B", "GBA-400",
            "GBA-800", "GBA-900", "GBA-950", "GBM-2100", "GB-X6900B", "GM-B2100", "GMC-B2100", "MRG-B2100",
            "ECB-900", "ECB-950", "GST-B100", "GST-B1000", "GST-B200", "GST-B300", "GST-B400", "GST-B500",
            "GST-B600", "GST-W1000", "MSG-B100", "G-B001", "PRJ-B001", "GPR-B1000", "GPR-H1000", "GBD-100",
            "GBD-200", "GBD-300", "GBD-H1000", "GBX-100", "GDG-B100", "EQB-1000", "EQB-1100", "EQB-1200",
            "EQB-1300", "EQB-2000", "EQB-500", "EQB-501", "EQB-510", "EQB-600", "EQB-700", "EQB-800",
            "EQB-900", "GBD-800", "GMD-B800",
        ).map { "CASIO $it" }
    }
}
