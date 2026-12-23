package org.hdhmc.cardpinner.hook

import org.hdhmc.cardpinner.config.EseSyncStatus

/**
 * The steps of making a non-secure card tsmclient's eSE default. [stillWanted] is checked
 * again before each step that changes tsmclient, so a request the user cancels while the card
 * lookup runs (sync turned off, a bank card pinned) changes nothing afterwards.
 */
internal object EseDefaultSteps {
    /**
     * Returns null when nothing was changed because the request is no longer wanted; a newer
     * request, if any, runs on its own.
     */
    fun <C : Any> run(
        findCard: () -> C?,
        isNonSecure: (C) -> Boolean,
        stillWanted: () -> Boolean,
        saveDefault: (C) -> Boolean,
        activate: (C) -> Boolean
    ): EseSyncStatus? {
        val card = findCard() ?: return EseSyncStatus.CARD_MISSING
        // Check the live card; never trust requested or stored metadata for security.
        if (!isNonSecure(card)) return EseSyncStatus.REJECTED_SECURE
        if (!stillWanted()) return null
        if (!saveDefault(card)) return EseSyncStatus.FAILED
        if (!stillWanted() || !isNonSecure(card)) return EseSyncStatus.SAVED_ONLY
        return if (activate(card)) EseSyncStatus.APPLIED else EseSyncStatus.SAVED_ONLY
    }
}
