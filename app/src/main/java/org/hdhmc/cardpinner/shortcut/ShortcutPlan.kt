package org.hdhmc.cardpinner.shortcut

/** The ShortcutManager calls a publish needs; [T] is ShortcutInfo on the device. */
internal interface ShortcutCalls<T> {
    fun enable(ids: List<String>)
    /** False when the rate limit refused the call. */
    fun setDynamic(shortcuts: List<T>): Boolean
    /** False when the rate limit refused the call. */
    fun update(shortcuts: List<T>): Boolean
    fun disable(ids: List<String>)
}

/**
 * One publish of the card shortcuts: home screen shortcuts to re-enable, the dynamic list,
 * home screen shortcuts outside that list to update, and home screen shortcuts of removed cards
 * to disable.
 */
internal class ShortcutPlan<T>(
    val returning: List<String>,
    val dynamic: List<T>,
    val beyond: List<T>,
    val removed: List<String>
) {
    /**
     * Runs the plan and returns true only when every update went through, so the caller saves
     * its signature only then. A refused update stops the plan; the next refresh repeats it.
     */
    fun applyTo(calls: ShortcutCalls<T>): Boolean {
        if (returning.isNotEmpty()) calls.enable(returning)
        if (!calls.setDynamic(dynamic)) return false
        if (beyond.isNotEmpty() && !calls.update(beyond)) return false
        if (removed.isNotEmpty()) calls.disable(removed)
        return true
    }
}
