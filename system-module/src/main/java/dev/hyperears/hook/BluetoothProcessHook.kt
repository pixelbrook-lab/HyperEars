package dev.hyperears.hook

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import dev.hyperears.bridge.BroadcastIdentity
import dev.hyperears.bridge.ModuleRuntimeGate
import dev.hyperears.bridge.NativePresentationContract
import dev.hyperears.integration.PlatformReservedHeadsetPolicy
import dev.hyperears.runtime.EarbudSessionService
import dev.hyperears.runtime.toEarbudIdentity
import dev.hyperears.settings.ModuleSettingsRuntime

internal class BluetoothProcessHook : HookContext() {
    @Volatile
    private var adapterServiceContext: Context? = null

    override fun install() {
        runCatching {
            hookAfter(
                findMethod(
                    "com.android.bluetooth.btservice.AdapterService",
                    "onCreate",
                ),
            ) {
                val ctx = (instance as? Context)?.let { it.applicationContext ?: it }
                adapterServiceContext = ctx
                EarbudSessionService.onCreate(ctx)
            }
        }.onFailure {
            ModuleLog.warn("Bluetooth", "AdapterService.onCreate hook unavailable", it)
        }

        runCatching {
            hookBefore(
                findMethod(
                    "com.android.bluetooth.btservice.AdapterService",
                    "onDestroy",
                ),
            ) {
                adapterServiceContext = null
                EarbudSessionService.onDestroy()
            }
        }.onFailure {
            ModuleLog.warn("Bluetooth", "AdapterService.onDestroy hook unavailable", it)
        }

        runCatching {
            hookAfter(
                findMethod(
                    "com.android.bluetooth.btservice.RemoteDevices",
                    "aclStateChangeCallback",
                    Int::class.javaPrimitiveType!!,
                    ByteArray::class.java,
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                ),
            ) {
                val status = args.getOrNull(0) as? Int ?: return@hookAfter
                if (status != BT_STATUS_SUCCESS) return@hookAfter
                val addressBytes = args.getOrNull(1) as? ByteArray ?: return@hookAfter
                if (addressBytes.size != 6) return@hookAfter
                val newState = args.getOrNull(2) as? Int ?: return@hookAfter
                val transportType = args.getOrNull(3) as? Int ?: return@hookAfter
                if (transportType != BluetoothDevice.TRANSPORT_BREDR ||
                    newState != BT_ACL_STATE_CONNECTED && newState != BT_ACL_STATE_DISCONNECTED) return@hookAfter
                handleLowLevelAclCallback(instance, addressBytes, connected = newState == BT_ACL_STATE_CONNECTED)
            }
        }.onFailure {
            ModuleLog.warn("Bluetooth", "RemoteDevices.aclStateChangeCallback hook unavailable", it)
        }

        runCatching {
            hookAfter(
                findClass("com.android.bluetooth.a2dp.A2dpService").instanceMethod(
                    "handleConnectionStateChanged", Void.TYPE, BluetoothDevice::class.java, Integer.TYPE, Integer.TYPE,
                ),
            ) {
                val device = args.getOrNull(0) as? BluetoothDevice ?: return@hookAfter
                val previousState = args.getOrNull(1) as? Int ?: return@hookAfter
                val currentState = args.getOrNull(2) as? Int ?: return@hookAfter
                if (previousState == currentState) return@hookAfter

                val dispatch = Runnable {
                    handleA2dpState(device, currentState)
                }
                val handler = runCatching { getObjectField(instance, "mHandler") as? Handler }
                    .getOrNull()
                if (handler != null) handler.post(dispatch) else dispatch.run()
            }
        }.onFailure {
            ModuleLog.warn("Bluetooth", "A2dpService state hook unavailable", it)
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleA2dpState(
        device: BluetoothDevice,
        state: Int,
    ) {
        if (state == BluetoothProfile.STATE_DISCONNECTING ||
            state == BluetoothProfile.STATE_DISCONNECTED
        ) {
            EarbudSessionService.unregisterDevice(device)
            return
        }
        if (state != BluetoothProfile.STATE_CONNECTED) return
        runCatching { device.address }.getOrNull()?.let(EarbudSessionService::onPhysicalConnected)
        if (ModuleRuntimeGate.paused) return

        val identity = device.toEarbudIdentity()
        val address = runCatching { device.address }.getOrNull()
        if (PlatformReservedHeadsetPolicy.reserves(identity)) {
            ModuleLog.debug(
                "Bluetooth",
                "platform-reserved address=${maskBluetoothAddress(address)}",
            )
            return
        }
        val registered = EarbudSessionService.registerDevice(device, identity)
        ModuleLog.debug(
            "Bluetooth",
            "A2DP state=$state registered=$registered " +
                "forced=${address?.let { ModuleSettingsRuntime.current.forcedAdapterIds[it] }} " +
                "address=${maskBluetoothAddress(address)}",
        )
    }

    @SuppressLint("MissingPermission")
    private fun handleLowLevelAclCallback(
        remoteDevicesInstance: Any?,
        addressBytes: ByteArray,
        connected: Boolean,
    ) {
        val ctx = adapterServiceContext ?: runCatching {
            getObjectField(remoteDevicesInstance ?: return@runCatching null, "mAdapterService") as? Context
        }.getOrNull()?.let { it.applicationContext ?: it } ?: return

        val device = runCatching {
            remoteDevicesInstance?.javaClass
                ?.getMethod("getDevice", ByteArray::class.java)
                ?.invoke(remoteDevicesInstance, addressBytes) as? BluetoothDevice
        }.getOrNull() ?: runCatching {
            val formatted = "%02X:%02X:%02X:%02X:%02X:%02X".format(
                addressBytes[0].toInt() and 0xFF,
                addressBytes[1].toInt() and 0xFF,
                addressBytes[2].toInt() and 0xFF,
                addressBytes[3].toInt() and 0xFF,
                addressBytes[4].toInt() and 0xFF,
                addressBytes[5].toInt() and 0xFF,
            )
            ctx.getSystemService(BluetoothManager::class.java)?.adapter?.getRemoteDevice(formatted)
        }.getOrNull() ?: return

        val address = runCatching { device.address }.getOrNull() ?: return
        if (!connected) {
            EarbudSessionService.onClassicDisconnected(address)
            runCatching {
                BroadcastIdentity.send(ctx, NativePresentationContract.fastAclDisconnected(device))
            }
            return
        }
        if (ModuleRuntimeGate.paused) return
        val bonded = runCatching { device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)
        if (!bonded) return
        val identity = runCatching { device.toEarbudIdentity() }.getOrNull() ?: return
        if (!identity.standardHeadset || PlatformReservedHeadsetPolicy.reserves(identity)) return

        // A provisional ACL link can vanish without ever connecting A2DP. Keep the
        // physical presentation epoch tied to the confirmed audio profile callback.
        runCatching {
            BroadcastIdentity.send(ctx, NativePresentationContract.fastAclConnected(device))
            ModuleLog.debug(
                "Bluetooth",
                "BR/EDR ACL popup requested address=${maskBluetoothAddress(address)}",
            )
        }.onFailure {
            ModuleLog.warn("Bluetooth", "fast ACL connected dispatch failed", it)
        }
    }

    private companion object {
        const val BT_STATUS_SUCCESS = 0
        const val BT_ACL_STATE_CONNECTED = 0
        const val BT_ACL_STATE_DISCONNECTED = 1
    }
}
