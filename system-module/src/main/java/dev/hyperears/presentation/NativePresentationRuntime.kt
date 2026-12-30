package dev.hyperears.presentation

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import dev.hyperears.bridge.BroadcastIdentity
import dev.hyperears.bridge.DeviceStateRegistry
import dev.hyperears.bridge.ExternalPresentMode
import dev.hyperears.bridge.HeadsetSettingsNavigator
import dev.hyperears.bridge.ModuleContract
import dev.hyperears.bridge.NativePresentationContract
import dev.hyperears.hook.HookContext
import dev.hyperears.hook.ModuleLog
import dev.hyperears.hook.maskBluetoothAddress
import dev.hyperears.integration.BatteryFeatureState
import dev.hyperears.integration.BatterySource
import dev.hyperears.integration.ControlOwnership
import dev.hyperears.integration.DeviceLifecycle
import dev.hyperears.integration.EarbudAdapterRegistry
import dev.hyperears.integration.EarbudCapabilities
import dev.hyperears.integration.EarbudState
import dev.hyperears.integration.NoiseMode
import dev.hyperears.integration.NoiseModeFeatureState
import dev.hyperears.integration.StandardControlRequest
import dev.hyperears.integration.StandardEarbudAdapter
import dev.hyperears.integration.SystemProfileState
import dev.hyperears.integration.withFeature
import dev.hyperears.runtime.toEarbudIdentity
import dev.hyperears.settings.HeadsetConnectionPresentation
import dev.hyperears.settings.ModuleSettingsRuntime
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/** One serialized consumer of accepted Adapter state in each native headset host process. */
internal class NativePresentationRuntime(
    private val context: Context,
    private val uiProcess: Boolean,
    private val configure: (HookContext, ClassLoader) -> Unit,
) {
    private data class Record(
        val state: EarbudState,
        val session: String,
        val metadata: NativePresentationMetadata,
        val producer: IBinder,
    ) {
        val active: Boolean get() = state.sessionActive && metadata.admission != NativeAdmission.SYSTEM
    }

    private val handler = Handler(Looper.getMainLooper())
    private val registry = DeviceStateRegistry()
    private val records = ConcurrentHashMap<String, Record>()
    private val gate = ConnectionPresentationGate()
    private val gateDecisions = mutableMapOf<String, Pair<String, String>>()
    private var ownershipStore: NativeOwnershipStore? = null
    private val hostAvailability = NativeHostAvailability()
    private val ownershipReadings = NativeAdmissionCache()
    private var flow: NativePresentationFlow? = null
    private var producer: IBinder? = null
    private var producerDeath: IBinder.DeathRecipient? = null
    private val retiredProducers = ArrayDeque<IBinder>()
    private val localPreConnectProducer = Binder()
    private val openedPreConnectByAddress = ConcurrentHashMap<String, Long>()
    private var preConnectCloseDeadline: Runnable? = null
    private var windowBridge: NativeWindowBridge? = null
    private var windowKind = NativeWindowKind.AIRPODS
    private var legacyVerified = false
    private var windowAttempted = false
    private var popupCompatible = false
    private var scene: NativePresentationScene? = null
    private var hint: NativeConnectionPresenter? = null
    private var details: NativeDetailNotification? = null
    private var detailResolutionStarted = false
    private var lidOpenDetector: BleLidOpenDetector? = null
    private var settings = ModuleSettingsRuntime.current
    private var launch: PopupLaunch? = null
    private val activeWindow: String? get() = launch?.id
    private val activeWindowAddress: String? get() = launch?.address
    private var recoveringLaunch = false
    private var windowLifetime: IBinder? = null
    private var windowDeath: IBinder.DeathRecipient? = null
    private var windowDeadline: Runnable? = null

    init {
        if (!uiProcess) {
            prepareHost()
            lidOpenDetector = BleLidOpenDetector(
                context = context,
                settingsProvider = { settings },
                ownershipProvider = { ownershipStore },
                isAddressActive = { address -> records[address.uppercase(Locale.ROOT)]?.active == true },
                onLidOpen = ::handleBleLidOpen,
            )
        }
        context.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                runCatching {
                    when (intent.action) {
                        ModuleContract.ACTION_STATE_CHANGED -> {
                            if (BroadcastIdentity.accepts(context, sentFromPackage, sentFromUid,
                                    ModuleContract.BLUETOOTH_PACKAGE)) accept(intent)
                        }
                        NativePresentationContract.ACTION_EXTERNAL_PRESENT -> {
                            if (BroadcastIdentity.accepts(context, sentFromPackage, sentFromUid,
                                    ModuleContract.BLUETOOTH_PACKAGE)) externalPresent(intent)
                        }
                        NativePresentationContract.ACTION_FAST_ACL_CONNECTED -> {
                            if (!uiProcess && BroadcastIdentity.accepts(context, sentFromPackage, sentFromUid,
                                    ModuleContract.BLUETOOTH_PACKAGE)) {
                                NativePresentationContract.readFastAclDevice(intent)?.let { device ->
                                    lidOpenDetector?.onFastAclConnected(device, source = "jni-acl")
                                }
                            }
                        }
                        NativePresentationContract.ACTION_FAST_ACL_DISCONNECTED -> {
                            if (BroadcastIdentity.accepts(context, sentFromPackage, sentFromUid,
                                    ModuleContract.BLUETOOTH_PACKAGE)) {
                                val device = NativePresentationContract.readFastAclDevice(intent)
                                val addr = device?.address?.uppercase(Locale.ROOT)
                                if (!uiProcess && device != null) {
                                    lidOpenDetector?.onFastAclDisconnected(device)
                                }
                                if (addr != null) deviceDisconnected(addr)
                            }
                        }
                        NativePresentationContract.ACTION_CASE_LID_OPENED -> {
                            if (BroadcastIdentity.accepts(context, sentFromPackage, sentFromUid,
                                    ModuleContract.BLUETOOTH_PACKAGE)) caseLidOpened(intent)
                        }
                        NativePresentationContract.ACTION_PREVIEW -> if (!uiProcess &&
                            BroadcastIdentity.accepts(context, sentFromPackage, sentFromUid,
                                ModuleContract.MODULE_PACKAGE)) preview(intent)
                        NativePresentationContract.ACTION_WINDOW -> if (!uiProcess &&
                            BroadcastIdentity.accepts(context, sentFromPackage, sentFromUid,
                                ModuleContract.NATIVE_HEADSET_PACKAGE)) windowChanged(intent)
                        Intent.ACTION_SCREEN_OFF -> windowBridge?.closeAll("screen off")
                        BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                            val device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                            val addr = device?.address?.uppercase(Locale.ROOT)
                            if (addr != null && isClassicAclEvent(intent)) deviceDisconnected(addr)
                        }
                    }
                }.onFailure { ModuleLog.warn(TAG, "native presentation event failed", it) }
            }
        }, IntentFilter().apply {
            addAction(ModuleContract.ACTION_STATE_CHANGED)
            addAction(NativePresentationContract.ACTION_EXTERNAL_PRESENT)
            addAction(NativePresentationContract.ACTION_FAST_ACL_CONNECTED)
            addAction(NativePresentationContract.ACTION_FAST_ACL_DISCONNECTED)
            addAction(NativePresentationContract.ACTION_CASE_LID_OPENED)
            addAction(NativePresentationContract.ACTION_PREVIEW)
            addAction(NativePresentationContract.ACTION_WINDOW)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }, Context.RECEIVER_EXPORTED)
        ModuleSettingsRuntime.observe { updated -> handler.post {
            val old = settings
            settings = updated
            if (updated.diagnosticLogging && !old.diagnosticLogging) {
                gateDecisions.clear()
                reportHostAvailability("logging-enabled")
            }
            if (old != updated) {
                ModuleLog.debug(TAG) {
                    "settings applied mode=${updated.headsetConnectionPresentation} " +
                        "detailNotification=${updated.headsetDetailNotification} " +
                        "bleLidOpen=${updated.bleLidOpenPopup} " +
                        "externalBridge=${updated.externalControllerBridge} paused=${updated.modulePaused}"
                }
            }
            if (updated.modulePaused || old.headsetConnectionPresentation != updated.headsetConnectionPresentation ||
                old.bleLidOpenPopup && !updated.bleLidOpenPopup ||
                old.externalControllerBridge && !updated.externalControllerBridge) {
                windowBridge?.closeAll("settings changed")
                openedPreConnectByAddress.clear()
                releaseWindow()
            }
            if (updated.modulePaused || !updated.headsetDetailNotification) details?.clear()
            if (scanPolicyChanged(old, updated)) lidOpenDetector?.onSettingsChanged()
            prepareDetails()
            records.values.toList().forEach { render(it, allowTransient = false) }
        } }
        BroadcastIdentity.send(context, ModuleContract.requestState(ModuleContract.NATIVE_HEADSET_PACKAGE))
        ModuleLog.debug(TAG, "receiver ready ui=$uiProcess")
    }

    /** One bounded APK scan off the main thread. Each native capability can fail independently. */
    private fun prepareHost() {
        val withDetails = settings.headsetDetailNotification && !settings.modulePaused
        detailResolutionStarted = withDetails
        thread(name = "HyperEars-native-host") {
            NativeHostScan(context).use { scan ->
                resolveHost(scan)
                if (withDetails) resolveDetails(scan)
            }
        }
    }

    private fun resolveHost(scan: NativeHostScan) {
        val started = SystemClock.elapsedRealtime()
        val environment = runCatching(::hostEnvironment)
            .getOrElse { "host environment unavailable: ${it.javaClass.simpleName}" }
        val result = runCatching { NativeHostResolver.resolve(context, scan) { key ->
            handler.post { nativeOwnershipChanged(key) }
        } }
        val resolved = SystemClock.elapsedRealtime() - started
        val timings = scan.timingsMs()
        val opened = scan.opened
        val cacheHits = scan.cacheHits
        handler.post {
            result.onSuccess { symbols ->
                symbols.ownership.onSuccess { ownershipStore = it }
                symbols.flow.onSuccess { flow = it }
                legacyVerified = symbols.legacyVerified
                val hintResult = symbols.connectionHint.mapCatching { source ->
                    val bridge = when (source) {
                        is NativeHintSource.AirPods -> NativeConnectionHint(context, source.stateReader)
                        is NativeHintSource.LegacyXiaomi -> LegacyNativeConnectionHint(context, source.notificationType, source.inlineBoundaries)
                    }
                    configure(bridge, context.classLoader)
                    bridge.install()
                    hint = bridge as NativeConnectionPresenter
                }
                hostAvailability.complete(environment + " resolveMs=$resolved hostDex=$opened cacheHits=$cacheHits legacyFingerprint=${symbols.legacyFingerprint}", linkedMapOf(
                    "ownership" to symbols.ownership.map { Unit },
                    "circulation" to symbols.flow.map { Unit },
                    "connection-hint" to hintResult.map { Unit },
                ), timings)
                reportHostAvailability("initialization")
                ownershipReadings.clear()
                ModuleLog.debug(TAG) {
                    "host ready ownership=${ownershipStore != null} flow=${flow != null} hint=${hint != null} " +
                        "legacyVerified=$legacyVerified"
                }
                lidOpenDetector?.installNativeScanHooks(context.classLoader, configure)
                lidOpenDetector?.onSettingsChanged()
                records.values.toList().forEach { render(it, allowTransient = true) }
            }.onFailure { error ->
                hostAvailability.complete(environment, mapOf("host-resolution" to Result.failure(error)))
                reportHostAvailability("initialization")
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun hostEnvironment(): String {
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }
            .getOrNull()?.let { "${it.versionName}/${it.longVersionCode}" } ?: "unavailable"
        val unlocked = runCatching { context.getSystemService(UserManager::class.java).isUserUnlocked }.getOrNull()
        return "package=${context.packageName} version=$version sdk=${Build.VERSION.SDK_INT} " +
            "unlockedAtInitialization=$unlocked deviceProtected=${context.isDeviceProtectedStorage} " +
            "startedAt=${SystemClock.elapsedRealtime()} build=${Build.FINGERPRINT} apk=${context.applicationInfo.sourceDir}"
    }

    private fun reportHostAvailability(reason: String) {
        if (ModuleSettingsRuntime.current.diagnosticLogging && !uiProcess) {
            val nearby = runCatching {
                !Settings.Global.getString(context.contentResolver, "miui_nearby_show_dialog").isNullOrEmpty()
            }.getOrNull()
            ModuleLog.debug(TAG, "nearbyOwnerPresent=$nearby ownWindow=${activeWindow != null}")
        }
        hostAvailability.report(ModuleSettingsRuntime.current.diagnosticLogging, reason) { message, error ->
            if (error == null) ModuleLog.debug(TAG, message) else ModuleLog.warn(TAG, message, error)
        }
    }

    @SuppressLint("PrivateApi")
    fun pluginReady(loader: ClassLoader) {
        lidOpenDetector?.installNativeScanHooks(loader, configure)
        if (windowAttempted) return
        val started = SystemClock.elapsedRealtime()
        val modern = runCatching { Class.forName(AirPodsWindowBridge.CONTROLLER, false, loader) }.isSuccess
        val legacy = !modern && runCatching { LegacyNativeHostContract.isCandidate(context) &&
            Class.forName(LegacyWindowSymbols.CONTROLLER, false, loader) != null }.getOrDefault(false)
        if (!modern && !legacy) return
        windowKind = if (legacy) NativeWindowKind.LEGACY_XIAOMI else NativeWindowKind.AIRPODS
        if (!uiProcess) {
            val sceneResult = runCatching { NativePresentationScene.resolve(loader, legacy) }
                .onSuccess { scene = it }
            hostAvailability.record("scene", sceneResult, SystemClock.elapsedRealtime() - started)
        }
        val popupStart = SystemClock.elapsedRealtime()
        val popupResult = runCatching {
            if (legacy) LegacyWindowSymbols(loader) else AirPodsWindowSymbols(loader)
        }
        popupCompatible = popupResult.isSuccess
        hostAvailability.record("popup-$windowKind", popupResult, SystemClock.elapsedRealtime() - popupStart)
        reportHostAvailability("plugin")
        ModuleLog.debug(TAG) {
            "plugin ready ui=$uiProcess popup=$popupCompatible scene=${scene != null} hint=${hint != null} kind=$windowKind"
        }
        // Class visibility precedes Qigsaw resource initialization on some builds. Permit
        // later loader notifications to retry symbol lookup, but never install hooks twice.
        windowAttempted = popupCompatible
        if (!popupCompatible) {
            ModuleLog.debug(TAG, "popup contract unavailable for loaded plugin")
        }
        if (!uiProcess) {
            records.values.toList().forEach { render(it, allowTransient = true) }
            return
        }
        if (!popupCompatible) return
        runCatching {
            val forBinding: (NativeWindowRequest) -> NativeWindowRequest? = { request ->
                    val address = request.state.address?.uppercase(Locale.ROOT)
                    val record = address?.let(records::get)
                    if (settings.modulePaused ||
                        request.preConnect && settings.headsetConnectionPresentation == HeadsetConnectionPresentation.OFF
                    ) null else request.forBinding(
                        latest = record?.let {
                            NativeWindowRequest(request.id, it.state, it.session, it.metadata, it.producer, request.kind)
                        },
                        currentProducer = producer,
                    )
                }
            val onOpened: (String, IBinder) -> Unit = { id, token -> sendWindowEvent(id, token) }
            val onClosed: (String) -> Unit = { id -> sendWindowEvent(id, null) }
            val onSelectNoiseMode: (String, NoiseMode, String?) -> Unit = { address, mode, token ->
                runCatching {
                    BroadcastIdentity.send(context, NativePresentationContract.popupNoiseControl(address, mode, token))
                }.onFailure { ModuleLog.warn(TAG, "popup control dispatch failed", it) }
            }
            val bridge = if (legacy) {
                LegacyXiaomiWindowBridge(context, forBinding, onOpened, onClosed, ::openHeadsetSettings, onSelectNoiseMode)
            } else {
                AirPodsWindowBridge(context, forBinding, onOpened, onClosed, ::openHeadsetSettings, onSelectNoiseMode)
            }
            bridge.also { configure(it, loader); it.install() }
        }.onSuccess { windowBridge = it }
            .onFailure { ModuleLog.warn(TAG, "native popup unavailable", it) }
    }

    private fun sendWindowEvent(id: String, token: IBinder?) {
        BroadcastIdentity.send(context, Intent(NativePresentationContract.ACTION_WINDOW)
            .setPackage(ModuleContract.NATIVE_HEADSET_PACKAGE)
            .putExtra(NativePresentationContract.EXTRA_WINDOW, id)
            .putExtras(Bundle().apply { putBinder("lifetime", token) }))
    }

    private fun deviceDisconnected(address: String) {
        openedPreConnectByAddress.remove(address)
        PopupNoiseControlBar.forgetPending(address)
        windowBridge?.closeForAddress(address, "Bluetooth disconnected")
        if (activeWindowAddress == address) releaseWindow()
    }

    private fun windowChanged(intent: Intent) {
        val current = launch ?: return
        if (intent.getStringExtra(NativePresentationContract.EXTRA_WINDOW) != current.id) return
        windowDeadline?.let(handler::removeCallbacks)
        windowDeadline = null
        val token = intent.extras?.getBinder("lifetime")
        if (token == null) {
            finishLaunch(current)
            return
        }
        windowDeath?.let { previous -> runCatching { windowLifetime?.unlinkToDeath(previous, 0) } }
        val death = IBinder.DeathRecipient { handler.post {
            if (launch === current && windowLifetime === token) finishLaunch(current)
        } }
        windowLifetime = token
        windowDeath = death
        if (runCatching { token.linkToDeath(death, 0) }.isFailure) {
            finishLaunch(current)
            return
        }
        if (current.preConnect) openedPreConnectByAddress[current.address] = SystemClock.elapsedRealtime()
        current.confirm()?.let { connection ->
            gate.markConsumed(connection)
            promoteWindow(current)
        }
    }

    private fun promoteWindow(current: PopupLaunch) {
        current.preConnect = false
        preConnectCloseDeadline?.let(handler::removeCallbacks)
        preConnectCloseDeadline = null
    }

    private fun finishLaunch(current: PopupLaunch) {
        if (launch !== current) return
        releaseWindow()
        val latest = records[current.address] ?: return
        if (!latest.active || !latest.producer.isBinderAlive || !current.shouldRetry(latest.metadata)) return
        // The gate checks freshness and screen/ownership checks still apply. Limit recovery to once.
        recoveringLaunch = true
        try {
            render(latest, allowTransient = true)
        } finally {
            recoveringLaunch = false
        }
    }

    private fun releaseWindow() {
        windowDeadline?.let(handler::removeCallbacks)
        preConnectCloseDeadline?.let(handler::removeCallbacks)
        windowDeath?.let { runCatching { windowLifetime?.unlinkToDeath(it, 0) } }
        windowDeadline = null
        preConnectCloseDeadline = null
        windowDeath = null
        windowLifetime = null
        launch = null
    }

    private fun accept(intent: Intent) {
        val nextProducer = NativePresentationContract.producer(intent) ?: return
        val metadata = NativePresentationContract.metadata(intent) ?: return
        val state = with(ModuleContract) { intent.readState() } ?: return
        val token = with(ModuleContract) { intent.readSessionToken() } ?: return
        if (nextProducer != producer) {
            if (!nextProducer.isBinderAlive || nextProducer in retiredProducers) return
            val death = IBinder.DeathRecipient { handler.post {
                if (producer == nextProducer) clear("producer died")
            } }
            if (runCatching { nextProducer.linkToDeath(death, 0) }.isFailure) return
            val hadPreviousProducer = producer != null
            producerDeath?.let { runCatching { producer?.unlinkToDeath(it, 0) } }
            producer?.let { retiredProducers.addLast(it) }
            while (retiredProducers.size > 16) retiredProducers.removeFirst()
            // Do not wipe a live pre-connect window when `:ui` receives its first Bluetooth producer.
            if (hadPreviousProducer) {
                clear("producer changed")
            }
            producer = nextProducer
            producerDeath = death
        }
        val accepted = registry.accept(state, token) ?: return
        val rawAddress = accepted.address ?: return
        val key = rawAddress.uppercase(Locale.ROOT)
        val previous = records[key]
        val echo = metadata.isReplayOfLive(
            previous?.metadata,
            sameSession = previous?.session == token && previous.producer == nextProducer,
        )
        val liveMetadata = if (echo) metadata.copy(replay = false) else metadata
        val record = Record(accepted, token, liveMetadata, nextProducer)
        records[key] = record
        PopupNoiseControlBar.rememberAuthoritativeMode(rawAddress, accepted.noiseMode)
        windowBridge?.update(accepted, token, metadata, nextProducer)
        if (!record.active) {
            gateDecisions.remove(key)
            ownershipReadings.remove(key)
            if (!metadata.replay || metadata.admission == NativeAdmission.SYSTEM) {
                openedPreConnectByAddress.remove(key)
                PopupNoiseControlBar.forgetPending(key)
            }
            details?.remove(rawAddress)
            return
        }
        if (!uiProcess && !metadata.replay && metadata.admission == NativeAdmission.HYPEREARS) {
            val current = launch?.takeIf { it.address == key }
            val confirmedAt = openedPreConnectByAddress[key]
            when {
                current != null && !current.confirmed -> current.track(metadata.connection)
                current != null -> {
                    gate.markConsumed(metadata.connection)
                    promoteWindow(current)
                }
                confirmedAt != null && SystemClock.elapsedRealtime() - confirmedAt in 0..PRE_CONNECT_HANDOFF_MS ->
                    gate.markConsumed(metadata.connection)
            }
        }
        render(record, allowTransient = !metadata.replay)
    }

    private fun externalPresent(intent: Intent) {
        val req = NativePresentationContract.readExternalPresent(intent) ?: return
        val address = req.state.address?.uppercase(Locale.ROOT) ?: return
        if (settings.modulePaused || !settings.externalControllerBridge ||
            settings.headsetConnectionPresentation == HeadsetConnectionPresentation.OFF ||
            !canPresentSnapshot(address, req.state, req.producer, req.metadata, req.preConnect)) return
        if (uiProcess) {
            windowBridge?.update(
                req.state,
                req.sessionToken,
                req.metadata,
                req.producer,
                keepPreConnect = req.preConnect,
            )
            return
        }
        val effectiveAdmission = ownershipStore?.read(address) ?: NativeAdmission.UNKNOWN
        if (effectiveAdmission != NativeAdmission.HYPEREARS) return
        val verifiedMeta = req.metadata.copy(admission = NativeAdmission.HYPEREARS)
        val record = Record(req.state, req.sessionToken, verifiedMeta, req.producer)
        if (!req.preConnect) {
            records[address] = record
        }
        // If a popup for this device is already open in `:ui`, update it in place instead of busy-failing.
        if (activeWindow != null && activeWindowAddress == address) {
            return
        }
        val presentationMode = when (req.mode) {
            ExternalPresentMode.AUTO -> settings.headsetConnectionPresentation
            ExternalPresentMode.POPUP -> HeadsetConnectionPresentation.BATTERY_POPUP
            ExternalPresentMode.ISLAND -> HeadsetConnectionPresentation.SYSTEM_HINT
            ExternalPresentMode.NONE -> return
        }
        present(record, presentationMode, manual = true, preConnect = req.preConnect)
    }

    private fun canPresentSnapshot(
        address: String,
        state: EarbudState,
        source: IBinder,
        metadata: NativePresentationMetadata,
        provisional: Boolean = false,
    ): Boolean {
        if (!state.sessionActive || metadata.replay || metadata.admission == NativeAdmission.SYSTEM ||
            !source.isBinderAlive || source in retiredProducers) return false
        val last = records[address] ?: return true
        if (provisional && last.active) return false
        return last.producer != source || last.state.revision <= state.revision
    }

    private fun caseLidOpened(intent: Intent) {
        val req = NativePresentationContract.readCaseLidOpened(intent) ?: return
        val rawAddress = req.state.address ?: return
        val address = rawAddress.uppercase(Locale.ROOT)
        if (settings.modulePaused || !settings.bleLidOpenPopup ||
            !canPresentSnapshot(address, req.state, req.producer, req.metadata)) return
        PopupNoiseControlBar.rememberAuthoritativeMode(rawAddress, req.state.noiseMode)
        if (uiProcess) {
            windowBridge?.update(req.state, req.sessionToken, req.metadata, req.producer)
            return
        }
        if (settings.headsetConnectionPresentation == HeadsetConnectionPresentation.OFF ||
            settings.headsetConnectionPresentation == HeadsetConnectionPresentation.SYSTEM_HINT
        ) {
            return
        }
        if (ownershipStore?.read(address) != NativeAdmission.HYPEREARS) return
        val verifiedMeta = req.metadata.copy(admission = NativeAdmission.HYPEREARS)
        val record = Record(req.state, req.sessionToken, verifiedMeta, req.producer)
        records[address] = record
        if (activeWindow != null && activeWindowAddress == address) {
            return
        }
        val submitted = present(record, settings.headsetConnectionPresentation, manual = true)
        ModuleLog.debug(TAG) {
            "connected case-lid-open popup result=$submitted address=${maskBluetoothAddress(rawAddress)}"
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleBleLidOpen(device: BluetoothDevice, match: LidOpenMatch): Boolean {
        if (uiProcess || settings.modulePaused || !settings.bleLidOpenPopup) return false
        // Respect explicit user preference when only the connected Super Island hint is desired.
        if (settings.headsetConnectionPresentation == HeadsetConnectionPresentation.OFF ||
            settings.headsetConnectionPresentation == HeadsetConnectionPresentation.SYSTEM_HINT
        ) {
            return false
        }
        val key = match.candidate.address.uppercase(Locale.ROOT)
        if (ownershipStore?.read(key) != NativeAdmission.HYPEREARS) return false
        val identity = runCatching { device.toEarbudIdentity() }.getOrNull()
        val matchedAdapter = identity?.let {
            EarbudAdapterRegistry.forIntegration(
                identity = it,
                disabledAdapterIds = settings.disabledAdapterIds,
                forcedAdapterId = settings.forcedAdapterIds[key],
            )
        }
        val baseSnapshot = (matchedAdapter ?: StandardEarbudAdapter()).snapshot()
        val hasKnownBattery = match.battery != null
        val snapshot = baseSnapshot.copy(
            batterySource = when {
                !hasKnownBattery -> BatterySource.PRIVATE_PROTOCOL
                match.singleBattery -> BatterySource.SYSTEM_AGGREGATE
                else -> BatterySource.PRIVATE_PROTOCOL
            },
            capabilities = EarbudCapabilities(
                battery = hasKnownBattery,
                audioHandoff = true,
            ),
        )
        var preState = EarbudState(
            adapter = snapshot,
            deviceName = match.candidate.name,
            address = match.candidate.address,
            lifecycle = DeviceLifecycle(systemProfile = SystemProfileState.CONNECTED),
            revision = 0L,
        )
        if (match.battery != null) {
            preState = preState.withFeature(BatteryFeatureState(match.battery))
        }
        PopupNoiseControlBar.rememberedMode(key)?.let { rememberedMode ->
            preState = preState.withFeature(NoiseModeFeatureState(rememberedMode))
        }
        val metadata = NativePresentationMetadata(
            connection = HeadsetConnection("ble-lid-$key-${SystemClock.elapsedRealtime()}", SystemClock.elapsedRealtime()),
            admission = NativeAdmission.HYPEREARS,
        )
        val record = Record(preState, "ble-lid-session-$key", metadata, localPreConnectProducer)
        return present(record, settings.headsetConnectionPresentation, manual = true, preConnect = true) ==
            NativePresentationResult.SUBMITTED
    }

    private fun clear(reason: String) {
        windowBridge?.closeAll(reason)
        details?.clear()
        records.clear()
        registry.clear()
        gate.clear()
        gateDecisions.clear()
        ownershipReadings.clear()
        openedPreConnectByAddress.clear()
        releaseWindow()
    }

    private fun nativeOwnershipChanged(key: String?) {
        records.values.filter(Record::active).forEach { record ->
            val address = record.state.address ?: return@forEach
            if (NativeOwnershipStore.affects(address, key)) {
                ownershipReadings.remove(address.uppercase(Locale.ROOT))
                render(record, allowTransient = false)
            }
        }
    }

    /** Read and report in the actual presentation host; MiLink is not part of this path. */
    private fun checkNativeOwnership(record: Record, refresh: Boolean = false): NativeAdmission {
        val address = record.state.address ?: return NativeAdmission.UNKNOWN
        val key = address.uppercase(Locale.ROOT)
        val admission = ownershipReadings.read(key, record.session, refresh) {
            val result = ownershipStore?.read(address) ?: NativeAdmission.UNKNOWN
            ModuleLog.debug("NativeOwnership") {
                "decision=$result address=${maskBluetoothAddress(address)} session=${record.session}"
            }
            result
        }
        if (admission != NativeAdmission.UNKNOWN && admission != record.metadata.admission &&
            record.producer.isBinderAlive) {
            BroadcastIdentity.send(context, NativePresentationContract.admission(address, record.session, admission))
        }
        return admission
    }

    private fun prepareDetails() {
        if (uiProcess || settings.modulePaused || !settings.headsetDetailNotification || detailResolutionStarted) return
        detailResolutionStarted = true
        thread(name = "HyperEars-notification") {
            NativeHostScan(context).use(::resolveDetails)
        }
    }

    private fun resolveDetails(scan: NativeHostScan) {
        val started = SystemClock.elapsedRealtime()
        val reused = scan.opened
        val hits = scan.cacheHits
        val result = runCatching { NativeDetailNotificationResolver.resolve(scan) }
        ModuleLog.debug(TAG) { "notification cacheHit=${scan.cacheHits > hits} reused=$reused opened=${scan.opened}" }
        handler.post {
            val installed = result.mapCatching { methods ->
                NativeDetailNotification(context, methods, ::openNotificationSettings).also {
                    configure(it, context.classLoader)
                    it.install()
                }
            }
            hostAvailability.record("detail-notification", installed, SystemClock.elapsedRealtime() - started)
            reportHostAvailability("notification")
            installed.onSuccess {
                details = it
                records.values.toList().forEach { record -> render(record, false) }
            }
        }
    }

    private fun openNotificationSettings(address: String, connection: String): Boolean {
        val record = records[address.uppercase(Locale.ROOT)] ?: return false
        if (record.metadata.connection.id != connection || record.metadata.admission != NativeAdmission.HYPEREARS ||
            !record.producer.isBinderAlive || !ModuleSettingsRuntime.current.headsetDetailNotification) return false
        return openHeadsetSettings(context, record.state)
    }

    private fun openHeadsetSettings(launchContext: Context, state: EarbudState): Boolean {
        val current = ModuleSettingsRuntime.current
        val address = state.address ?: return false
        if (current.modulePaused || !state.sessionActive) return false
        return HeadsetSettingsNavigator(launchContext).open(address, state, current.moreSettingsTarget).also { opened ->
            ModuleLog.debug(TAG, "settings address=${maskBluetoothAddress(address)} " +
                "target=${current.moreSettingsTarget} opened=$opened")
        }
    }

    @SuppressLint("MissingPermission")
    private fun render(record: Record, allowTransient: Boolean) {
        if (uiProcess || settings.modulePaused || !record.active) return
        val p = NativeHeadsetProjection.from(record.state, settings) ?: return
        if (record.metadata.replay || record.metadata.admission != NativeAdmission.HYPEREARS) {
            attemptPresentation(record)
        }
        if (checkNativeOwnership(record) != NativeAdmission.HYPEREARS) return
        if (record.metadata.admission != NativeAdmission.HYPEREARS) return
        val device = context.getSystemService(BluetoothManager::class.java)?.adapter?.getRemoteDevice(p.address) ?: return
        val mode = settings.headsetConnectionPresentation
        if ((mode == HeadsetConnectionPresentation.SMART || mode == HeadsetConnectionPresentation.SYSTEM_HINT) &&
            record.state.lifecycle.controlOwnership == ControlOwnership.MODULE && p.canShowConnectionHint
        ) hint?.prepare(p)
        if (settings.headsetDetailNotification) {
            runCatching { details?.update(p, device, record.metadata.connection.id) }
                .onFailure { ModuleLog.warn(TAG, "detail notification update failed", it) }
        }
        if (!allowTransient || record.metadata.replay ||
            settings.headsetConnectionPresentation == HeadsetConnectionPresentation.OFF) return
        attemptPresentation(record)
    }

    private fun attemptPresentation(record: Record) {
        val now = SystemClock.elapsedRealtime()
        var result: NativePresentationResult? = null
        gate.tryPresent(record.metadata, now, onDecision = { gateState ->
            if (!settings.diagnosticLogging) return@tryPresent
            val decision = result?.name ?: gateState
            val address = record.state.address ?: return@tryPresent
            val key = address.uppercase(Locale.ROOT)
            val value = record.metadata.connection.id to decision
            if (gateDecisions.put(key, value) != value) {
                ModuleLog.debug(TAG) {
                    "connection gate=$decision address=${maskBluetoothAddress(address)} " +
                        "ageMs=${now - record.metadata.connection.connectedAtElapsedMs} " +
                        "adapter=${record.state.adapter?.id} batterySource=${record.state.adapter?.batterySource}"
                }
            }
        }) {
            result = present(record, settings.headsetConnectionPresentation)
            result == NativePresentationResult.SUBMITTED && launch?.waitingFor != record.metadata.connection
        }
    }

    private fun preview(intent: Intent) {
        val mode = when (NativePresentationContract.kind(intent)) {
            "hint" -> HeadsetConnectionPresentation.SYSTEM_HINT
            "popup" -> HeadsetConnectionPresentation.BATTERY_POPUP
            else -> return
        }
        val result = runCatching {
            val record = records.values.lastOrNull { it.active }
                ?: return@runCatching NativePresentationResult.NO_DEVICE
            previewAdmissionResult(checkNativeOwnership(record, refresh = true), record.metadata.admission)
                ?: present(record, mode, manual = true)
        }.getOrElse {
            ModuleLog.warn(TAG, "preview failed", it)
            NativePresentationResult.FAILED
        }
        ModuleLog.debug(TAG, "preview kind=${NativePresentationContract.kind(intent)} result=$result")
        if (result == NativePresentationResult.OWNERSHIP_UNAVAILABLE ||
            result == NativePresentationResult.HOST_UNAVAILABLE) reportHostAvailability("preview-$result")
        NativePresentationContract.previewId(intent)?.let { id ->
            BroadcastIdentity.send(context, NativePresentationContract.previewResult(id, result))
        }
    }

    private fun present(
        record: Record,
        mode: HeadsetConnectionPresentation,
        manual: Boolean = false,
        preConnect: Boolean = false,
    ): NativePresentationResult {
        return runCatching { presentResolved(record, mode, manual, preConnect) }.getOrElse {
            ModuleLog.warn(TAG, "native presentation failed", it)
            NativePresentationResult.FAILED
        }
    }

    @SuppressLint("MissingPermission")
    private fun presentResolved(
        record: Record,
        mode: HeadsetConnectionPresentation,
        manual: Boolean,
        preConnect: Boolean,
    ): NativePresentationResult {
        if (settings.modulePaused || mode == HeadsetConnectionPresentation.OFF) return NativePresentationResult.PAUSED
        val p = NativeHeadsetProjection.from(record.state, settings) ?: return NativePresentationResult.NO_DEVICE
        if (p.hasBattery && !p.hasLiveBattery && !manual) return NativePresentationResult.NO_BATTERY
        val power = context.getSystemService(PowerManager::class.java)
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val user = context.getSystemService(UserManager::class.java)
        if (!user.isUserUnlocked || !user.isUserForeground || !power.isInteractive || keyguard.isKeyguardLocked) {
            ModuleLog.debug(TAG, "presentation skipped: unlocked=${user.isUserUnlocked} " +
                "foreground=${user.isUserForeground} interactive=${power.isInteractive} " +
                "locked=${keyguard.isKeyguardLocked}")
            return NativePresentationResult.SCREEN_UNAVAILABLE
        }
        val key = p.address.uppercase(Locale.ROOT)
        val current = launch
        if (current != null && current.address == key) {
            if (!current.confirmed) return NativePresentationResult.BUSY
            if (!preConnect) promoteWindow(current)
            return NativePresentationResult.SUBMITTED
        }
        if (Settings.Global.getInt(context.contentResolver, "miui_disable_fast_connect_bt_off", 1) != 0) {
            ModuleLog.debug(TAG, "presentation skipped: native FastConnect disabled")
            return NativePresentationResult.NATIVE_DISABLED
        }
        val device = context.getSystemService(BluetoothManager::class.java)?.adapter?.getRemoteDevice(p.address)
            ?: return NativePresentationResult.NO_DEVICE
        val physicallyConnected = BluetoothDevice::class.java.getMethod("isConnected").invoke(device) == true
        if (!preConnect && !physicallyConnected) return NativePresentationResult.NO_DEVICE
        val circulation = flow?.read(device) ?: return NativePresentationResult.HOST_UNAVAILABLE
        circulation.busyReason(manual, activeWindow != null)?.let { reason ->
            ModuleLog.debug(TAG) { "presentation busy reason=$reason manual=$manual" }
            return NativePresentationResult.BUSY
        }
        val onHomeOrCoverScreen = if (mode == HeadsetConnectionPresentation.SMART) {
            runCatching { scene?.isOnHomeOrCoverScreen(context) }
                .onFailure { ModuleLog.warn(TAG, "native scene query failed", it) }.getOrNull()
        } else null
        val target = resolveNativePresentationTarget(mode, onHomeOrCoverScreen) ?: run {
            ModuleLog.debug(TAG, "presentation skipped: native scene unavailable")
            return NativePresentationResult.HOST_UNAVAILABLE
        }
        ModuleLog.debug(TAG, "selected target=$target mode=$mode home=$onHomeOrCoverScreen preConnect=$preConnect")
        val selectedSetting = ModuleSettingsRuntime.current.headsetConnectionPresentation
        val registrations = ownershipStore
        return when (target) {
            NativePresentationTarget.ISLAND -> {
                // A provisional state cannot back a connected-island presenter.
                if (preConnect) return NativePresentationResult.NO_DEVICE
                hint?.show(p, device) {
                    val latest = records[key]
                    if (ModuleSettingsRuntime.current.modulePaused ||
                        (!manual && ModuleSettingsRuntime.current.headsetConnectionPresentation != selectedSetting) ||
                        !power.isInteractive || keyguard.isKeyguardLocked || !user.isUserForeground ||
                        !record.producer.isBinderAlive || latest == null ||
                        latest.producer != record.producer || latest.session != record.session ||
                        latest.metadata.connection != record.metadata.connection ||
                        latest.metadata.admission != NativeAdmission.HYPEREARS || !latest.state.sessionActive ||
                        registrations?.read(p.address) != NativeAdmission.HYPEREARS
                    ) null else NativeHeadsetProjection.from(latest.state, ModuleSettingsRuntime.current)
                } ?: NativePresentationResult.HOST_UNAVAILABLE
            }
            NativePresentationTarget.POPUP -> {
                if (!popupCompatible) {
                    ModuleLog.debug(TAG, "popup unavailable: host contract not ready")
                    return NativePresentationResult.HOST_UNAVAILABLE
                }
                if (windowKind == NativeWindowKind.LEGACY_XIAOMI && !legacyVerified) {
                    return NativePresentationResult.HOST_UNAVAILABLE
                }
                val id = UUID.randomUUID().toString()
                val pending = PopupLaunch(id, key, preConnect, mayRetry = !recoveringLaunch)
                if (!manual && !preConnect) pending.track(record.metadata.connection)
                launch = pending
                windowDeadline = Runnable { if (!pending.confirmed) finishLaunch(pending) }
                    .also { handler.postDelayed(it, NativeWindowRequest.LAUNCH_TIMEOUT_MS) }
                if (preConnect) {
                    preConnectCloseDeadline = Runnable {
                        if (launch === pending && pending.preConnect) releaseWindow()
                    }.also { handler.postDelayed(it, PRE_CONNECT_HANDOFF_MS) }
                }
                runCatching {
                    NativeWindowRequest.launch(
                        context,
                        NativeWindowRequest(
                            id = id,
                            state = record.state,
                            session = record.session,
                            metadata = record.metadata,
                            producer = record.producer,
                            kind = windowKind,
                            preConnect = preConnect,
                        ),
                        device,
                    )
                }.getOrElse {
                    releaseWindow()
                    ModuleLog.warn(TAG, "popup launch failed", it)
                    return NativePresentationResult.FAILED
                }
                if (!preConnect) {
                    BroadcastIdentity.send(context,
                        ModuleContract.control(StandardControlRequest.Refresh, p.address, record.session))
                }
                ModuleLog.debug(TAG, "popup submitted address=${maskBluetoothAddress(p.address)} preConnect=$preConnect")
                NativePresentationResult.SUBMITTED
            }
        }
    }

    private companion object {
        const val TAG = "NativePresentation"
        const val PRE_CONNECT_HANDOFF_MS = 6_500L
    }
}
