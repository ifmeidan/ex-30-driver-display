package com.ex30companion

/** One scan entry whose SSID already matches the saved Pi profile. */
internal class PiAccessPoint(
    val bssid: String?,
    val capabilities: String?,
    val seenUs: Long,
    val rssi: Int,
) {
    override fun toString() = "PiAccessPoint(<redacted>)"
}

private val unicastMac = Regex("[0-9a-fA-F][02468aAcCeE](?::[0-9a-fA-F]{2}){5}")
internal fun usableAccessPoint(mac: String?) =
    mac != null && unicastMac.matches(mac) && mac != "00:00:00:00:00:00" && mac != "02:00:00:00:00:00"

private val openEss = setOf("[ESS]", "[ESS][WPS]", "[WPS][ESS]")
// API 32 advertises authentication suites in brackets, e.g. [RSN-PSK+SAE-CCMP].
// Require a standalone PSK option for our WPA2 request. SAE alone needs a different request.
private val wpa2Psk = Regex("""\[(?:WPA2|RSN)-(?:[\w/]+\+)*PSK(?:\+[\w/]+)*(?:-[\w+/-]+)?]""")

/** Scan data helps target one AP, but the connected network must still be verified separately. */
internal fun selectPiAccessPoint(
    scans: List<PiAccessPoint>,
    secured: Boolean,
    nowMs: Long,
    sinceMs: Long,
): PiAccessPoint? {
    val earliestUs = maxOf(1L, sinceMs * 1_000L, (nowMs - 15_000L) * 1_000L)
    return scans.asSequence().filter { ap ->
        val mac = ap.bssid ?: return@filter false
        val caps = ap.capabilities ?: return@filter false
        if (ap.seenUs !in earliestUs..(nowMs * 1_000L)) return@filter false
        if (!usableAccessPoint(mac)) return@filter false
        // Unknown security markers must never downgrade a protected network to an open one.
        if (secured) wpa2Psk.containsMatchIn(caps) else caps in openEss
    }.maxByOrNull { it.rssi }
}
