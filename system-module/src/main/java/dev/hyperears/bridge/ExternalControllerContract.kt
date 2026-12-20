package dev.hyperears.bridge

import android.content.Context
import android.content.Intent
import dev.hyperears.integration.AdapterResolution
import dev.hyperears.integration.AdapterSnapshot
import dev.hyperears.integration.BatteryFeatureState
import dev.hyperears.integration.BatteryReading
import dev.hyperears.integration.BatterySource
import dev.hyperears.integration.ControlAppSpec
import dev.hyperears.integration.DeviceLifecycle
import dev.hyperears.integration.EarbudBattery
import dev.hyperears.integration.EarbudCapabilities
import dev.hyperears.integration.EarbudState
import dev.hyperears.integration.HeadsetArtwork
import dev.hyperears.integration.HeadsetFormFactor
import dev.hyperears.integration.NoiseMode
import dev.hyperears.integration.NoiseModeFeatureState
import dev.hyperears.integration.StandardEarbudAdapter
import dev.hyperears.integration.SystemProfileState
import dev.hyperears.integration.withFeature
import dev.hyperears.integration.withNoiseMode
import java.util.Locale

enum class ExternalPresentMode {
    NONE,
    AUTO,
    POPUP,
    ISLAND,
    ;

    companion object {
        fun parse(raw: String?): ExternalPresentMode = when (raw?.trim()?.uppercase(Locale.ROOT)) {
            "AUTO", "SMART" -> AUTO
            "POPUP", "BATTERY_POPUP", "CARD" -> POPUP
            "ISLAND", "SYSTEM_HINT", "SUPER_ISLAND" -> ISLAND
            else -> NONE
        }
    }
}

data class ExternalBatteryField(
    val specified: Boolean = false,
    val percent: Int? = null,
    val charging: Boolean? = null,
)

data class ExternalControllerUpdate(
    val address: String,
    val controllerPackage: String?,
    val controllerName: String?,
    val deviceName: String? = null,
    val formFactor: HeadsetFormFactor? = null,
    val left: ExternalBatteryField = ExternalBatteryField(),
    val right: ExternalBatteryField = ExternalBatteryField(),
    val chargingCase: ExternalBatteryField = ExternalBatteryField(),
    val overall: ExternalBatteryField = ExternalBatteryField(),
    val noiseModeSpecified: Boolean = false,
    val noiseMode: NoiseMode? = null,
    val supportedNoiseModes: Set<NoiseMode>? = null,
    val present: ExternalPresentMode = ExternalPresentMode.NONE,
)

