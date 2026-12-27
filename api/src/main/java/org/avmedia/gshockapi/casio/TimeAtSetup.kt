package org.avmedia.gshockapi.casio

/**
 * Whether the end of the setup of the watch `watch` (its link's key, the address) writes the time, for a connection
 * of `kind` (the `0x10` answer's byte 8; null: not known). Only the kinds without the `0x39` exchange: on 13 and 14
 * the watch asks itself (`39 02`) and is always answered. Default: always, as before. Set by the app; kept out of
 * the setup's companion so the setup holds no state reachable by name.
 */
object TimeAtSetup {
    @Volatile var decide: (watch: String, kind: Int?) -> Boolean = { _, _ -> true }

    /**
     * Whether the time goes when the watch `watch` asks for it itself (`39 02`, kinds 13 and 14), so every time write
     * of the setup passes the app's own check (its log line, its night rule). `live`: it asked by itself on a link
     * whose setup was over, not in the setup's own read nor held for a transfer. Default: always, as before.
     */
    @Volatile var watchAsks: (watch: String, live: Boolean) -> Boolean = { _, _ -> true }
}
