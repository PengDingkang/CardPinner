package org.hdhmc.cardpinner.hook

import org.hdhmc.cardpinner.config.TransitStandbyStatus
import org.hdhmc.cardpinner.config.TransitTarget

/** tsmclient's record of the transit card that last entered a station. */
sealed interface StationEntry {
    /** The record was read. [aid] is the card still inside the exit window, or null for none. */
    data class Known(val aid: String?) : StationEntry

    /**
     * The record could not be read. Nothing is kept inactive then, because the card might be
     * the one the rider needs to exit.
     */
    data object Unreadable : StationEntry
}

/** What to do about the card tsmclient left active after its automatic selection. */
enum class AfterSelection {
    /** No non-secure transit card is active. */
    NO_TRANSIT,
    /** The active transit card entered a station and stays active until the rider exits. */
    KEEP_ENTERED,
    /** A transit card is active, but the station entry record could not be read. */
    ENTRY_UNREADABLE,
    /** A transit card is active and must be stopped. */
    DEACTIVATE
}

/**
 * The module's record of tsmclient's last automatic selection: the transit state it left
 * behind, the result it found while standby applied (null otherwise), and whether the module
 * app has accepted that result. [recheck] is set while the settings ask for standby but this
 * tsmclient cannot apply it: the state is kept so turning standby off still restores the
 * default card, and once standby works again a new selection finds the real result.
 */
data class AppliedTransit(
    val target: TransitTarget,
    val result: TransitStandbyStatus?,
    val delivered: Boolean,
    val recheck: Boolean = false
)

/**
 * Pure rules for keeping transit cards out of the eSE while NFC taps pin a bank card. They
 * mirror what tsmclient itself reads, so they stay testable without its classes.
 */
object TransitStandbyRules {
    /** Settings.Secure value where tsmclient records the card active in the eSE: "aid,type,time". */
    const val ACTIVATE_RECORD_KEY = "TSM_CARD_ACTIVATE_RECORD"

    /** tsmclient's preference file and keys for the transit card that last entered a station. */
    const val TSM_PREFS = "pref_com_miui_tsmclient"
    const val KEY_ENTER_AID = "last_enter_trans_card_aid"
    const val KEY_ENTER_MILLIS = "last_enter_trans_card_millis"

    /** tsmclient keeps an entered transit card active this long so the rider can exit. */
    const val ENTER_WINDOW_MS = 4 * 60 * 60 * 1000L

    /**
     * The module's own preference file in tsmclient's data directory. It records what
     * tsmclient's last automatic selection left behind, so a change made while tsmclient was
     * not running is applied once it starts, and a result the module app missed is sent again.
     */
    const val HOOK_STATE_PREFS = "card_pinner_hook_state"
    const val KEY_APPLIED_STOPS = "transit_applied_stops"
    const val KEY_APPLIED_CHECK_ID = "transit_applied_check_id"
    const val KEY_RESULT_STATUS = "transit_result_status"
    const val KEY_RESULT_DELIVERED = "transit_result_delivered"
    const val KEY_RECHECK = "transit_recheck"

    /** The AID part of an activation record, or null when no card is recorded. */
    fun activeAid(record: String?): String? = record?.substringBefore(',')?.trim()?.takeIf { it.isNotEmpty() }

    /** The transit card used to enter a station within the window, computed as tsmclient does. */
    fun enteredAid(aid: String?, enteredAtMillis: Long, nowMillis: Long): String? =
        aid?.takeIf { it.isNotBlank() && nowMillis - enteredAtMillis <= ENTER_WINDOW_MS }

    /**
     * Reads the station entry record. A reader that throws, for example because tsmclient
     * stores a value with another type, makes the record [StationEntry.Unreadable].
     */
    fun stationEntry(readAid: () -> String?, readEnteredAtMillis: () -> Long, nowMillis: Long): StationEntry = try {
        StationEntry.Known(enteredAid(readAid(), readEnteredAtMillis(), nowMillis))
    } catch (_: RuntimeException) {
        StationEntry.Unreadable
    }

    /**
     * Decides about the card tsmclient left active. Bank cards, door cards and cards without
     * an AID are never stopped, and neither is any card while the entry record is unreadable.
     */
    fun afterSelection(cardAid: String?, isTransit: Boolean, isSecure: Boolean, entry: StationEntry): AfterSelection =
        when {
            !isTransit || isSecure || cardAid.isNullOrBlank() -> AfterSelection.NO_TRANSIT
            entry !is StationEntry.Known -> AfterSelection.ENTRY_UNREADABLE
            cardAid == entry.aid -> AfterSelection.KEEP_ENTERED
            else -> AfterSelection.DEACTIVATE
        }

    /** True for a non-secure transit card that tsmclient's automatic selection must not activate. */
    fun mustStayInactive(cardAid: String?, isTransit: Boolean, isSecure: Boolean, entry: StationEntry): Boolean =
        afterSelection(cardAid, isTransit, isSecure, entry) == AfterSelection.DEACTIVATE

    /**
     * The live card NFC taps pin, or null when it is gone. tsmclient's lookup by AID may return
     * another card that shares the AID, so a card counts only when [matches] (the sorting rule,
     * card ID first) accepts it; otherwise every card from [all] is searched.
     */
    fun findPinnedCard(byAid: () -> Any?, all: () -> List<*>?, matches: (Any) -> Boolean): Any? {
        byAid()?.let { if (matches(it)) return it }
        return all()?.firstOrNull { it != null && matches(it) }
    }

    /**
     * The state a selection that started under [target] left behind. [result] is what it found,
     * or null when the settings changed before it finished: nothing more was stopped then, so
     * only an activation it [blocked] keeps the transit card inactive, and otherwise tsmclient's
     * own choice stands.
     */
    fun leftBehind(target: TransitTarget, result: TransitStandbyStatus?, blocked: Boolean): TransitTarget =
        if (result != null || blocked) target else TransitTarget.NATIVE

    /**
     * The record after a selection that left [target] behind and found [result]. An unchanged
     * result keeps its delivery; after a [AppliedTransit.recheck] the result is new and is sent.
     */
    fun recordSelection(old: AppliedTransit?, target: TransitTarget, result: TransitStandbyStatus?): AppliedTransit =
        if (old != null && !old.recheck && old.target == target && old.result == result) old
        else AppliedTransit(target, result, delivered = false)

    /**
     * [applied] marked for a new selection once standby can be applied again, or null when there
     * is nothing to mark. Without a record the settings ask for a selection anyway.
     */
    fun needingRecheck(applied: AppliedTransit?): AppliedTransit? = applied?.takeUnless { it.recheck }?.copy(recheck = true)

    /** [applied] with its result marked as accepted, or null when it does not hold [status] for [checkId] waiting to be sent. */
    fun markDelivered(applied: AppliedTransit?, checkId: String, status: TransitStandbyStatus): AppliedTransit? =
        applied?.takeIf { !it.delivered && it.result == status && it.target.checkId == checkId }?.copy(delivered = true)

    /**
     * The recorded result the module app has not accepted yet, when the last selection left
     * behind [target], the state the settings ask for. A result about other settings is never
     * sent again: the module app would drop it, and the change asks for its own selection. A
     * result from before a recheck is not sent either, since it may no longer be true.
     */
    fun undeliveredResult(target: TransitTarget, applied: AppliedTransit?): TransitStandbyStatus? =
        applied?.takeIf { target.stops && it.target == target && !it.delivered && !it.recheck }?.result
}
