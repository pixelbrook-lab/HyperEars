package dev.hyperears.presentation

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.PowerManager
import android.os.SystemClock
import dev.hyperears.hook.HookContext
import dev.hyperears.hook.ModuleLog
import dev.hyperears.hook.maskBluetoothAddress
import dev.hyperears.integration.EarbudAdapterRegistry
import dev.hyperears.integration.HeadsetFormFactor
import dev.hyperears.integration.OppoEncoFree4Adapter
import dev.hyperears.integration.PlatformReservedHeadsetPolicy
import dev.hyperears.runtime.toEarbudIdentity
import dev.hyperears.settings.HeadsetConnectionPresentation
import dev.hyperears.settings.ModuleSettings
import java.util.Locale

internal fun isClassicAclEvent(intent: Intent): Boolean =
    intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_BREDR) ==
        BluetoothDevice.TRANSPORT_BREDR

internal fun scanPolicyChanged(before: ModuleSettings, after: ModuleSettings): Boolean =
    before.modulePaused != after.modulePaused ||
        before.bleLidOpenPopup != after.bleLidOpenPopup ||
        before.headsetConnectionPresentation != after.headsetConnectionPresentation ||
        before.disabledAdapterIds != after.disabledAdapterIds ||
        before.forcedAdapterIds != after.forcedAdapterIds

