package dev.hyperears.bridge

import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import dev.hyperears.integration.NoiseMode
import dev.hyperears.presentation.HeadsetConnection
import dev.hyperears.presentation.NativeAdmission
import dev.hyperears.presentation.NativePresentationMetadata
import dev.hyperears.presentation.NativePresentationResult
import java.util.UUID

/** Transport metadata for the existing accepted state, never an alternative battery/control bus. */
internal object NativePresentationContract {
    const val ACTION_ADMISSION = "dev.hyperears.action.NATIVE_ADMISSION"
    const val ACTION_PREVIEW = "dev.hyperears.action.NATIVE_PREVIEW"
    const val ACTION_PREVIEW_RESULT = "dev.hyperears.action.NATIVE_PREVIEW_RESULT"
    const val ACTION_WINDOW = "dev.hyperears.action.NATIVE_WINDOW"
    const val ACTION_EXTERNAL_PRESENT = "dev.hyperears.action.NATIVE_EXTERNAL_PRESENT"
    const val ACTION_POPUP_NOISE_CONTROL = "dev.hyperears.action.NATIVE_POPUP_NOISE_CONTROL"
    const val ACTION_FAST_ACL_CONNECTED = "dev.hyperears.action.NATIVE_FAST_ACL_CONNECTED"
    const val ACTION_FAST_ACL_DISCONNECTED = "dev.hyperears.action.NATIVE_FAST_ACL_DISCONNECTED"
    const val ACTION_CASE_LID_OPENED = "dev.hyperears.action.NATIVE_CASE_LID_OPENED"
    const val EXTRA_WINDOW = "dev.hyperears.native_window"
    private const val CONNECTION = "native_connection"
    private const val CONNECTED_AT = "native_connected_at"
    private const val ADMISSION = "native_admission"
    private const val REPLAY = "native_replay"
    private const val PRODUCER = "native_producer"
    private const val ADDRESS = "native_address"
    private const val SESSION = "native_session"
    private const val KIND = "native_kind"
    private const val PREVIEW_ID = "native_preview_id"
    private const val PREVIEW_RESULT = "native_preview_result"
    private const val PRE_CONNECT = "native_pre_connect"
    private const val NOISE_MODE = "native_noise_mode"

    fun attach(intent: Intent, metadata: NativePresentationMetadata, producer: IBinder): Intent =
        intent.putExtra(CONNECTION, metadata.connection.id)
            .putExtra(CONNECTED_AT, metadata.connection.connectedAtElapsedMs)
            .putExtra(ADMISSION, metadata.admission.name)
            .putExtra(REPLAY, metadata.replay)
            .putExtras(Bundle().apply { putBinder(PRODUCER, producer) })

    fun metadata(intent: Intent): NativePresentationMetadata? {
        val id = intent.getStringExtra(CONNECTION)?.takeIf { it.length in 1..80 } ?: return null
        if (!intent.hasExtra(CONNECTED_AT)) return null
        val admission = intent.getStringExtra(ADMISSION)
            ?.let { runCatching { NativeAdmission.valueOf(it) }.getOrNull() } ?: return null
        return NativePresentationMetadata(
            HeadsetConnection(id, intent.getLongExtra(CONNECTED_AT, -1)),
            admission,
            intent.getBooleanExtra(REPLAY, false),
        )
    }

    fun producer(intent: Intent): IBinder? = intent.extras?.getBinder(PRODUCER)

    data class AdmissionReport(val address: String, val session: String, val admission: NativeAdmission)

    fun admission(address: String, token: String, admission: NativeAdmission): Intent = Intent(ACTION_ADMISSION)
        .setPackage(ModuleContract.BLUETOOTH_PACKAGE)
        .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        .putExtra(ADDRESS, address).putExtra(SESSION, token)
        .putExtra(ADMISSION, admission.name)

    fun readAdmission(intent: Intent): AdmissionReport? {
        val address = intent.getStringExtra(ADDRESS)?.takeIf(String::isNotBlank) ?: return null
        val session = intent.getStringExtra(SESSION)?.takeIf(String::isNotBlank) ?: return null
        val admission = intent.getStringExtra(ADMISSION)
            ?.let { runCatching { NativeAdmission.valueOf(it) }.getOrNull() }
            ?.takeIf { it != NativeAdmission.UNKNOWN } ?: return null
        return AdmissionReport(address, session, admission)
    }

    fun preview(kind: String, id: String): Intent = Intent(ACTION_PREVIEW)
        .setPackage(ModuleContract.NATIVE_HEADSET_PACKAGE).putExtra(KIND, kind).putExtra(PREVIEW_ID, id)

    fun previewId(intent: Intent): String? = intent.getStringExtra(PREVIEW_ID)
        ?.takeIf { runCatching { UUID.fromString(it) }.isSuccess }

    fun previewResult(id: String, result: NativePresentationResult): Intent = Intent(ACTION_PREVIEW_RESULT)
        .setPackage(ModuleContract.MODULE_PACKAGE).putExtra(PREVIEW_ID, id).putExtra(PREVIEW_RESULT, result.name)

    fun previewResult(intent: Intent): NativePresentationResult? = intent.getStringExtra(PREVIEW_RESULT)
        ?.let { runCatching { NativePresentationResult.valueOf(it) }.getOrNull() }

