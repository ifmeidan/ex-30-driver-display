package com.ex30companion

import android.car.VehiclePropertyIds
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import javax.crypto.AEADBadTagException

class BleLabTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun matchesPiAuthenticatedExchangeAndRejectsModifiedPackets() {
        val encoded = "00010203-04050607-08090a0b-0c0d0e0f"
        val protocol = BleProtocol(checkNotNull(BleProtocol.decodeKey(encoded)))
        assertNull(BleProtocol.decodeKey("abcd"))
        assertEquals("c03d5541-07f2-a6ee-fa0d-c0b8f6566550", protocol.service.toString())
        val challenge = ByteArray(16) { (16 + it).toByte() }
        val request = protocol.request(challenge, "[1.0,1.1,123.0]".toByteArray(), ByteArray(12) { (32 + it).toByte() })
        assertArrayEquals(hex("202122232425262728292a2b9bc43c94aac157389779bde75fffc9d78fdc6811af99c8d83ce814709b7ea0"), request)
        val reply = hex("2c2d2e2f30313233343536378a697f998872e10ae353c0e51dc9daa4557505cfe90cde8ff532ed07f855b2e5b79151da6bca")
        assertEquals(20.5, JSONObject(protocol.response(challenge, request, reply)).getDouble("avg_c"), 0.0)
        val extended = hex("2c2d2e2f30313233343536378a697f998872e10ae353c0e51dc9dadc01ff08ec271c7fa83df752780c47143e60fd858f7c6159c75fb2d531fd693c34")
        assertEquals(1, JSONObject(protocol.response(challenge, request, extended)).getInt("_trip"))
        assertThrows(AEADBadTagException::class.java) { protocol.response(ByteArray(16), request, reply) }
        reply[12] = (reply[12] + 1).toByte()
        assertThrows(AEADBadTagException::class.java) { protocol.response(challenge, request, reply) }
    }

    @Test fun bluetoothUsesTheSameUnitsAsWifiAndNeverCarriesMaps() {
        val samples = mapOf(
            VehiclePropertyIds.PERF_VEHICLE_SPEED_DISPLAY to 13.4f,
            VehiclePropertyIds.EV_BATTERY_INSTANTANEOUS_CHARGE_RATE to -20_000_000f,
            VehiclePropertyIds.CURRENT_GEAR to 4,
            PropertyCatalog.EV_CHARGE_CURRENT_DRAW_LIMIT to 32f
        )
        try {
            samples.forEach { (id, v) -> VehicleStateRepository.updateFromVehicle(id, v) }
            val payload = BleProtocol.payload()
            assertTrue(payload.size <= 216)
            val values = JSONArray(String(payload))
            assertEquals(17, values.length())
            assertEquals(13.4, values.getDouble(1), 0.001)
            assertEquals(20_000_000, values.getInt(3))
            assertEquals("P", values.getString(5))
            assertEquals(32, values.getInt(16))
        } finally {
            samples.keys.forEach { VehicleStateRepository.updateFromVehicle(it, null) }
        }
    }

    @Test fun streamDropsOversizedLinesAndSanitizesInputs() {
        val lines = mutableListOf<String>()
        val reader = BatteryFrames { lines += it }
        reader.accept(("x".repeat(2100) + "\nabc").toByteArray())
        reader.accept("de\nf\n".toByteArray())
        assertEquals(listOf("abcde", "f"), lines)
        val fields = JSONObject("""{"avg_c":22,"volts":-5,"4907":"301010","vin":"sensitive","soh":"NaN","AAFF":"odd"}""")
        assertEquals(mapOf("avg_c" to "22"), BatteryFeed.parse(fields))
    }

    @Test fun activeSourceFeedbackIsOptionalAndStrict() {
        val fields = JSONObject("""{"_active":[1,2,2,1],"amps":3}""")
        assertEquals(ActiveSources(1, 2, 2, 1), ActiveSources.read(fields))
        assertEquals(mapOf("amps" to "3"), BatteryFeed.parse(fields))
        assertNull(ActiveSources.read(JSONObject()))
        assertNull(ActiveSources.read(JSONObject("""{"_active":[1,3,1,0]}""")))
    }

    @Test fun noStaleReadingsOrMixingBetweenTransports() {
        var now = 5000L
        val cache = BatteryCache { now }
        cache.replace("BLE", mapOf("soh" to "99"))
        now += 4000L
        cache.replace("Wi-Fi", mapOf("avg_c" to "20"))
        assertEquals("BLE", cache.current()?.source)
        now += 600L
        assertEquals(mapOf("avg_c" to "20"), cache.current()?.fields)
        cache.replace("Wi-Fi", emptyMap())
        assertTrue(cache.current()!!.fields.isEmpty())
        now += 4501L
        assertNull(cache.current())
    }

    @Test fun navCharacteristicUsesSeparateAadAndCompactPayload() {
        val key = checkNotNull(BleProtocol.decodeKey("00010203-04050607-08090a0b-0c0d0e0f"))
        val protocol = BleProtocol(key)
        val challenge = ByteArray(16) { (16 + it).toByte() }
        val nonce = ByteArray(12) { (32 + it).toByte() }
        val payload = BleProtocol.navPayload(NavState(), optedIn = true)
        assertEquals("""{"active":false}""", String(payload, Charsets.UTF_8))

        val rich = JSONObject()
            .put("title", "250 m")
            .put("text", "Atatürk Blv. yönüne sağa dönün")
            .put("subText", "12 dk · 7,1 km · 14:30")
            .put("images", org.json.JSONArray().put(JSONObject().put("png", "x".repeat(4000))))
            .put("extras", JSONObject().put("raw", "y".repeat(2000)))
        val optedOut = BleProtocol.navPayload(NavState(rich.toString()), optedIn = false)
        assertEquals("""{"active":false}""", String(optedOut, Charsets.UTF_8))

        val active = BleProtocol.navPayload(NavState(rich.toString()), optedIn = true)
        assertTrue(active.size <= 216)
        val decoded = JSONObject(String(active, Charsets.UTF_8))
        assertTrue(decoded.getBoolean("active"))
        assertEquals("250 m", decoded.getString("title"))
        assertFalse(decoded.has("images"))
        assertFalse(decoded.has("extras"))

        val dataPkt = protocol.request(challenge, payload, nonce)
        val navPkt = protocol.navRequest(challenge, payload, nonce)
        assertFalse(dataPkt.contentEquals(navPkt))

        val longText = JSONObject().put("title", "İ".repeat(200)).put("text", "Ş".repeat(200))
        val bounded = BleProtocol.navPayload(NavState(longText.toString()), optedIn = true)
        assertTrue(bounded.size <= 216)
        assertTrue(JSONObject(String(bounded, Charsets.UTF_8)).getBoolean("active"))
    }
}
