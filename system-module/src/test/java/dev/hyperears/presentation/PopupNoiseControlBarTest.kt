package dev.hyperears.presentation

import dev.hyperears.integration.DeviceLifecycle
import dev.hyperears.integration.EarbudAdapterRegistry
import dev.hyperears.integration.EarbudCapabilities
import dev.hyperears.integration.EarbudIdentity
import dev.hyperears.integration.EarbudState
import dev.hyperears.integration.MoondropPillAdapter
import dev.hyperears.integration.NoiseMode
import dev.hyperears.integration.OppoEncoFree4Adapter
import dev.hyperears.integration.SystemProfileState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PopupNoiseControlBarTest {
    @After
    fun tearDown() {
        PopupNoiseControlBar.clearOptimisticForTest()
    }

    @Test
    fun oppoEncoFree4ExposesThreeNoiseScenesImmediatelyDuringPreConnect() {
        val preConnectState = EarbudState(
            adapter = OppoEncoFree4Adapter().snapshot(),
            deviceName = "OPPO Enco Free4",
            address = "02:00:00:12:34:56",
            lifecycle = DeviceLifecycle(systemProfile = SystemProfileState.CONNECTED),
        )
        assertTrue(PopupNoiseControlBar.supportsPopupControls(preConnectState))
        assertEquals(
            listOf(NoiseMode.ANC, NoiseMode.OFF, NoiseMode.TRANSPARENCY),
            PopupNoiseControlBar.resolvePopupNoiseModes(preConnectState),
        )
    }

    @Test
    fun openClipEarbudsNeverShowFakeNoiseControlPills() {
        val freeClipAdapter = requireNotNull(
            EarbudAdapterRegistry.forIntegration(
                EarbudIdentity(deviceName = "HUAWEI FreeClip", standardHeadset = true),
            ),
        )
        val freeClipState = EarbudState(
            adapter = freeClipAdapter.snapshot(),
            deviceName = "HUAWEI FreeClip",
            address = "AA:BB:CC:11:22:33",
            lifecycle = DeviceLifecycle(systemProfile = SystemProfileState.CONNECTED),
        )
        val pillState = EarbudState(
            adapter = MoondropPillAdapter().snapshot(),
            deviceName = "MOONDROP Pill",
            address = "AA:BB:CC:11:22:44",
            lifecycle = DeviceLifecycle(systemProfile = SystemProfileState.CONNECTED),
        )
        assertFalse(PopupNoiseControlBar.supportsPopupControls(freeClipState))
        assertFalse(PopupNoiseControlBar.supportsPopupControls(pillState))
    }

    @Test
    fun explicitAdapterWindCapabilityExtendsPopupToFourScenes() {
        val base = OppoEncoFree4Adapter().snapshot()
        val windCapable = base.copy(
            capabilities = EarbudCapabilities(battery = true, noiseControl = true, windNoiseControl = true),
            supportedNoiseModes = setOf(NoiseMode.TRANSPARENCY, NoiseMode.ANC, NoiseMode.WIND, NoiseMode.OFF),
        )
        val state = EarbudState(
            adapter = windCapable,
            deviceName = "Test Wind Buds",
            address = "02:00:00:12:34:56",
            lifecycle = DeviceLifecycle(systemProfile = SystemProfileState.CONNECTED),
        )
        assertEquals(
            listOf(NoiseMode.ANC, NoiseMode.OFF, NoiseMode.TRANSPARENCY, NoiseMode.WIND),
            PopupNoiseControlBar.resolvePopupNoiseModes(state),
        )
    }

    @Test
    fun optimisticSceneSelectionHoldsAgainstStaleFramesUntilDeviceCatchesUp() {
        val addr = "02:00:00:12:34:56"
        val supported = listOf(NoiseMode.ANC, NoiseMode.OFF, NoiseMode.TRANSPARENCY)

        assertNull(PopupNoiseControlBar.effectiveSelectedMode(addr, reported = null, supported = supported, nowElapsedMs = 1_000L))

        // User taps Transparency during pre-connect at t=1000ms.
        PopupNoiseControlBar.recordOptimisticSelection(addr, NoiseMode.TRANSPARENCY, nowElapsedMs = 1_000L)
        assertEquals(
            NoiseMode.TRANSPARENCY,
            PopupNoiseControlBar.effectiveSelectedMode(addr, reported = NoiseMode.ANC, supported = supported, nowElapsedMs = 2_500L),
        )

        // Device finishes switching and reports Transparency at t=3000ms -> optimistic lock clears cleanly.
        assertEquals(
            NoiseMode.TRANSPARENCY,
            PopupNoiseControlBar.effectiveSelectedMode(addr, reported = NoiseMode.TRANSPARENCY, supported = supported, nowElapsedMs = 3_000L),
        )

        // Subsequent physical pinch on earbud stem to ANC is reflected immediately!
        assertEquals(
            NoiseMode.ANC,
            PopupNoiseControlBar.effectiveSelectedMode(addr, reported = NoiseMode.ANC, supported = supported, nowElapsedMs = 3_500L),
        )
    }

    @Test
    fun anUnconfirmedTapDoesNotBecomeTheLastKnownHardwareState() {
        val address = "02:00:00:12:34:56"
        val supported = listOf(NoiseMode.ANC, NoiseMode.OFF)
        PopupNoiseControlBar.recordOptimisticSelection(address, NoiseMode.ANC, 10)
        assertNull(PopupNoiseControlBar.rememberedMode(address))
        assertNull(PopupNoiseControlBar.effectiveSelectedMode(address, null, supported, 9_000))
        PopupNoiseControlBar.rememberAuthoritativeMode(address, NoiseMode.OFF)
        PopupNoiseControlBar.recordOptimisticSelection(address, NoiseMode.ANC, 10_000)
        PopupNoiseControlBar.forgetPending(address)
        assertEquals(NoiseMode.OFF, PopupNoiseControlBar.effectiveSelectedMode(address, null, supported, 10_001))
    }

    @Test
    fun familyNameOrOneExplicitModeDoesNotGrantThreeControls() {
        val base = OppoEncoFree4Adapter().snapshot()
        for (adapter in listOf(base.copy(id = "oppo-unknown"),
            base.copy(supportedNoiseModes = setOf(NoiseMode.OFF)))) {
            assertFalse(PopupNoiseControlBar.supportsPopupControls(EarbudState(adapter = adapter)))
        }
    }

    @Test
    fun free4SelectionStaysPendingUntilHardwareReplyOrTheQueueDeadline() {
        val address = "02:00:00:12:34:56"
        val supported = listOf(NoiseMode.ANC, NoiseMode.OFF)
        PopupNoiseControlBar.rememberAuthoritativeMode(address, NoiseMode.OFF)
        PopupNoiseControlBar.recordOptimisticSelection(address, NoiseMode.ANC, 100L, holdMs = 25_000L)
        assertEquals(NoiseMode.ANC, PopupNoiseControlBar.effectiveSelectedMode(address, NoiseMode.OFF, supported, 24_000L))
        assertEquals(NoiseMode.ANC, PopupNoiseControlBar.pendingMode(address))
        assertEquals(NoiseMode.OFF, PopupNoiseControlBar.rememberedMode(address))
        assertEquals(NoiseMode.OFF, PopupNoiseControlBar.effectiveSelectedMode(address, NoiseMode.OFF, supported, 25_100L))
        assertNull(PopupNoiseControlBar.pendingMode(address))
        PopupNoiseControlBar.recordOptimisticSelection(address, NoiseMode.ANC, 26_000L, holdMs = 25_000L)
        PopupNoiseControlBar.rememberAuthoritativeMode(address, NoiseMode.ANC)
        assertNull(PopupNoiseControlBar.pendingMode(address))
    }
}
