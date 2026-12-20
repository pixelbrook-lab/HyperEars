package dev.hyperears.presentation

import dev.hyperears.integration.BatteryReading
import dev.hyperears.integration.EarbudBattery
import dev.hyperears.integration.HeadsetFormFactor
import java.util.Locale

internal data class BondedEarbudCandidate(
    val address: String,
    val name: String,
    val adapterId: String,
    val formFactor: HeadsetFormFactor = HeadsetFormFactor.TWS,
)

internal data class BleObservation(
    val bleAddress: String,
    val deviceName: String?,
    val rssi: Int,
    val serviceUuids: Set<String> = emptySet(),
    val serviceData: Map<String, ByteArray> = emptyMap(),
    val manufacturerData: Map<Int, ByteArray> = emptyMap(),
)

internal data class LidOpenMatch(
    val candidate: BondedEarbudCandidate,
    val battery: EarbudBattery?,
    val singleBattery: Boolean,
    val rssi: Int,
    val reason: String,
)

/**
 * Pure, deterministic matcher and battery extractor for near-field BLE lid-open advertisements
 * emitted by already-bonded non-Xiaomi earbuds.
 *
 * Strict rule: never match an unbonded bystander device, and never fabricate 100% battery readings
 * from encrypted or unverified advertisement bytes.
 */
internal object BleEarbudAdvertisementParser {
    const val MIN_LID_OPEN_RSSI = -80

    const val FAST_PAIR_SERVICE_UUID = "0000fe2c-0000-1000-8000-00805f9b34fb"
    const val BATTERY_SERVICE_UUID = "0000180f-0000-1000-8000-00805f9b34fb"


    private const val OPPO_ID = 0x079A

    fun match(
        candidates: List<BondedEarbudCandidate>,
        observation: BleObservation,
    ): LidOpenMatch? {
        if (observation.rssi < MIN_LID_OPEN_RSSI || candidates.isEmpty()) return null
        val (candidate, reason) = resolveCandidate(candidates, observation) ?: return null
        val fastPair = observation.serviceData.entries.firstOrNull {
            it.key.equals(FAST_PAIR_SERVICE_UUID, ignoreCase = true)
        }
        // A hidden or malformed FE2C indication must never fall back to another field.
        val battery = if (fastPair != null) {
            parseFastPairBattery(fastPair.value)
        } else {
            val payload = observation.manufacturerData[OPPO_ID] ?: return null
            if (!candidate.adapterId.startsWith("oppo-") && !candidate.adapterId.startsWith("oneplus-")) return null
            parseOppoBattery(payload)
        } ?: return null
        return LidOpenMatch(candidate, battery, false, observation.rssi, reason)
    }

    /** A shared name, company ID, signal strength or single nearby bond is insufficient. */
    internal fun resolveCandidate(
        candidates: List<BondedEarbudCandidate>,
        observation: BleObservation,
    ): Pair<BondedEarbudCandidate, String>? {
        val address = parseAddress(observation.bleAddress) ?: return null
        val embedded = observation.manufacturerData[OPPO_ID]?.takeIf(::hasOppoAddress)
        val matches = candidates.mapNotNull { candidate ->
            val target = parseAddress(candidate.address) ?: return@mapNotNull null
            val direct = address.contentEquals(target)
            val inside = embedded != null && target.indices.all { i -> embedded[7 - i] == target[i] }
            when {
                direct && embedded != null && !inside -> return null
                direct -> candidate to "exact-address"
                inside -> candidate to "payload-embedded-mac"
                else -> null
            }
        }
        return matches.singleOrNull()
    }

    private fun parseAddress(raw: String): ByteArray? {
        val parts = raw.trim().replace('-', ':').split(':')
        if (parts.size != 6 || parts.any { it.length != 2 || it.any { c -> c.digitToIntOrNull(16) == null } }) return null
        return ByteArray(6) { i -> parts[i].toInt(16).toByte() }
    }

