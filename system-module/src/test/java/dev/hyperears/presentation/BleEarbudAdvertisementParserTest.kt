package dev.hyperears.presentation

import dev.hyperears.integration.HeadsetFormFactor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleEarbudAdvertisementParserTest {
    private val encoFree4 = BondedEarbudCandidate(
        address = "02:00:00:12:34:56",
        name = "OPPO Enco Free4",
        adapterId = "oppo-enco-free4",
        formFactor = HeadsetFormFactor.TWS,
    )

    @Test
    fun unbondedBystanderAdvertisementsAreAlwaysRejected() {
        val bystander = BleObservation(
            bleAddress = "11:22:33:44:55:66",
            deviceName = "Someone Else AirPods",
            rssi = -50,
            manufacturerData = mapOf(0x004C to byteArrayOf(0x07, 0x19, 0x01)),
        )
        assertNull(BleEarbudAdvertisementParser.match(listOf(encoFree4), bystander))
    }

    @Test
    fun weakFarFieldSignalsBelowThresholdAreIgnored() {
        val farObservation = BleObservation(
            bleAddress = "02:00:00:12:34:56",
            deviceName = "OPPO Enco Free4",
            rssi = -85,
        )
        assertNull(BleEarbudAdvertisementParser.match(listOf(encoFree4), farObservation))
    }

    @Test
    fun exactAddressAndFastPairBatteryAreDecodedAccurately() {
        // Fast Pair service payload: 3-byte model ID (0x11, 0x22, 0x33) + LTV battery (len=3, type=0x03 -> 0x33):
        // Left=95% not charging (0x5F), Right=90% not charging (0x5A), Case=70% charging (0x80 | 70 = 0xC6)
        val fastPairBytes = byteArrayOf(
            0x11,
            0x22,
            0x33,
            0x33,
            95.toByte(),
            90.toByte(),
            (0x80 or 70).toByte(),
        )
        val observation = BleObservation(
            bleAddress = encoFree4.address,
            deviceName = null,
            rssi = -58,
            serviceData = mapOf(BleEarbudAdvertisementParser.FAST_PAIR_SERVICE_UUID to fastPairBytes),
        )
        val match = requireNotNull(BleEarbudAdvertisementParser.match(listOf(encoFree4), observation))
        assertEquals("02:00:00:12:34:56", match.candidate.address)
        assertEquals("exact-address", match.reason)
        assertNull(BleEarbudAdvertisementParser.match(listOf(encoFree4), observation.copy(bleAddress = "02:00:00:12:34:57")))
        assertFalse(match.singleBattery)
        val battery = requireNotNull(match.battery)
        assertEquals(95, battery.left.percent)
        assertFalse(battery.left.charging)
        assertEquals(90, battery.right.percent)
        assertEquals(70, battery.case.percent)
        assertTrue(battery.case.charging)
    }

    @Test
    fun fastPairHideUiIndicationOnLidCloseIsRejected() {
        // LTV type 0x04 (len=3, type=0x04 -> 0x34) means "Hide UI indication" emitted on lid close.
        val fastPairHideBytes = byteArrayOf(
            0x11,
            0x22,
            0x33,
            0x34,
            95.toByte(),
            90.toByte(),
            70.toByte(),
        )
        val observation = BleObservation(
            bleAddress = encoFree4.address,
            deviceName = null,
            rssi = -56,
            serviceData = mapOf(BleEarbudAdvertisementParser.FAST_PAIR_SERVICE_UUID to fastPairHideBytes),
        )
        assertNull(BleEarbudAdvertisementParser.match(listOf(encoFree4), observation))
    }

    @Test
    fun closedCaseEncryptedVendorBeaconsDoNotGhostTriggerWithoutExplicitBatteryEvidence() {
        val encryptedVendorBytes = byteArrayOf(0x52, 0x19, 0x7A, 0x3C.toByte(), 0xEE.toByte(), 0x11)
        val observation = BleObservation(
            bleAddress = "42:00:00:00:00:10", // RPA random BLE address
            deviceName = null,
            rssi = -60,
            manufacturerData = mapOf(0x079A to encryptedVendorBytes),
        )
        // A company ID alone is not evidence that this is our paired device.
        assertNull(BleEarbudAdvertisementParser.resolveCandidate(listOf(encoFree4), observation))
        assertNull(BleEarbudAdvertisementParser.match(listOf(encoFree4), observation))

        // When explicit unencrypted HeyTap battery triplet (0x01, 0x03, L, R, Case) is present, lid-open matches cleanly.
        val explicitLidOpenPayload = byteArrayOf(
            0x02,
            0x15,
            0x56, 0x34, 0x12, 0x00, 0x00, 0x02,
            0x01,
            0x03,
            100.toByte(),
            100.toByte(),
            50.toByte(),
        )
        val secondOppo = BondedEarbudCandidate(
            address = "02:00:00:AA:BB:CC",
            name = "OPPO Enco X3",
            adapterId = "oppo-enco-x3",
        )
        val embeddedObs = observation.copy(manufacturerData = mapOf(0x079A to explicitLidOpenPayload))
        val exactEmbedded = requireNotNull(
            BleEarbudAdvertisementParser.match(listOf(encoFree4, secondOppo), embeddedObs),
        )
        assertEquals(encoFree4.address, exactEmbedded.candidate.address)
        assertEquals("payload-embedded-mac", exactEmbedded.reason)
        assertEquals(100, exactEmbedded.battery?.left?.percent)
        assertEquals(100, exactEmbedded.battery?.right?.percent)
        assertEquals(50, exactEmbedded.battery?.case?.percent)
    }

    @Test
    fun unknownNearbyEarbudCannotBorrowTheOnlyBondEvenWithNameOrVendor() {
        val unrelated = BleObservation(
            bleAddress = "02:01:02:03:04:05", deviceName = null, rssi = -39,
            serviceData = mapOf(BleEarbudAdvertisementParser.FAST_PAIR_SERVICE_UUID to
                byteArrayOf(0, 0x40, 1, 2, 3, 4, 0x21, 6, 7, 0x33, 95, 90, 75)),
        )
        for (frame in listOf(unrelated, unrelated.copy(deviceName = encoFree4.name),
            unrelated.copy(manufacturerData = mapOf(0x079A to byteArrayOf(1, 3, 50, 50, 50))))) {
            assertNull(BleEarbudAdvertisementParser.match(listOf(encoFree4), frame))
        }
    }

    @Test
    fun genericBatteryOrHiddenFastPairCannotStartALidPopup() {
        val batteryOnly = BleObservation(
            bleAddress = encoFree4.address, deviceName = encoFree4.name, rssi = -45,
            serviceData = mapOf(BleEarbudAdvertisementParser.BATTERY_SERVICE_UUID to byteArrayOf(78)),
        )
        assertNull(BleEarbudAdvertisementParser.match(listOf(encoFree4), batteryOnly))
        val hidden = batteryOnly.copy(
            serviceData = batteryOnly.serviceData + (BleEarbudAdvertisementParser.FAST_PAIR_SERVICE_UUID to
                byteArrayOf(0, 0x40, 1, 2, 3, 4, 0x21, 6, 7, 0x34, 95, 90, 75)),
            manufacturerData = mapOf(0x079A to byteArrayOf(1, 3, 63, 67, 85)),
        )
        assertNull(BleEarbudAdvertisementParser.match(listOf(encoFree4), hidden))
    }

    @Test
    fun validAccountDataUsesOnlyItsOwnFieldBoundaries() {
        val data = byteArrayOf(0, 0x40, 0x34, 1, 2, 3, 0x21, 6, 7, 0x33, 95, 90, 75)
        val battery = requireNotNull(BleEarbudAdvertisementParser.parseFastPairBattery(data))
        assertEquals(75, battery.case.percent)
        assertNull(BleEarbudAdvertisementParser.parseFastPairBattery(data.copyOf(data.size - 1)))
        assertNull(BleEarbudAdvertisementParser.parseFastPairBattery(data + byteArrayOf(0x34, 1, 2, 3)))
        assertNull(BleEarbudAdvertisementParser.parseFastPairBattery(data + byteArrayOf(0x33, 1, 2, 3)))
    }

    @Test
    fun sustainedShowFramesDoNotReopenDismissedDialogsOrConsumeOtherDevices() {
        val gate = BlePopupBursts(silenceMs = 2_200L)
        assertFalse(gate.isRepeat("a", 0))
        gate.submitted("a", 0)
        for (now in 100L..30_000L step 100L) assertTrue(gate.isRepeat("a", now))
        assertFalse(gate.isRepeat("b", 30_100))
        assertFalse(gate.isRepeat("a", 32_200))
        gate.submitted("a", 33_000)
        gate.reset("a")
        assertFalse(gate.isRepeat("a", 33_001))
    }

    @Test
    fun free4WakeRequiresQuietAndTwoDifferentStrongMatchingSamples() {
        val wake = Free4WakeDetector(observingSince = 100)
        assertFalse(wake.observe(3_700, -45, 16, true))
        assertFalse(wake.observe(3_700, -45, 16, true))
        assertFalse(wake.observe(3_710, -45, 16, true))
        assertFalse(wake.observe(3_740, -45, 16, false))
        assertTrue(wake.observe(3_800, -45, 16, true))
        for (now in 3_900L..28_900L step 100L) assertFalse(wake.observe(now, -50, 16, true))
    }

    @Test
    fun startupHeartbeatAndConnectedTwentyByteFramesNeverOpenFree4Window() {
        val wake = Free4WakeDetector(0)
        for (now in 100L..20_000L step 100L) assertFalse(wake.observe(now, -41, 16, true))
        assertFalse(wake.observe(25_000, -41, 20, true))
        assertFalse(wake.observe(25_100, -41, 16, true))
        assertFalse(wake.observe(30_000, -78, 16, true))
        assertFalse(wake.observe(30_100, -41, 16, true))
        assertFalse(wake.observe(35_000, -40, 16, true))
        assertFalse(wake.observe(36_200, -40, 16, true))
        assertFalse(wake.observe(36_260, -40, 16, true))
    }
}