    fun kind(intent: Intent): String? = intent.getStringExtra(KIND)

    data class ExternalPresentRequest(
        val state: dev.hyperears.integration.EarbudState,
        val sessionToken: String,
        val metadata: NativePresentationMetadata,
        val producer: IBinder,
        val mode: ExternalPresentMode,
        val preConnect: Boolean,
    )

    fun externalPresent(
        state: dev.hyperears.integration.EarbudState,
        sessionToken: String,
        metadata: NativePresentationMetadata,
        producer: IBinder,
        mode: ExternalPresentMode,
        preConnect: Boolean = false,
    ): Intent = attach(
        ModuleContract.stateChanged(state, sessionToken, ModuleContract.NATIVE_HEADSET_PACKAGE)
            .setAction(ACTION_EXTERNAL_PRESENT)
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            .putExtra(KIND, mode.name)
            .putExtra(PRE_CONNECT, preConnect),
        metadata,
        producer,
    )

    fun readExternalPresent(intent: Intent): ExternalPresentRequest? {
        if (intent.action != ACTION_EXTERNAL_PRESENT) return null
        val producer = producer(intent) ?: return null
        val metadata = metadata(intent) ?: return null
        val state = with(ModuleContract) { intent.readStatePayload() } ?: return null
        val token = with(ModuleContract) { intent.readSessionToken() } ?: return null
        val mode = intent.getStringExtra(KIND)
            ?.let { runCatching { ExternalPresentMode.valueOf(it) }.getOrNull() }
            ?.takeIf { it != ExternalPresentMode.NONE } ?: return null
        return ExternalPresentRequest(
            state = state,
            sessionToken = token,
            metadata = metadata,
            producer = producer,
            mode = mode,
            preConnect = intent.getBooleanExtra(PRE_CONNECT, false),
        )
    }

    data class PopupNoiseControl(val address: String, val mode: NoiseMode, val sessionToken: String?)

    fun popupNoiseControl(address: String, mode: NoiseMode, sessionToken: String?): Intent =
        Intent(ACTION_POPUP_NOISE_CONTROL)
            .setPackage(ModuleContract.BLUETOOTH_PACKAGE)
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            .putExtra(ADDRESS, address)
            .putExtra(NOISE_MODE, mode.name)
            .putExtra(PRE_CONNECT, sessionToken == null)
            .putExtra(SESSION, sessionToken)

    fun readPopupNoiseControl(intent: Intent): PopupNoiseControl? {
        if (intent.action != ACTION_POPUP_NOISE_CONTROL) return null
        val address = intent.getStringExtra(ADDRESS)?.takeIf(String::isNotBlank) ?: return null
        val mode = intent.getStringExtra(NOISE_MODE)
            ?.let { runCatching { NoiseMode.valueOf(it) }.getOrNull() } ?: return null
        val token = if (intent.getBooleanExtra(PRE_CONNECT, false)) null else
            intent.getStringExtra(SESSION)?.takeIf(String::isNotBlank) ?: return null
        return PopupNoiseControl(address, mode, token)
    }

    fun fastAclConnected(device: BluetoothDevice): Intent =
        Intent(ACTION_FAST_ACL_CONNECTED)
            .setPackage(ModuleContract.NATIVE_HEADSET_PACKAGE)
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            .putExtra(BluetoothDevice.EXTRA_DEVICE, device)

    fun fastAclDisconnected(device: BluetoothDevice): Intent =
        Intent(ACTION_FAST_ACL_DISCONNECTED)
            .setPackage(ModuleContract.NATIVE_HEADSET_PACKAGE)
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            .putExtra(BluetoothDevice.EXTRA_DEVICE, device)

    fun readFastAclDevice(intent: Intent): BluetoothDevice? {
        if (intent.action != ACTION_FAST_ACL_CONNECTED &&
            intent.action != ACTION_FAST_ACL_DISCONNECTED
        ) {
            return null
        }
        return intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
    }

    data class CaseLidOpenPresent(
        val state: dev.hyperears.integration.EarbudState,
        val sessionToken: String,
        val metadata: NativePresentationMetadata,
        val producer: IBinder,
    )

    fun caseLidOpened(
        state: dev.hyperears.integration.EarbudState,
        sessionToken: String,
        metadata: NativePresentationMetadata,
        producer: IBinder,
    ): Intent = attach(
        ModuleContract.stateChanged(state, sessionToken, ModuleContract.NATIVE_HEADSET_PACKAGE)
            .setAction(ACTION_CASE_LID_OPENED)
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
        metadata,
        producer,
    )

    fun readCaseLidOpened(intent: Intent): CaseLidOpenPresent? {
        if (intent.action != ACTION_CASE_LID_OPENED) return null
        val producer = producer(intent) ?: return null
        val metadata = metadata(intent) ?: return null
        val state = with(ModuleContract) { intent.readStatePayload() } ?: return null
        val token = with(ModuleContract) { intent.readSessionToken() } ?: return null
        return CaseLidOpenPresent(
            state = state,
            sessionToken = token,
            metadata = metadata,
            producer = producer,
        )
    }
}
