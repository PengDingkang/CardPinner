package org.hdhmc.cardpinner.hook

/**
 * Launch context of the swipe page.
 *
 * [determinate] is false when the event source or the explicit-card member could not be read.
 * Callers must then keep tsmclient's own order instead of guessing a scenario.
 */
data class ModeInfo(
    val source: String?,
    val specificAid: Boolean,
    val island: Boolean,
    val determinate: Boolean = true
)

/** A mode member that was read. [raw] may still be null, blank or "null", meaning "not set". */
internal class ModeMember(val raw: String?)

/** Members found in a mode's toString(); a null member was not present. */
internal class ModeDescription(val eventSource: ModeMember?, val aid: ModeMember?)

internal fun describeMode(description: String): ModeDescription {
    fun member(name: String): ModeMember? = Regex("\\b${name}='([^']*)'")
        .find(description)?.groupValues?.get(1)?.let(::ModeMember)
    return ModeDescription(member("mEventSource"), member("mAid"))
}

/** Builds the launch context. A member that could not be read makes it undetermined. */
internal fun modeInfoOf(source: ModeMember?, aid: ModeMember?, island: Boolean?): ModeInfo {
    val eventSource = source?.raw?.takeUnless { it.isBlank() || it == "null" }
    return ModeInfo(
        source = eventSource,
        specificAid = aid?.raw?.let { it.isNotBlank() && it != "null" } ?: false,
        island = island ?: (eventSource == "island_notification"),
        determinate = source != null && aid != null
    )
}

/** Pure Kotlin fallback for target versions whose mode members cannot be resolved. */
fun parseModeInfoFromDescription(description: String): ModeInfo =
    describeMode(description).let { modeInfoOf(it.eventSource, it.aid, null) }