data class ExternalControllerOverride(
    val address: String,
    val controllerApp: ControlAppSpec? = null,
    val deviceName: String? = null,
    val formFactor: HeadsetFormFactor? = null,
    val left: BatteryReading? = null,
    val right: BatteryReading? = null,
    val chargingCase: BatteryReading? = null,
    val overall: BatteryReading? = null,
    val noiseMode: NoiseMode? = null,
    val supportedNoiseModes: Set<NoiseMode>? = null,
) {
    fun belongsTo(sender: String): Boolean = controllerApp?.packageName == sender

    val hasComponentBattery: Boolean
        get() = left?.available == true || right?.available == true || chargingCase?.available == true

    val hasOverallBattery: Boolean
        get() = !hasComponentBattery && overall?.available == true

    fun merge(update: ExternalControllerUpdate, resolvedController: ControlAppSpec?): ExternalControllerOverride {
        fun mergeReading(previous: BatteryReading?, field: ExternalBatteryField): BatteryReading? {
            if (!field.specified && field.charging == null) return previous
            if (field.specified && field.percent == null) return null
            val nextPercent = if (field.specified) field.percent else previous?.percent
            if (nextPercent == null) return null
            val nextCharging = field.charging ?: previous?.charging ?: false
            return BatteryReading(nextPercent, nextCharging)
        }

        val nextLeft = mergeReading(left, update.left)
        val nextRight = mergeReading(right, update.right)
        val nextCase = mergeReading(chargingCase, update.chargingCase)
        val nextOverall = mergeReading(overall, update.overall)
        val nextSupported = update.supportedNoiseModes ?: supportedNoiseModes
        val nextMode = (if (update.noiseModeSpecified) update.noiseMode else noiseMode)
            ?.takeIf { nextSupported == null || it in nextSupported }
        return ExternalControllerOverride(
            address = address,
            controllerApp = resolvedController ?: controllerApp,
            deviceName = update.deviceName?.takeIf(String::isNotBlank) ?: deviceName,
            formFactor = update.formFactor ?: formFactor,
            left = nextLeft,
            right = nextRight,
            chargingCase = nextCase,
            overall = nextOverall,
            noiseMode = nextMode,
            supportedNoiseModes = nextSupported,
        )
    }

    fun applyTo(base: EarbudState, fallbackDeviceName: String? = null): EarbudState {
        val resolvedForm = formFactor ?: base.adapter?.formFactor ?: HeadsetFormFactor.TWS
        val baseAdapter = base.adapter ?: StandardEarbudAdapter().snapshot().copy(
            formFactor = resolvedForm,
            artwork = HeadsetArtwork.defaultFor(resolvedForm),
        )
        val resolvedBatterySource = when {
            hasComponentBattery -> BatterySource.PRIVATE_PROTOCOL
            hasOverallBattery -> BatterySource.SYSTEM_AGGREGATE
            else -> baseAdapter.batterySource
        }
        // A single reported mode is telemetry. Only an explicit mode list grants controls.
        val mergedModes = supportedNoiseModes ?: baseAdapter.supportedNoiseModes
        val mergedApps = buildList {
            controllerApp?.let(::add)
            addAll(baseAdapter.controlApps)
        }.distinctBy(ControlAppSpec::packageName)

        val hasAnyBattery = hasComponentBattery || hasOverallBattery || baseAdapter.capabilities.battery
        val capabilities = baseAdapter.capabilities.copy(
            battery = hasAnyBattery,
            audioHandoff = true,
            noiseControl = mergedModes.isNotEmpty(),
            windNoiseControl = NoiseMode.WIND in mergedModes,
        )
        val updatedAdapter: AdapterSnapshot = baseAdapter.copy(
            displayName = if (baseAdapter.resolution == AdapterResolution.STANDARD && controllerApp != null) {
                "${deviceName ?: fallbackDeviceName ?: base.deviceName ?: baseAdapter.displayName} (${controllerApp.displayName})"
            } else {
                baseAdapter.displayName
            },
            batterySource = resolvedBatterySource,
            formFactor = resolvedForm,
            capabilities = capabilities,
            supportedNoiseModes = mergedModes,
            controlApps = mergedApps,
            artwork = if (formFactor != null && formFactor != baseAdapter.formFactor) {
                HeadsetArtwork.defaultFor(resolvedForm)
            } else {
                baseAdapter.artwork
            },
        )

        var projected = base.copy(
            adapter = updatedAdapter,
            deviceName = deviceName ?: base.deviceName ?: fallbackDeviceName ?: updatedAdapter.displayName,
            address = address,
            lifecycle = if (base.sessionActive) {
                base.lifecycle
            } else {
                DeviceLifecycle(systemProfile = SystemProfileState.CONNECTED)
            },
        )
        if (hasComponentBattery) {
            val unknown = BatteryReading(null, false)
            val current = base.battery
            projected = projected.withFeature(
                BatteryFeatureState(
                    EarbudBattery(
                        left = left ?: current.left.takeIf { it.available } ?: unknown,
                        right = right ?: current.right.takeIf { it.available } ?: unknown,
                        case = chargingCase ?: current.case.takeIf { it.available } ?: unknown,
                        overall = unknown,
                    ),
                ),
            )
        } else if (hasOverallBattery) {
            val agg = requireNotNull(overall)
            projected = projected.withFeature(
                BatteryFeatureState(EarbudBattery.fromAggregate(agg.percent, agg.charging)),
            )
        }
        if (noiseMode != null) {
            projected = projected.withFeature(NoiseModeFeatureState(noiseMode))
        } else if (supportedNoiseModes != null && supportedNoiseModes.isEmpty()) {
            projected = projected.withNoiseMode(null)
        }
        return projected
    }
}

