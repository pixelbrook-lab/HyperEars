package dev.hyperears.bridge

import dev.hyperears.integration.BatterySource
import dev.hyperears.integration.ControlAppSpec
import dev.hyperears.integration.DeviceLifecycle
import dev.hyperears.integration.EarbudState
import dev.hyperears.integration.HeadsetFormFactor
import dev.hyperears.integration.NoiseMode
import dev.hyperears.integration.StandardEarbudAdapter
import dev.hyperears.integration.SystemProfileState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalControllerContractTest {
    @Test
    fun bluetoothAddressAndPackageSanitizationRejectMalformedInputs() {
        assertEquals("02:00:00:12:34:56", ExternalControllerContract.normalizeBluetoothAddress("02-00-00-12-34-56"))
        assertNull(ExternalControllerContract.normalizeBluetoothAddress("02:00:00:12:34"))
        assertNull(ExternalControllerContract.normalizeBluetoothAddress("not-a-mac"))
        assertEquals("com.heytap.headset", ExternalControllerContract.sanitizePackageName(" com.heytap.headset "))
        assertNull(ExternalControllerContract.sanitizePackageName("bad package"))
        assertNull(ExternalControllerContract.sanitizePackageName("singleword"))
    }

    @Test
    fun incrementalControllerUpdatesMergeComponentBatteryNoiseModeAndNavigationPriority() {
        val address = "02:00:00:12:34:56"
        val controller = ControlAppSpec("com.thirdparty.controller", "ThirdParty Buds")
        val firstUpdate = ExternalControllerUpdate(
            address = address,
            controllerPackage = controller.packageName,
            controllerName = controller.displayName,
            deviceName = "Custom Buds Pro",
            formFactor = HeadsetFormFactor.TWS,
            left = ExternalBatteryField(specified = true, percent = 92, charging = false),
            right = ExternalBatteryField(specified = true, percent = 88, charging = false),
            chargingCase = ExternalBatteryField(specified = true, percent = 65, charging = true),
            noiseModeSpecified = true,
            noiseMode = NoiseMode.ANC,
            supportedNoiseModes = setOf(NoiseMode.ANC, NoiseMode.OFF, NoiseMode.TRANSPARENCY, NoiseMode.WIND),
            present = ExternalPresentMode.POPUP,
        )

        val override1 = ExternalControllerOverride(address).merge(firstUpdate, controller)
        val baseState = EarbudState(
            adapter = StandardEarbudAdapter().snapshot(),
            deviceName = "Generic BT",
            address = address,
            lifecycle = DeviceLifecycle(systemProfile = SystemProfileState.CONNECTED),
            revision = 1,
        )
        val projected1 = override1.applyTo(baseState)
        val adapter1 = requireNotNull(projected1.adapter)

        assertEquals("Custom Buds Pro", projected1.deviceName)
        assertEquals(BatterySource.PRIVATE_PROTOCOL, adapter1.batterySource)
        assertTrue(adapter1.capabilities.battery)
        assertTrue(adapter1.capabilities.noiseControl)
        assertTrue(adapter1.capabilities.windNoiseControl)
        assertEquals(controller, adapter1.controlApps.first())
        assertEquals(92, projected1.battery.left.percent)
        assertEquals(88, projected1.battery.right.percent)
        assertEquals(65, projected1.battery.case.percent)
        assertTrue(projected1.battery.case.charging)
        assertEquals(NoiseMode.ANC, projected1.noiseMode)

        // Second incremental update changes only noise mode; battery telemetry must survive intact.
        val secondUpdate = ExternalControllerUpdate(
            address = address,
            controllerPackage = controller.packageName,
            controllerName = null,
            noiseModeSpecified = true,
            noiseMode = NoiseMode.TRANSPARENCY,
        )
        val override2 = override1.merge(secondUpdate, controller)
        val projected2 = override2.applyTo(baseState)
        assertEquals(NoiseMode.TRANSPARENCY, projected2.noiseMode)
        assertEquals(92, projected2.battery.left.percent)
        assertEquals(65, projected2.battery.case.percent)
    }

    @Test
    fun onlyAuthenticatedOwnerOrAuthenticatedRelayCanNameTheController() {
        val caller = "org.example.control"
        val other = "org.example.other"
        assertNull(ExternalControllerContract.controllerIdentity(null, caller))
        assertNull(ExternalControllerContract.controllerIdentity(ModuleContract.MODULE_PACKAGE, null))
        assertEquals(caller, ExternalControllerContract.controllerIdentity(caller, other))
        assertEquals(caller, ExternalControllerContract.controllerIdentity(ModuleContract.MODULE_PACKAGE, caller))
        val active = ExternalControllerOverride("02:00:00:12:34:56", ControlAppSpec(caller, "Controller"))
        assertTrue(active.belongsTo(caller))
        assertTrue(!active.belongsTo(other))
    }

    @Test
    fun oneReportedModeIsNotPermissionToOfferUnconfirmedModes() {
        val address = "02:00:00:12:34:56"
        val controller = ControlAppSpec("org.example.buds", "Buds")
        val telemetry = ExternalControllerUpdate(
            address, controller.packageName, null, noiseModeSpecified = true, noiseMode = NoiseMode.ANC,
        )
        val status = ExternalControllerOverride(address).merge(telemetry, controller)
        val shown = status.applyTo(EarbudState(address = address))
        assertEquals(NoiseMode.ANC, shown.noiseMode)
        assertTrue(requireNotNull(shown.adapter).supportedNoiseModes.isEmpty())
        val cleared = status.merge(telemetry.copy(supportedNoiseModes = emptySet()), controller)
        assertNull(cleared.applyTo(shown).noiseMode)
    }
}
