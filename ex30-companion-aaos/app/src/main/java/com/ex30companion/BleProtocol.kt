package com.ex30companion

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.zip.InflaterInputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Start with the 17 vehicle slots every Pi understands. One instance per GATT connection. */
internal class BlePeer {
    private var preferences = false
    private var trip = false

    fun payload(displayPrefs: Int, precise: Boolean): ByteArray =
        BleProtocol.payload(if (preferences) displayPrefs else 0, trip, precise)

    /** Called only after authenticating the battery response for this connection. */
    fun observe(reply: JSONObject) {
        if (reply.optInt("_trip") == 1) {
            trip = true
            preferences = true
        } else if (!preferences) {
            // Pi 35/36 supplied the raw 4801 alongside bms_soc and rejected an 18th
            // slot. Pi 37/38 sent numeric readings only, before the _trip marker.
            // Empty and auxiliary-only snapshots cannot distinguish those versions.
            val soc = (reply.opt("bms_soc") as? Number)?.toDouble() ?: return
            // A large legacy response can drop individual raw DIDs to fit the MTU.
            if (soc in 0.0..100.0 && !reply.has("4801") &&
                reply.keys().asSequence().all { reply.opt(it) is Number }) {
                preferences = true
            }
        }
    }
}

/** Pi GATT v1. Only the fixed numeric/enum telemetry schema travels over BLE. */
internal class BleProtocol(key: ByteArray) {
    private val secret = SecretKeySpec(key, "AES")
    private val random = SecureRandom()
    val service: UUID = ByteBuffer.wrap(
        MessageDigest.getInstance("SHA-256").digest("ex30-ble-v1".toByteArray() + key)
    ).let { UUID(it.long, it.long) }

    fun request(challenge: ByteArray, payload: ByteArray, nonce: ByteArray = ByteArray(12).also(random::nextBytes)): ByteArray {
        require(challenge.size == 16 && nonce.size == 12 && payload.size <= 216)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret, GCMParameterSpec(128, nonce))
        cipher.updateAAD(byteArrayOf(65) + challenge)
        return nonce + cipher.doFinal(payload)
    }

    fun response(challenge: ByteArray, request: ByteArray, packet: ByteArray): String {
        require(packet.size in 29..512 && challenge.size == 16 && request.size >= 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, packet, 0, 12))
        cipher.updateAAD(byteArrayOf(80) + challenge + request.copyOf(12))
        val compressed = cipher.doFinal(packet, 12, packet.size - 12)
        return InflaterInputStream(compressed.inputStream()).use { input ->
            val bytes = ByteArray(2049)
            var used = 0
            while (used < bytes.size) {
                val n = input.read(bytes, used, bytes.size - used)
                if (n <= 0) break
                used += n
            }
            require(used in 2..2048)
            String(bytes, 0, used, Charsets.UTF_8)
        }
    }

    companion object {
        val challengeId: UUID = UUID.fromString("5e803a01-5f21-4044-8e73-0e586f41f001")
        val dataId: UUID = UUID.fromString("5e803a02-5f21-4044-8e73-0e586f41f001")
        private val order = listOf("speed_aaos", "speed_display_aaos", "soc_aaos", "battery_power_mw",
            "range_m_aaos", "gear", "gear_selected", "parking_brake", "ignition_state",
            "charge_port_connected", "ambient_temp_aaos", "night_mode", "pack_capacity_wh",
            "current_pack_capacity_wh", "charge_time_remaining_s", "charge_percent_limit_pct",
            "charge_current_limit_a")
        fun payload(displayPrefs: Int = 0, tripSupported: Boolean = false, precise: Boolean = false): ByteArray {
            require(displayPrefs in 0..3)
            val state = VehicleStateRepository.wireSnapshot()
            val mapped = state.mapNotNull { (id, sample) ->
                WireFieldMapper.map(id, sample.value)?.let { it.field to it.value }
            }.toMap()
            val values = JSONArray().apply {
                for (field in order) {
                    val v = mapped[field]
                    put(if (v is Number && v.toDouble() !in -2147483648.0..2147483648.0) JSONObject.NULL
                        else v ?: JSONObject.NULL)
                }
                // Keep default-AAOS snapshots compatible with the original 17-slot receiver.
                if (displayPrefs != 0 || tripSupported) put(displayPrefs)
                if (tripSupported) put(TripSample.from(state, precise).encode())
            }
            var encoded = values.toString().toByteArray(Charsets.UTF_8)
            // MTU 247 leaves 216 plaintext bytes. Compact only extreme decimal
            // representations. Never truncate a frame, counter or preference.
            if (encoded.size > 216) {
                for (i in listOf(0, 1, 2, 3, 4, 10, 12, 13, 15, 16)) {
                    val number = values.opt(i) as? Number ?: continue
                    val scale = when (i) { 0, 1 -> 1000.0; 10, 15, 16 -> 10.0; else -> 1.0 }
                    values.put(i, kotlin.math.round(number.toDouble() * scale) / scale)
                }
                encoded = values.toString().toByteArray(Charsets.UTF_8)
            }
            if (encoded.size > 216 && tripSupported) return payload(displayPrefs)
            return encoded
        }

        fun decodeKey(s: String): ByteArray? {
            val raw = s.replace("-", "").filterNot { it.isWhitespace() }
            if (!raw.matches(Regex("[0-9a-fA-F]{32}"))) return null
            return ByteArray(16) { raw.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
        }
    }
}
