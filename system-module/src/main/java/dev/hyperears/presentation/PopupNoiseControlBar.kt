package dev.hyperears.presentation

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import dev.hyperears.integration.EarbudState
import dev.hyperears.integration.NoiseMode
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * HyperOS-styled segmented noise-control selector embedded directly inside the native connection popup.
 *
 * Allows the user to pick ANC / Off / Transparency (plus Wind reduction when supported) the instant
 * the lid-open or connection card appears, without closing the card or jumping into secondary apps.
 */
internal class PopupNoiseControlBar(
    private val onSelectMode: (root: View, address: String, mode: NoiseMode) -> Unit,
) {
    private class AttachedBar(
        val container: LinearLayout,
        var modes: List<NoiseMode> = emptyList(),
        var reported: NoiseMode? = null,
        var pending: NoiseMode? = null,
        var reset: Runnable? = null,
        val items: MutableList<TextView> = mutableListOf(),
    )

    private data class OptimisticSelection(
        val mode: NoiseMode,
        val selectedAtElapsedMs: Long,
        val holdMs: Long,
    )

    private val attached = IdentityHashMap<View, AttachedBar>()

    fun refreshIfAttached(root: View?, state: EarbudState) {
        if (root == null) return
        val bar = attached[root] ?: return
        val parentGroup = bar.container.parent as? RelativeLayout ?: return
        val lp = bar.container.layoutParams as? RelativeLayout.LayoutParams ?: return
        val anchorId = lp.getRule(RelativeLayout.BELOW)
        if (anchorId != 0) {
            apply(root, parentGroup, anchorId, state)
        }
    }

    fun apply(
        root: View,
        parentGroup: RelativeLayout,
        anchorViewId: Int,
        state: EarbudState,
    ) {
        val address = state.address?.takeIf(String::isNotBlank)
        val modes = resolvePopupNoiseModes(state)
        if (address == null || modes.size < 2 || anchorViewId == 0) {
            attached[root]?.container?.visibility = View.GONE
            return
        }

        val context = root.context
        val dark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

        val bar = attached.getOrPut(root) {
            val container = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                val padH = context.dp(4f)
                val padV = context.dp(3.5f)
                setPadding(padH, padV, padH, padV)
            }
            parentGroup.addView(container)
            AttachedBar(container)
        }

        val widthDp = if (modes.size >= 4) 288f else 264f
        val currentLp = bar.container.layoutParams as? RelativeLayout.LayoutParams
        if (currentLp == null || currentLp.width != context.dp(widthDp) ||
            currentLp.getRule(RelativeLayout.BELOW) != anchorViewId
        ) {
            bar.container.layoutParams = RelativeLayout.LayoutParams(
                context.dp(widthDp),
                context.dp(38f),
            ).apply {
                addRule(RelativeLayout.BELOW, anchorViewId)
                addRule(RelativeLayout.CENTER_HORIZONTAL)
                topMargin = context.dp(10f)
            }
        }

        bar.container.visibility = View.VISIBLE
        bar.container.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dpF(19f)
            setColor(if (dark) 0x24FFFFFF else 0xFFEEF1F6.toInt())
            setStroke(1, if (dark) 0x22FFFFFF else 0x14000000)
        }

        if (bar.modes != modes) {
            bar.container.removeAllViews()
            bar.items.clear()
            bar.modes = modes
            modes.forEachIndexed { index, mode ->
                val pill = TextView(context).apply {
                    gravity = Gravity.CENTER
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    includeFontPadding = false
                    isSingleLine = true
                    text = modeLabel(mode)
                    contentDescription = modeLabel(mode)
                    isClickable = true
                    isFocusable = true
                }
                val itemLp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (index > 0) marginStart = context.dp(3f)
                }
                bar.container.addView(pill, itemLp)
                bar.items += pill
            }
        }

        bar.reported = state.noiseMode
        val activeMode = effectiveSelectedMode(address, bar.reported, modes)
        bar.pending = pendingMode(address)
        renderSelection(context, bar, activeMode, dark)
        val holdMs = if (state.adapter?.id == dev.hyperears.integration.OppoEncoFree4Adapter.ID) {
            dev.hyperears.runtime.PopupNoiseQueue.TTL_MS
        } else OPTIMISTIC_HOLD_MS

        bar.modes.forEachIndexed { index, mode ->
            val pill = bar.items[index]
            pill.setOnClickListener { view ->
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                recordOptimisticSelection(address, mode, holdMs = holdMs)
                bar.pending = mode.takeUnless { it == bar.reported }
                renderSelection(context, bar, mode, dark)
                onSelectMode(root, address, mode)
                bar.reset?.let(bar.container::removeCallbacks)
                bar.reset = Runnable {
                    if (attached[root] === bar) {
                        val current = effectiveSelectedMode(address, bar.reported, bar.modes)
                        bar.pending = pendingMode(address)
                        renderSelection(context, bar, current, dark)
                        bar.reset = null
                    }
                }.also { bar.container.postDelayed(it, holdMs + 1L) }
            }
        }
    }

    fun release(root: View?) {
        if (root != null) {
            val bar = attached.remove(root) ?: return
            bar.reset?.let(bar.container::removeCallbacks)
            (bar.container.parent as? ViewGroup)?.removeView(bar.container)
        }
    }

    private fun renderSelection(
        context: Context,
        bar: AttachedBar,
        selected: NoiseMode?,
        dark: Boolean,
    ) {
        val activeBgColor = if (dark) 0xFF278BFF.toInt() else 0xFF0D84FF.toInt()
        val inactiveTextColor = if (dark) 0xC8FFFFFF.toInt() else 0xBF1A1A1A.toInt()
        bar.modes.forEachIndexed { index, mode ->
            val pill = bar.items[index]
            val waiting = mode == bar.pending
            val isSelected = mode == (if (bar.pending != null) bar.reported else selected)
            val label = modeLabel(mode)
            pill.text = if (waiting) "$label…" else label
            pill.contentDescription = if (waiting) "$label，等待耳机确认" else label
            pill.isSelected = isSelected
            if (isSelected) {
                pill.setTextColor(Color.WHITE)
                pill.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = context.dpF(15.5f)
                    setColor(activeBgColor)
                }
            } else {
                pill.setTextColor(if (waiting) activeBgColor else inactiveTextColor)
                pill.background = null
            }
        }
    }

    companion object {
        private const val OPTIMISTIC_HOLD_MS = 8_000L
        private val DISPLAY_ORDER = listOf(
            NoiseMode.ANC,
            NoiseMode.OFF,
            NoiseMode.TRANSPARENCY,
            NoiseMode.WIND,
        )
        private val optimisticByAddress = ConcurrentHashMap<String, OptimisticSelection>()
        private val rememberedModeByAddress = ConcurrentHashMap<String, NoiseMode>()

        fun rememberAuthoritativeMode(address: String?, mode: NoiseMode?) {
            val key = address?.uppercase(Locale.ROOT) ?: return
            if (mode != null) {
                rememberedModeByAddress[key] = mode
                val opt = optimisticByAddress[key]
                if (opt != null && opt.mode == mode) {
                    optimisticByAddress.remove(key)
                }
            }
        }

        fun rememberedMode(address: String?): NoiseMode? =
            address?.uppercase(Locale.ROOT)?.let(rememberedModeByAddress::get)

        fun recordOptimisticSelection(
            address: String,
            mode: NoiseMode,
            nowElapsedMs: Long = safeElapsedRealtime(),
            holdMs: Long = OPTIMISTIC_HOLD_MS,
        ) {
            val key = address.uppercase(Locale.ROOT)
            optimisticByAddress[key] = OptimisticSelection(mode, nowElapsedMs, holdMs)
        }

        internal fun pendingMode(address: String): NoiseMode? =
            optimisticByAddress[address.uppercase(Locale.ROOT)]?.mode

        fun forgetPending(address: String) {
            optimisticByAddress.remove(address.uppercase(Locale.ROOT))
        }

        internal fun clearOptimisticForTest() {
            optimisticByAddress.clear()
            rememberedModeByAddress.clear()
        }

        fun effectiveSelectedMode(
            address: String,
            reported: NoiseMode?,
            supported: List<NoiseMode>,
            nowElapsedMs: Long = safeElapsedRealtime(),
        ): NoiseMode? {
            val key = address.uppercase(Locale.ROOT)
            val opt = optimisticByAddress[key]
            if (opt != null) {
                if (reported == opt.mode) {
                    optimisticByAddress.remove(key)
                    rememberedModeByAddress[key] = reported
                    return reported.takeIf { it in supported }
                }
                if (nowElapsedMs - opt.selectedAtElapsedMs in 0 until opt.holdMs && opt.mode in supported) {
                    return opt.mode
                }
                optimisticByAddress.remove(key)
            }
            if (reported != null && reported in supported) {
                rememberedModeByAddress[key] = reported
                return reported
            }
            return rememberedModeByAddress[key]?.takeIf { it in supported }
        }

        fun supportsPopupControls(state: EarbudState): Boolean =
            resolvePopupNoiseModes(state).size >= 2

        fun resolvePopupNoiseModes(state: EarbudState): List<NoiseMode> {
            val adapter = state.adapter ?: return emptyList()
            val explicit = DISPLAY_ORDER.filter { it in adapter.supportedNoiseModes }
            if (explicit.isNotEmpty()) return explicit.takeIf { it.size >= 2 }.orEmpty()
            // This model has a known layout before the first capabilities report.
            // A matching brand alone never enables controls on an unknown device.
            if (adapter.id == dev.hyperears.integration.OppoEncoFree4Adapter.ID &&
                !state.lifecycle.protocolConfirmed && state.lifecycle.externalControlApp == null) {
                return listOf(NoiseMode.ANC, NoiseMode.OFF, NoiseMode.TRANSPARENCY)
            }
            return emptyList()
        }

        fun modeLabel(mode: NoiseMode): String = when (mode) {
            NoiseMode.ANC -> "降噪"
            NoiseMode.OFF -> "关闭"
            NoiseMode.TRANSPARENCY -> "通透"
            NoiseMode.WIND -> "抗风噪"
        }

        private fun safeElapsedRealtime(): Long {
            val elapsed = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
            return if (elapsed > 0L) elapsed else System.nanoTime() / 1_000_000L
        }

        private fun Context.dp(value: Float): Int =
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics).toInt()

        private fun Context.dpF(value: Float): Float =
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)
    }
}
