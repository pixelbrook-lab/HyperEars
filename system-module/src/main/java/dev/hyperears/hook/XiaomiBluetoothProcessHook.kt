package dev.hyperears.hook

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.hyperears.presentation.NativePresentationRuntime

/** Native Bluetooth host bootstrap, including its event-driven Qigsaw plugin loader. */
internal class XiaomiBluetoothProcessHook : HookContext() {
    private var runtime: NativePresentationRuntime? = null
    private val main = Handler(Looper.getMainLooper())

    override fun install() {
        hookAfter(findMethod("com.android.bluetooth.ble.MiuiApplication", "onCreate")) {
            val context = instance as? Context ?: return@hookAfter
            ready(context)
        }
        runCatching {
            hookAfter(findMethod("com.xiaomi.bluetooth.qigsaw.reporter.SampleSplitLoadReporter",
                "onLoadOK", String::class.java, List::class.java, Long::class.javaPrimitiveType!!)) {
                val context = getObjectField(instance, "mContext") as? Context ?: return@hookAfter
                main.post { ready(context) }
            }
        }.onFailure { ModuleLog.debug("NativePresentation", "optional plugin load reporter absent") }
    }

    private fun ready(context: Context) {
        val app = context.applicationContext ?: context
        val process = Application.getProcessName()
        if (runtime == null) runtime = NativePresentationRuntime(app,
            uiProcess = process == "$packageName:ui",
            configure = { bridge, loader ->
                bridge.module = module
                bridge.appClassLoader = loader
                bridge.packageName = packageName
            })
        runtime?.pluginReady(app.classLoader)
        preloadQigsawFeatureIfNeeded(app.classLoader)
    }

    @SuppressLint("PrivateApi")
    private fun preloadQigsawFeatureIfNeeded(loader: ClassLoader) {
        val alreadyLoaded = runCatching {
            Class.forName("com.android.bluetooth.ble.app.fastconnect.MiuiFastConnectController", false, loader)
        }.isSuccess || runCatching {
            Class.forName("com.android.bluetooth.ble.app.fastconnect.MiuiAirPodsFastConnectController", false, loader)
        }.isSuccess
        if (alreadyLoaded) return
        runCatching {
            Class.forName("com.iqiyi.android.qigsaw.core.Qigsaw", false, loader)
                .getMethod("preloadInstalledSplits", Collection::class.java)
                .invoke(null, listOf("preloadedFeature"))
        }.onSuccess {
            runtime?.pluginReady(loader)
            main.postDelayed({ runtime?.pluginReady(loader) }, 200L)
        }
    }
}