/**
 * Public local IPC contract allowing third-party headset controllers to publish battery/ANC state
 * into HyperEars and invoke HyperOS native popups, Super Island hints, and MiLink control cards.
 */
object ExternalControllerContract {
    const val ACTION_UPDATE = "dev.hyperears.action.EXTERNAL_CONTROLLER_UPDATE"
    const val ACTION_CLEAR = "dev.hyperears.action.EXTERNAL_CONTROLLER_CLEAR"
    const val ACTION_COMMAND = "dev.hyperears.action.EXTERNAL_CONTROLLER_COMMAND"

    const val COMMAND_SET_NOISE_MODE = "SET_NOISE_MODE"
    const val COMMAND_REFRESH = "REFRESH"
    const val COMMAND_CUSTOM_CONTROL = "CUSTOM_CONTROL"

    private const val EXTRA_ADDRESS = "address"
    private const val EXTRA_CONTROL_PAYLOAD = "control_payload"
    private const val EXTRA_CONTROLLER_NAME = "controller_name"
    private const val EXTRA_VERIFIED_SENDER = "dev.hyperears.verified_sender"
    private const val EXTRA_DEVICE_NAME = "device_name"
    private const val EXTRA_FORM_FACTOR = "form_factor"
    private const val EXTRA_LEFT_BATTERY = "left_battery"
    private const val EXTRA_RIGHT_BATTERY = "right_battery"
    private const val EXTRA_CASE_BATTERY = "case_battery"
    private const val EXTRA_OVERALL_BATTERY = "overall_battery"
    private const val EXTRA_LEFT_CHARGING = "left_charging"
    private const val EXTRA_RIGHT_CHARGING = "right_charging"
    private const val EXTRA_CASE_CHARGING = "case_charging"
    private const val EXTRA_OVERALL_CHARGING = "overall_charging"
    private const val EXTRA_NOISE_MODE = "noise_mode"
    private const val EXTRA_SUPPORTED_NOISE_MODES = "supported_noise_modes"
    private const val EXTRA_PRESENT = "present"
    private const val EXTRA_COMMAND = "command"

    private val BLUETOOTH_ADDRESS_REGEX = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")
    private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")

    fun normalizeBluetoothAddress(raw: String?): String? {
        val cleaned = raw?.trim()?.replace('-', ':')?.uppercase(Locale.ROOT) ?: return null
        return cleaned.takeIf(BLUETOOTH_ADDRESS_REGEX::matches)
    }

    internal fun sanitizePackageName(raw: String?): String? =
        raw?.trim()?.takeIf { it.length in 3..128 && PACKAGE_NAME_REGEX.matches(it) }

    /** Use only Android's verified sender. An extra is meaningful solely on our own relay hop. */
    internal fun controllerIdentity(verifiedSender: String?, relaySource: String?): String? {
        val sender = sanitizePackageName(verifiedSender) ?: return null
        return if (sender == ModuleContract.MODULE_PACKAGE) {
            sanitizePackageName(relaySource)?.takeUnless { it == ModuleContract.MODULE_PACKAGE }
        } else sender
    }

    internal fun controllerIdentity(intent: Intent, verifiedSender: String?): String? =
        controllerIdentity(verifiedSender, if (verifiedSender == ModuleContract.MODULE_PACKAGE) {
            intent.getStringExtra(EXTRA_VERIFIED_SENDER)
        } else null)

    private val relayKeys = listOf(
        EXTRA_ADDRESS, EXTRA_CONTROLLER_NAME, EXTRA_DEVICE_NAME, EXTRA_FORM_FACTOR,
        EXTRA_LEFT_BATTERY, EXTRA_RIGHT_BATTERY, EXTRA_CASE_BATTERY, EXTRA_OVERALL_BATTERY,
        EXTRA_LEFT_CHARGING, EXTRA_RIGHT_CHARGING, EXTRA_CASE_CHARGING, EXTRA_OVERALL_CHARGING,
        EXTRA_NOISE_MODE, EXTRA_SUPPORTED_NOISE_MODES, EXTRA_PRESENT,
    )

