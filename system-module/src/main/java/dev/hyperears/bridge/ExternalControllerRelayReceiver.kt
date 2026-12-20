package dev.hyperears.bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.hyperears.settings.ModuleSettingsStore

/** Optional app hop for controllers sharing their identity and holding BLUETOOTH_CONNECT. */
class ExternalControllerRelayReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != ExternalControllerContract.ACTION_UPDATE &&
            action != ExternalControllerContract.ACTION_CLEAR
        ) {
            return
        }
        runCatching {
            val localSettings = ModuleSettingsStore.readLocal(context)
            if (localSettings.modulePaused || !localSettings.externalControllerBridge) return
            val sender = sentFromPackage?.takeIf {
                BroadcastIdentity.accepts(context, it, sentFromUid, it)
            } ?: return
            BroadcastIdentity.send(context, ExternalControllerContract.relayToBluetooth(intent, sender))
        }
    }
}