    /** Parse length/type fields once. Never reinterpret an address, filter or hidden field as a battery. */
    internal fun parseFastPairBattery(payload: ByteArray): EarbudBattery? {
        if (payload.size < 5) return null
        var index = when {
            payload[0].toInt() == 0 -> 1
            // Retain the legacy three-byte model prefix only for one complete battery field.
            payload.size == 7 && payload[3].toInt() == 0x33 -> 3
            else -> return null
        }
        var battery: EarbudBattery? = null
        while (index < payload.size) {
            val header = payload[index++].toInt() and 0xFF
            val length = header ushr 4
            if (length == 0 || index + length > payload.size) return null
            when (header and 0x0F) {
                0x04 -> return null
                0x03 -> {
                    if (battery != null || length != 3) return null
                    battery = triplet(payload, index) ?: return null
                }
            }
            index += length
        }
        return battery
    }

    // Only the two delimited clear-text layouts are recognized. Do not search arbitrary bytes.
    private fun hasOppoAddress(data: ByteArray) = data.size == 13 &&
        data[0].toInt() == 0x02 && data[1].toInt() == 0x15

    fun hasOppoBattery(data: ByteArray): Boolean = parseOppoBattery(data) != null

    private fun parseOppoBattery(data: ByteArray): EarbudBattery? {
        val index = when {
            hasOppoAddress(data) -> 8
            data.size == 5 -> 0
            else -> return null
        }
        if (data[index].toInt() != 1 || data[index + 1].toInt() != 3) return null
        return triplet(data, index + 2)?.takeIf {
            (it.left.available || it.right.available) && it.case.available
        }
    }

    private fun triplet(bytes: ByteArray, start: Int): EarbudBattery? {
        val left = decodeSignedBitReading(bytes[start].toInt()) ?: return null
        val right = decodeSignedBitReading(bytes[start + 1].toInt()) ?: return null
        val case = decodeSignedBitReading(bytes[start + 2].toInt()) ?: return null
        if (!left.available && !right.available && !case.available) return null
        return EarbudBattery(left = left, right = right, case = case)
    }

    private fun decodeSignedBitReading(raw: Int): BatteryReading? = when (val percent = raw and 0x7F) {
        in 0..100 -> BatteryReading(percent, (raw and 0x80) != 0)
        0x7F -> BatteryReading(null, false)
        else -> null
    }
}

/** A continuing advertisement is one event, even when its window has already closed. */
internal class BlePopupBursts(private val silenceMs: Long) {
    private val shownAt = mutableMapOf<String, Long>()

    fun isRepeat(address: String, now: Long): Boolean {
        val last = shownAt[address] ?: return false
        if (now - last !in 0 until silenceMs) {
            shownAt.remove(address)
            return false
        }
        shownAt[address] = now
        return true
    }

    fun submitted(address: String, now: Long) { shownAt[address] = now }
    fun reset(address: String) { shownAt.remove(address) }
}

/**
 * Only used for paired Enco Free4 devices. A 16-byte manufacturer frame is not a
 * battery reading. After a measured quiet interval, two distinct, nearby radio
 * observations can request a provisional window. Periodic heartbeats are inert.
 */
internal class Free4WakeDetector(private val observingSince: Long) {
    private var lastSeen: Long? = null
    private var firstInBurst: Long? = null

    fun observe(now: Long, rssi: Int, size: Int, exactAddress: Boolean): Boolean {
        if (!exactAddress || now < observingSince) return false
        val last = lastSeen ?: observingSince
        if (now <= last) return false
        lastSeen = now
        if (rssi !in -70..-1 || size != 16) {
            firstInBurst = null
            return false
        }
        if (now - last >= QUIET_MS) {
            firstInBurst = now
            return false
        }
        val first = firstInBurst ?: return false
        if (now - first < 40L) return false
        firstInBurst = null
        return now - first <= 850L
    }

    private companion object {
        const val QUIET_MS = 3_500L
    }
}