    @Suppress("DEPRECATION")
    fun relayToBluetooth(intent: Intent, verifiedSenderPackage: String): Intent =
        Intent(intent.action)
            .setPackage(ModuleContract.BLUETOOTH_PACKAGE)
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            .putExtra(EXTRA_VERIFIED_SENDER, verifiedSenderPackage)
            .apply {
                for (key in relayKeys) {
                    when (val value = intent.extras?.get(key)) {
                        is String -> putExtra(key, value)
                        is Boolean -> putExtra(key, value)
                        is Number -> putExtra(key, value.toInt())
                        is Array<*> -> if (key == EXTRA_SUPPORTED_NOISE_MODES) {
                            putExtra(key, value.filterIsInstance<String>().toTypedArray())
                        }
                    }
                }
            }

    fun readClearAddress(intent: Intent): String? {
        if (intent.action != ACTION_CLEAR) return null
        return normalizeBluetoothAddress(intent.getStringExtra(EXTRA_ADDRESS))
    }

    fun readUpdate(intent: Intent, authenticatedSender: String): ExternalControllerUpdate? {
        if (intent.action != ACTION_UPDATE) return null
        val address = normalizeBluetoothAddress(intent.getStringExtra(EXTRA_ADDRESS)) ?: return null
        val effectivePkg = sanitizePackageName(authenticatedSender) ?: return null
        val controllerName = intent.getStringExtra(EXTRA_CONTROLLER_NAME)
            ?.trim()
            ?.takeIf { it.length in 1..64 }
        val deviceName = intent.getStringExtra(EXTRA_DEVICE_NAME)
            ?.trim()
            ?.takeIf { it.length in 1..80 }
        val formFactor = when (intent.getStringExtra(EXTRA_FORM_FACTOR)?.trim()?.uppercase(Locale.ROOT)) {
            "TWS", "EARBUDS" -> HeadsetFormFactor.TWS
            "HEADPHONES", "HEADSET", "OVER_EAR" -> HeadsetFormFactor.HEADPHONES
            else -> null
        }

        val noiseSpecified = intent.hasExtra(EXTRA_NOISE_MODE)
        val parsedNoise = if (noiseSpecified) parseNoiseMode(intent.getStringExtra(EXTRA_NOISE_MODE)) else null
        if (noiseSpecified && parsedNoise == null) return null
        val supportedModes = parseSupportedNoiseModes(intent)
        if (intent.hasExtra(EXTRA_SUPPORTED_NOISE_MODES) && supportedModes == null) return null
        if (supportedModes != null && parsedNoise != null && parsedNoise !in supportedModes) return null

        return ExternalControllerUpdate(
            address = address,
            controllerPackage = effectivePkg,
            controllerName = controllerName,
            deviceName = deviceName,
            formFactor = formFactor,
            left = readBatteryField(intent, EXTRA_LEFT_BATTERY, EXTRA_LEFT_CHARGING),
            right = readBatteryField(intent, EXTRA_RIGHT_BATTERY, EXTRA_RIGHT_CHARGING),
            chargingCase = readBatteryField(intent, EXTRA_CASE_BATTERY, EXTRA_CASE_CHARGING),
            overall = readBatteryField(intent, EXTRA_OVERALL_BATTERY, EXTRA_OVERALL_CHARGING),
            noiseModeSpecified = noiseSpecified,
            noiseMode = parsedNoise,
            supportedNoiseModes = supportedModes,
            present = ExternalPresentMode.parse(intent.getStringExtra(EXTRA_PRESENT)),
        )
    }

    fun resolveControllerSpec(context: Context, pkg: String?, explicitName: String?): ControlAppSpec? {
        val cleanName = explicitName?.trim()?.takeIf(String::isNotBlank)
        val cleanPkg = sanitizePackageName(pkg)
        if (cleanPkg == null) return null
        val label = cleanName ?: runCatching {
            val info = context.packageManager.getApplicationInfo(cleanPkg, 0)
            context.packageManager.getApplicationLabel(info).toString().trim()
        }.getOrNull()?.takeIf(String::isNotBlank) ?: cleanPkg.substringAfterLast('.')
        return ControlAppSpec(cleanPkg, label)
    }