/** Observes native scans, filtered interactive scans and BR/EDR connections in the Xiaomi host. */
@SuppressLint("MissingPermission")
internal class BleLidOpenDetector(
    private val context: Context,
    private val settingsProvider: () -> ModuleSettings,
    private val ownershipProvider: () -> NativeOwnershipStore?,
    private val isAddressActive: (String) -> Boolean,
    private val onLidOpen: (BluetoothDevice, LidOpenMatch) -> Boolean,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val hookedMethods = mutableSetOf<java.lang.reflect.Method>()
    private val bursts = BlePopupBursts(COOLDOWN_MS)
    private val free4Wake = mutableMapOf<String, Free4WakeDetector>()
    private val cooldownUntilElapsed = mutableMapOf<String, Long>()
    private val disconnectedAtElapsed = mutableMapOf<String, Long>()
    private var activeScanner: BluetoothLeScanner? = null
    private var activeScanMode: Int? = null
    private val downgradeScanRunnable = Runnable {
        scheduleScanIfEligible("downgrade-to-balanced", highDuty = false)
    }
    private val refreshBalancedRunnable = Runnable {
        if (activeScanMode != null) {
            stopScan("periodic-cycle")
            scheduleScanIfEligible("periodic-cycle", highDuty = false)
        }
    }

    private var activeCallback: ScanCallback? = null
    private fun newCallback() = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            if (activeCallback === this && result != null) inspectScanResult(result, "active-ble")
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>?) {
            if (activeCallback !== this) return
            results?.forEach { inspectScanResult(it, "active-ble-batch") }
        }

        override fun onScanFailed(errorCode: Int) {
            if (activeCallback !== this) return
            activeCallback = null
            free4Wake.clear()
            activeScanMode = null
            activeScanner = null
            handler.removeCallbacks(downgradeScanRunnable)
            handler.removeCallbacks(refreshBalancedRunnable)
            ModuleLog.debug(TAG, "interactive scan failed code=$errorCode")
        }
    }

    init {
        context.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    when (intent.action) {
                        Intent.ACTION_SCREEN_ON,
                        Intent.ACTION_USER_PRESENT,
                        -> scheduleScanIfEligible(intent.action ?: "screen", highDuty = true)

                        Intent.ACTION_SCREEN_OFF -> stopScan("screen-off")

                        BluetoothAdapter.ACTION_STATE_CHANGED -> {
                            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                            if (state == BluetoothAdapter.STATE_ON) {
                                scheduleScanIfEligible("bt-on", highDuty = true)
                            } else if (state != BluetoothAdapter.STATE_TURNING_ON) {
                                stopScan("bt-off")
                            }
                        }

                        BluetoothDevice.ACTION_ACL_CONNECTED -> {
                            if (!isClassicAclEvent(intent)) return
                            val device = intent.getParcelableExtra(
                                BluetoothDevice.EXTRA_DEVICE,
                                BluetoothDevice::class.java,
                            )
                            if (device != null) {
                                onFastAclConnected(device, source = "system-acl-broadcast")
                            }
                        }

                        BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                            if (!isClassicAclEvent(intent)) return
                            val device = intent.getParcelableExtra(
                                BluetoothDevice.EXTRA_DEVICE,
                                BluetoothDevice::class.java,
                            )
                            if (device != null) {
                                onFastAclDisconnected(device)
                            }
                        }
                    }
                }
            },
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            },
            Context.RECEIVER_EXPORTED,
        )
        handler.postDelayed({ scheduleScanIfEligible("host-ready", highDuty = true) }, 500L)
    }

    fun installNativeScanHooks(loader: ClassLoader, configure: (HookContext, ClassLoader) -> Unit) {
        val targets = listOf(
            "com.android.bluetooth.ble.app.MiuiFastConnectService" to "handleScanCallBack",
            "com.android.bluetooth.ble.app.fastconnect.MiuiFastConnectService" to "handleScanCallBack",
            "com.android.bluetooth.ble.app.fastconnect.MiuiNearbyOnScanResult" to "onScanResult",
        )
        for ((className, methodName) in targets) {
            runCatching {
                val hook = object : HookContext() {
                    override fun install() {
                        val method = findMethod(
                            className,
                            methodName,
                            Int::class.javaPrimitiveType!!,
                            ScanResult::class.java,
                        )
                        if (method in hookedMethods) return
                        hookBefore(method) {
                            val scanResult = args.getOrNull(1) as? ScanResult ?: return@hookBefore
                            if (isRelevant(scanResult)) handler.post { inspectScanResult(scanResult, "native-hook") }
                        }
                        hookedMethods.add(method)
                        ModuleLog.debug(TAG, "installed scan hook $className#$methodName")
                    }
                }
                configure(hook, loader)
                hook.install()
            }
        }
    }

    fun onSettingsChanged() {
        val current = settingsProvider()
        if (!isFeatureEligible(current)) {
            stopScan("settings-disabled")
        } else {
            scheduleScanIfEligible("settings-enabled", highDuty = true)
        }
    }

    fun onFastAclConnected(device: BluetoothDevice, source: String = "jni-acl") {
        if (!isFeatureEligible(settingsProvider())) return
        free4Wake.remove(device.address.uppercase(Locale.ROOT))
        handleFastAclConnected(device, source)
        if (eligibleBondedCandidates(includeConnected = false).isEmpty()) {
            stopScan("all-candidates-connected")
        }
    }

    fun onFastAclDisconnected(device: BluetoothDevice) {
        val addr = runCatching { device.address }.getOrNull()?.uppercase(Locale.ROOT) ?: return
        val now = SystemClock.elapsedRealtime()
        disconnectedAtElapsed.entries.removeAll { now - it.value >= DISCONNECT_QUIET_MS }
        disconnectedAtElapsed[addr] = now
        cooldownUntilElapsed.remove(addr)
        bursts.reset(addr)
        free4Wake.remove(addr)
        handler.postDelayed(
            { scheduleScanIfEligible("post-disconnect-ready", highDuty = true) },
            DISCONNECT_QUIET_MS + 100L,
        )
    }

    private fun isFeatureEligible(current: ModuleSettings): Boolean =
        !current.modulePaused &&
            current.bleLidOpenPopup &&
            current.headsetConnectionPresentation != HeadsetConnectionPresentation.OFF &&
            current.headsetConnectionPresentation != HeadsetConnectionPresentation.SYSTEM_HINT

    private fun isScreenInteractiveAndUnlocked(): Boolean {
        val power = context.getSystemService(PowerManager::class.java)
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        return power?.isInteractive == true && keyguard?.isKeyguardLocked != true
    }

    private fun scheduleScanIfEligible(reason: String, highDuty: Boolean) {
        handler.post {
            val current = settingsProvider()
            if (!isFeatureEligible(current) || !isScreenInteractiveAndUnlocked()) {
                stopScan("ineligible-or-locked")
                return@post
            }
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            if (adapter == null || !adapter.isEnabled) {
                stopScan("bt-disabled")
                return@post
            }
            val candidates = eligibleBondedCandidates(includeConnected = false)
            if (candidates.isEmpty()) {
                stopScan("no-disconnected-candidates")
                return@post
            }
            val desiredMode = if (highDuty) {
                ScanSettings.SCAN_MODE_LOW_LATENCY
            } else {
                ScanSettings.SCAN_MODE_BALANCED
            }
            if (activeScanMode == desiredMode) {
                observeFree4Candidates(candidates)
                if (highDuty) {
                    handler.removeCallbacks(downgradeScanRunnable)
                    handler.postDelayed(downgradeScanRunnable, HIGH_DUTY_BOOST_MS)
                }
                return@post
            }
            if (activeScanMode == ScanSettings.SCAN_MODE_LOW_LATENCY && !highDuty) {
                // Deliberate downgrade after boost window completes.
                stopScan("switching-to-balanced")
            } else if (activeScanMode != null) {
                stopScan("upgrading-to-low-latency")
            }
            val scanner = adapter.bluetoothLeScanner ?: return@post
            val scanSettings = ScanSettings.Builder()
                .setScanMode(desiredMode)
                .setReportDelay(0L)
                .build()
            runCatching {
                val filters = listOf(
                    ScanFilter.Builder().setServiceData(FAST_PAIR, byteArrayOf()).build(),
                    ScanFilter.Builder().setManufacturerData(OPPO_ID, byteArrayOf()).build(),
                )
                val callback = newCallback()
                scanner.startScan(filters, scanSettings, callback)
                activeCallback = callback
                activeScanner = scanner
                activeScanMode = desiredMode
                observeFree4Candidates(candidates)
                handler.removeCallbacks(downgradeScanRunnable)
                handler.removeCallbacks(refreshBalancedRunnable)
                if (highDuty) {
                    handler.postDelayed(downgradeScanRunnable, HIGH_DUTY_BOOST_MS)
                } else {
                    handler.postDelayed(refreshBalancedRunnable, BALANCED_REFRESH_CYCLE_MS)
                }
                ModuleLog.debug(TAG, "started scan mode=$desiredMode reason=$reason candidates=${candidates.size}")
            }.onFailure {
                stopScan("scan-error")
                ModuleLog.warn(TAG, "unable to start interactive scan", it)
            }
        }
    }

    private fun observeFree4Candidates(candidates: List<BondedEarbudCandidate>) {
        val free4 = candidates.filter { it.adapterId == OppoEncoFree4Adapter.ID }.map { it.address }
        free4Wake.keys.retainAll(free4.toSet())
        for (address in free4) {
            free4Wake.getOrPut(address) { Free4WakeDetector(SystemClock.elapsedRealtime()) }
        }
    }

    private fun stopScan(reason: String) {
        free4Wake.clear()
        handler.removeCallbacks(downgradeScanRunnable)
        handler.removeCallbacks(refreshBalancedRunnable)
        val scanCallback = activeCallback ?: return
        activeCallback = null
        val scanner = activeScanner
        activeScanMode = null
        activeScanner = null
        runCatching { scanner?.stopScan(scanCallback) }
        ModuleLog.debug(TAG, "stopped scan reason=$reason")
    }

    private fun handleFastAclConnected(device: BluetoothDevice, source: String) {
        val current = settingsProvider()
        if (!isFeatureEligible(current) || !isScreenInteractiveAndUnlocked()) return
        val key = runCatching { device.address }.getOrNull()?.uppercase(Locale.ROOT) ?: return
        disconnectedAtElapsed.remove(key)
        if (isAddressActive(key)) return
        val now = SystemClock.elapsedRealtime()
        if (now < (cooldownUntilElapsed[key] ?: 0L)) return
        val candidate = eligibleBondedCandidates(includeConnected = true)
            .firstOrNull { it.address.equals(key, ignoreCase = true) } ?: return
        val fastMatch = LidOpenMatch(
            candidate = candidate,
            battery = null,
            singleBattery = candidate.formFactor == HeadsetFormFactor.HEADPHONES,
            rssi = -45,
            reason = source,
        )
        ModuleLog.debug(TAG) {
            "fast ACL connected popup trigger source=$source address=${maskBluetoothAddress(key)} adapter=${candidate.adapterId}"
        }
        if (onLidOpen(device, fastMatch)) {
            cooldownUntilElapsed[key] = now + COOLDOWN_MS
        }
    }

    private fun isRelevant(result: ScanResult): Boolean {
        if (result.rssi < BleEarbudAdvertisementParser.MIN_LID_OPEN_RSSI) return false
        val record = result.scanRecord ?: return false
        if (record.getServiceData(FAST_PAIR) != null) return true
        val vendor = record.getManufacturerSpecificData(OPPO_ID) ?: return false
        return vendor.size == 5 || vendor.size == 13 || vendor.size == 16 || vendor.size == 20
    }

    private fun inspectScanResult(result: ScanResult, source: String) {
        if (!isFeatureEligible(settingsProvider()) || !isRelevant(result)) return
        val record = result.scanRecord ?: return
        val bleAddress = runCatching { result.device?.address }.getOrNull() ?: return
        val fastPair = record.getServiceData(FAST_PAIR)
        val vendor = record.getManufacturerSpecificData(OPPO_ID)
        val wake = if (vendor != null && fastPair == null && activeScanMode != null &&
            (vendor.size == 16 || vendor.size == 20)) {
            val sampleMs = result.timestampNanos / 1_000_000L
            if (SystemClock.elapsedRealtime() - sampleMs !in 0L..750L) return
            val address = bleAddress.uppercase(Locale.ROOT)
            val detector = free4Wake[address] ?: return
            if (!detector.observe(sampleMs, result.rssi, vendor.size, exactAddress = true)) return
            true
        } else false
        if (fastPair != null && BleEarbudAdvertisementParser.parseFastPairBattery(fastPair) == null) return
        if (!wake && fastPair == null && (vendor == null || !BleEarbudAdvertisementParser.hasOppoBattery(vendor))) return
        if (!isScreenInteractiveAndUnlocked()) return
        val candidates = eligibleBondedCandidates(includeConnected = false)
        if (candidates.isEmpty()) return
        val observation = BleObservation(
            bleAddress = bleAddress,
            deviceName = record.deviceName,
            rssi = result.rssi,
            serviceData = fastPair?.let { mapOf(BleEarbudAdvertisementParser.FAST_PAIR_SERVICE_UUID to it) }.orEmpty(),
            manufacturerData = vendor?.let { mapOf(OPPO_ID to it) }.orEmpty(),
        )
        val match = if (wake) {
            val verified = candidates.singleOrNull {
                it.address.equals(bleAddress, ignoreCase = true) && it.adapterId == OppoEncoFree4Adapter.ID
            } ?: return
            LidOpenMatch(verified, battery = null, singleBattery = false, result.rssi, "free4-wake-burst")
        } else BleEarbudAdvertisementParser.match(candidates, observation) ?: return
        val key = match.candidate.address.uppercase(Locale.ROOT)
        val now = SystemClock.elapsedRealtime()
        // Ignore trailing BLE frames emitted for ~3s right after putting earbuds back and closing the case.
        val lastDisc = disconnectedAtElapsed[key]
        if (lastDisc != null && now - lastDisc < DISCONNECT_QUIET_MS) {
            return
        }
        if (bursts.isRepeat(key, now)) return
        val cooldownUntil = cooldownUntilElapsed[key] ?: 0L
        if (now < cooldownUntil) return

        val btAdapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        val bondedDevice = runCatching { btAdapter.getRemoteDevice(key) }.getOrNull() ?: return
        if (isDevicePhysicallyConnected(bondedDevice)) return

        ModuleLog.debug(TAG) {
            "lid-open matched address=${maskBluetoothAddress(key)} source=$source " +
                "reason=${match.reason} rssi=${match.rssi} hasBattery=${match.battery != null}"
        }
        if (onLidOpen(bondedDevice, match)) {
            bursts.submitted(key, now)
            cooldownUntilElapsed[key] = now + COOLDOWN_MS
        }
    }

    private fun eligibleBondedCandidates(includeConnected: Boolean): List<BondedEarbudCandidate> {
        val current = settingsProvider()
        val ownership = ownershipProvider() ?: return emptyList()
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return emptyList()
        val bonded = runCatching { adapter.bondedDevices }.getOrNull().orEmpty()
        return bonded.mapNotNull { device ->
            val address = runCatching { device.address }.getOrNull()?.uppercase(Locale.ROOT) ?: return@mapNotNull null
            if (isAddressActive(address)) return@mapNotNull null
            if (!includeConnected && isDevicePhysicallyConnected(device)) return@mapNotNull null
            if (ownership.read(address) != NativeAdmission.HYPEREARS) return@mapNotNull null
            val identity = runCatching { device.toEarbudIdentity() }.getOrNull() ?: return@mapNotNull null
            if (PlatformReservedHeadsetPolicy.reserves(identity)) return@mapNotNull null
            val matchedAdapter = EarbudAdapterRegistry.forIntegration(
                identity = identity,
                disabledAdapterIds = current.disabledAdapterIds,
                forcedAdapterId = current.forcedAdapterIds[address],
            ) ?: return@mapNotNull null
            BondedEarbudCandidate(
                address = address,
                name = identity.deviceName?.takeIf(String::isNotBlank) ?: matchedAdapter.displayName,
                adapterId = matchedAdapter.id,
                formFactor = matchedAdapter.formFactor,
            )
        }
    }

    private fun isDevicePhysicallyConnected(device: BluetoothDevice): Boolean =
        runCatching {
            BluetoothDevice::class.java.getMethod("isConnected").invoke(device) == true
        }.getOrDefault(false)

    private companion object {
        const val TAG = "BleLidOpen"
        val FAST_PAIR: ParcelUuid = ParcelUuid.fromString(BleEarbudAdvertisementParser.FAST_PAIR_SERVICE_UUID)
        const val OPPO_ID = 0x079A
        const val HIGH_DUTY_BOOST_MS = 15_000L
        const val BALANCED_REFRESH_CYCLE_MS = 8 * 60_000L
        const val DISCONNECT_QUIET_MS = 3_200L
        const val COOLDOWN_MS = 2_200L
    }
}
