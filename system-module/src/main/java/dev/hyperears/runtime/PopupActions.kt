package dev.hyperears.runtime

import dev.hyperears.integration.NoiseMode

/** One gate per connected session. Elapsed realtime is non-negative, including on first use. */
internal class ConnectedLidGate(private val debounceMs: Long = 1_500L) {
    private var lastOpen: Long? = null

    fun accept(now: Long): Boolean {
        val previous = lastOpen
        if (previous != null && now - previous < debounceMs) return false
        lastOpen = now
        return true
    }
}

/**
 * Access under the manager lifecycle lock. Object identity makes delayed tasks for an older
 * tap harmless, even if two successive selections have the same mode and timestamp.
 */
internal class PopupNoiseQueue {
    class Pending(val mode: NoiseMode, val createdAt: Long, val session: String?)

    private val entries = mutableMapOf<String, Pending>()

    fun offer(key: String, mode: NoiseMode, now: Long, session: String?): Pending =
        Pending(mode, now, session).also { entries[key] = it }

    fun current(key: String, now: Long, session: String?): Pending? {
        val entry = entries[key] ?: return null
        if (now - entry.createdAt !in 0 until TTL_MS || entry.session != null && entry.session != session) {
            entries.remove(key)
            return null
        }
        return entry
    }

    fun restoreIfEmpty(key: String, tap: Pending, now: Long): Boolean {
        if (key in entries || now - tap.createdAt !in 0 until TTL_MS) return false
        entries[key] = tap
        return true
    }

    fun remove(key: String, expected: Pending) {
        if (entries[key] === expected) entries.remove(key)
    }

    fun clear(key: String? = null) {
        if (key == null) entries.clear() else entries.remove(key)
    }

    companion object {
        const val TTL_MS = 25_000L
    }
}