    fun commandSetNoiseMode(targetPackage: String, address: String, mode: NoiseMode): Intent =
        Intent(ACTION_COMMAND)
            .setPackage(targetPackage)
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            .putExtra(EXTRA_ADDRESS, address)
            .putExtra(EXTRA_COMMAND, COMMAND_SET_NOISE_MODE)
            .putExtra(EXTRA_NOISE_MODE, mode.name)

    fun commandRefresh(targetPackage: String, address: String): Intent =
        Intent(ACTION_COMMAND)
            .setPackage(targetPackage)
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            .putExtra(EXTRA_ADDRESS, address)
            .putExtra(EXTRA_COMMAND, COMMAND_REFRESH)

    fun commandCustomControl(
        targetPackage: String,
        address: String,
        request: dev.hyperears.integration.ControlRequest,
    ): Intent = Intent(ACTION_COMMAND)
        .setPackage(targetPackage)
        .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        .putExtra(EXTRA_ADDRESS, address)
        .putExtra(EXTRA_COMMAND, COMMAND_CUSTOM_CONTROL)
        .putExtra(EXTRA_CONTROL_PAYLOAD, dev.hyperears.integration.ControlRequestTransport.encode(request))

    internal fun parseNoiseMode(raw: String?): NoiseMode? = when (raw?.trim()?.uppercase(Locale.ROOT)) {
        "ANC", "NOISE_CANCELLATION", "ON" -> NoiseMode.ANC
        "OFF", "NORMAL", "NONE" -> NoiseMode.OFF
        "TRANSPARENCY", "TRANSPARENT", "AMBIENT", "AWARENESS" -> NoiseMode.TRANSPARENCY
        "WIND", "ANTI_WIND", "WIND_NOISE" -> NoiseMode.WIND
        else -> null
    }

    private fun parseSupportedNoiseModes(intent: Intent): Set<NoiseMode>? {
        if (!intent.hasExtra(EXTRA_SUPPORTED_NOISE_MODES)) return null
        @Suppress("DEPRECATION")
        val rawValue = intent.extras?.get(EXTRA_SUPPORTED_NOISE_MODES) ?: return null
        val tokens: List<String> = when (rawValue) {
            is Array<*> -> rawValue.mapNotNull { it as? String }
            is String -> rawValue.split(',', ';', '|', ' ')
            else -> return null
        }
        if (tokens.size == 1 && tokens.first().trim().equals("NONE", ignoreCase = true)) {
            return emptySet()
        }
        val nonBlank = tokens.filter { it.isNotBlank() }
        if (nonBlank.isEmpty()) return null
        return nonBlank.map { parseNoiseMode(it) ?: return null }.toSet()
    }

    private fun readBatteryField(intent: Intent, percentKey: String, chargingKey: String): ExternalBatteryField {
        val hasPercent = intent.hasExtra(percentKey)
        val rawPercent: Int? = if (!hasPercent) {
            null
        } else {
            @Suppress("DEPRECATION")
            when (val value = intent.extras?.get(percentKey)) {
                is Number -> value.toInt()
                is String -> value.trim().removeSuffix("%").toIntOrNull()
                else -> null
            }
        }
        val validPercent = rawPercent?.takeIf { it in 0..100 }
        val charging: Boolean? = if (!intent.hasExtra(chargingKey)) {
            null
        } else {
            @Suppress("DEPRECATION")
            when (val value = intent.extras?.get(chargingKey)) {
                is Boolean -> value
                is Number -> value.toInt() != 0
                is String -> when (value.trim().lowercase(Locale.ROOT)) {
                    "true", "1", "yes", "charging" -> true
                    "false", "0", "no" -> false
                    else -> null
                }
                else -> null
            }
        }
        return ExternalBatteryField(
            specified = hasPercent,
            percent = validPercent,
            charging = charging,
        )
    }
}
