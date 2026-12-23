package org.hdhmc.cardpinner.config

import android.content.Context
import android.content.SharedPreferences
import android.os.UserManager
import org.hdhmc.cardpinner.CardPinnerApp
import org.hdhmc.cardpinner.model.CardItem
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

enum class TriggerScenario(val key: String, val label: String) {
    RF_ON("rf_on", "NFC 贴卡"),
    DOUBLE_CLICK("double_click", "双击电源键"),
    OTHER("other", "其他入口")
}

data class ScenarioPin(
    val cardId: String = "",
    val cardAid: String = "",
    val cardName: String = "",
    val isSecure: Boolean = false,
    val cardGroupId: Int = -1
) {
    fun hasCard(): Boolean = cardId.isNotBlank() || cardAid.isNotBlank()

    /** Same card, ignoring display metadata. */
    fun sameCardAs(other: ScenarioPin): Boolean = cardId == other.cardId && cardAid == other.cardAid
}

/** Asks tsmclient's main process to make [aid] its eSE default card. Cleared once handled. */
data class EseSyncRequest(val id: String = "", val aid: String = "") {
    fun isPending(): Boolean = id.isNotBlank() && aid.isNotBlank()
}

/** Outcome of one [EseSyncRequest], reported back by the tsmclient process. */
enum class EseSyncStatus(val key: String, val completesRequest: Boolean) {
    APPLIED("applied", true),
    SAVED_ONLY("saved_only", true),
    /** tsmclient may not have loaded its cards yet: retried when the swipe page opens. */
    CARD_MISSING("card_missing", false),
    REJECTED_SECURE("rejected_secure", true),
    UNSUPPORTED("unsupported", true),
    /** Unexpected error: the request stays pending and the next tsmclient start retries it. */
    FAILED("failed", false);

    companion object {
        fun fromKey(key: String?): EseSyncStatus? = entries.firstOrNull { it.key == key }
    }
}

data class EseSyncResult(val requestId: String, val aid: String, val status: EseSyncStatus, val time: Long)

/** What tsmclient's main process found after its automatic eSE card selection while transit standby applies. */
enum class TransitStandbyStatus(val key: String) {
    /** No transit card is active: a reader finds no usable card until the bank card is verified. */
    INACTIVE("inactive"),
    /** The transit card that entered a station stays active until the rider exits. */
    ENTERED_KEPT("entered_kept"),
    /** The card NFC taps pin is gone from tsmclient or no longer needs verification: nothing is stopped. */
    PIN_UNAVAILABLE("pin_unavailable"),
    /** tsmclient's station entry record could not be read: nothing is stopped, so an exit still works. */
    ENTRY_UNREADABLE("entry_unreadable"),
    /** The active card could not be checked or stopped; a transit card may still answer readers. */
    FAILED("failed"),
    /** This tsmclient version lacks the methods the feature needs. */
    UNSUPPORTED("unsupported");

    companion object {
        fun fromKey(key: String?): TransitStandbyStatus? = entries.firstOrNull { it.key == key }
    }
}

/** A result tsmclient reported for [checkId], the [HookConfig.transitCheckId] it applied to. */
data class TransitStandbyResult(val checkId: String, val status: TransitStandbyStatus, val time: Long)

/** The transit standby state tsmclient's automatic selection should produce: whether standby applies, and for which check. */
data class TransitTarget(val stops: Boolean, val checkId: String) {
    companion object {
        /** No standby: tsmclient selects its eSE card by its own rules. */
        val NATIVE = TransitTarget(false, "")
    }
}

/** A selection asked of tsmclient to reach [target], at [askedAt] in elapsed realtime milliseconds. */
data class TransitRequest(val target: TransitTarget, val askedAt: Long)

/** What the main screen says about transit standby. */
sealed interface TransitStandbyNotice {
    /** The framework does not run the module in tsmclient, so nothing is stopped. */
    data object ModuleInactive : TransitStandbyNotice
    /** tsmclient has not reported on the current settings yet. */
    data object Waiting : TransitStandbyNotice
    data class Reported(val result: TransitStandbyResult) : TransitStandbyNotice
}

data class HookConfig(
    val enabled: Boolean = false,
    /**
     * When false every entry uses [unifiedPin]. The per-entry pins stay stored either way, so
     * switching modes never loses a selection.
     */
    val perEntryPins: Boolean = false,
    val unifiedPin: ScenarioPin = ScenarioPin(),
    val rfOnPin: ScenarioPin = ScenarioPin(),
    val doubleClickPin: ScenarioPin = ScenarioPin(),
    val otherPin: ScenarioPin = ScenarioPin(),
    val skipIslandForBankCard: Boolean = true,
    val syncEseForNonSecure: Boolean = true,
    /** Keep transit cards inactive in the eSE while NFC taps pin a bank card. Off by default. */
    val stopTransitForBankCard: Boolean = false,
    /**
     * Changes whenever transit standby starts to apply or the card NFC taps pin changes while it
     * applies. tsmclient's results carry it, so a result about earlier settings is not shown.
     */
    val transitCheckId: String = "",
    val eseSyncRequest: EseSyncRequest = EseSyncRequest(),
    /** Changes each time the UI asks a running tsmclient for a full card sync. */
    val cardSyncRequestId: String = "",
    /** Hooked processes also keep per-event detail for the log export. Off by default. */
    val verboseLogging: Boolean = false,
    /** Changes each time the UI exports logs; every hooked process then sends its lines. */
    val logRequestId: String = ""
) {
    /** The stored pin of one entry, whether or not per-entry pinning is active. */
    fun entryPin(scenario: TriggerScenario): ScenarioPin = when (scenario) {
        TriggerScenario.RF_ON -> rfOnPin
        TriggerScenario.DOUBLE_CLICK -> doubleClickPin
        TriggerScenario.OTHER -> otherPin
    }

    /** The pin that applies to [scenario] in the current mode. */
    fun pinFor(scenario: TriggerScenario): ScenarioPin = if (perEntryPins) entryPin(scenario) else unifiedPin

    fun hasPinnedCard(): Boolean = TriggerScenario.entries.any { pinFor(it).hasCard() }

    /** Names the pinned cards; [labelOf] maps a pin to its alias or stored name. */
    fun scenarioSummary(labelOf: (ScenarioPin) -> String = { it.cardName }): String {
        fun name(pin: ScenarioPin) = if (!pin.hasCard()) "跟随默认" else labelOf(pin).ifBlank { "已选卡片" }
        if (!perEntryPins) return name(unifiedPin)
        return TriggerScenario.entries.joinToString(" · ") { "${it.label}：${name(pinFor(it))}" }
    }
}

object ModuleConfig {
    const val MODULE_PACKAGE = "org.hdhmc.cardpinner"
    const val TARGET_PACKAGE = "com.miui.tsmclient"
    const val PREFS_NAME = "card_pinner_prefs"
    const val PROVIDER_AUTHORITY = "org.hdhmc.cardpinner.provider"
    const val METHOD_SYNC_CARDS = "sync_cards"
    const val METHOD_REPORT_ESE_SYNC = "report_ese_sync"
    const val METHOD_PUT_CARD_ART = "put_card_art"
    const val METHOD_REPORT_TRANSIT_STANDBY = "report_transit_standby"
    const val METHOD_PUT_LOGS = "put_logs"
    const val EXTRA_ESE_STATUS = "ese_status"
    const val EXTRA_TRANSIT_STATUS = "transit_status"
    const val EXTRA_LOG_PROCESS = "log_process"
    const val EXTRA_LOG_PID = "log_pid"
    const val EXTRA_LOG_TEXT = "log_text"
    const val EXTRA_ART_HASH = "art_hash"
    const val EXTRA_ART_BYTES = "art_bytes"
    const val EXTRA_ART_KEYS = "art_keys"
    const val EXTRA_ART_HASHES = "art_hashes"
    const val ACTION_CARDS_UPDATED = "org.hdhmc.cardpinner.ACTION_CARDS_UPDATED"
    const val EVENT_SOURCE_RF_ON = "key_rf_on"
    const val EVENT_SOURCE_DOUBLE_CLICK = "double_click_power"
    const val KEY_ENABLED = "enabled"
    const val KEY_PER_ENTRY_PINS = "per_entry_pins"
    const val KEY_SKIP_ISLAND_FOR_BANK_CARD = "skip_island_for_bank_card"
    const val KEY_SYNC_ESE_FOR_NON_SECURE = "sync_ese_for_non_secure"
    const val KEY_STOP_TRANSIT_FOR_BANK_CARD = "stop_transit_for_bank_card"
    const val KEY_TRANSIT_CHECK_ID = "transit_check_id"
    const val KEY_ESE_REQUEST_ID = "ese_sync_request_id"
    const val KEY_ESE_REQUEST_AID = "ese_sync_request_aid"
    const val KEY_CARD_SYNC_REQUEST_ID = "card_sync_request_id"
    const val KEY_VERBOSE_LOGGING = "verbose_logging"
    const val KEY_LOG_REQUEST_ID = "log_request_id"
    const val KEY_SYNCED_CARDS_JSON = "synced_cards_json"
    const val KEY_SYNCED_CARDS_TIME = "synced_cards_time"
    const val KEY_TARGET_VERSION_NAME = "target_version_name"
    private const val UNIFIED_PIN_PREFIX = "all"

    fun scenarioForEvent(eventSource: String?): TriggerScenario = when (eventSource) {
        EVENT_SOURCE_RF_ON -> TriggerScenario.RF_ON
        EVENT_SOURCE_DOUBLE_CLICK -> TriggerScenario.DOUBLE_CLICK
        else -> TriggerScenario.OTHER
    }

    /**
     * Picks the pin for one swipe page launch. An undetermined launch context, an explicitly
     * requested card or an island launch keeps tsmclient's own order.
     */
    fun resolvePinForEvent(
        config: HookConfig,
        eventSource: String?,
        hasSpecificAid: Boolean,
        isIslandNotification: Boolean,
        determinate: Boolean = true
    ): ScenarioPin? {
        if (!determinate || !config.enabled || hasSpecificAid || isIslandNotification) return null
        return config.pinFor(scenarioForEvent(eventSource)).takeIf { it.hasCard() }
    }

    /** ID stored in snapshots and used for matching: tsmclient's card ID, or the AID if blank. */
    fun effectiveCardId(rawId: String?, aid: String): String = rawId?.takeIf { it.isNotBlank() } ?: aid

    /**
     * The one matching rule for the hook and the UI. A pinned card ID is authoritative. The AID
     * is used only for pins without an ID, or when [cardId] is null because tsmclient's card
     * IDs cannot be read.
     */
    fun pinMatches(pin: ScenarioPin, cardId: String?, cardAid: String?): Boolean = when {
        pin.cardId.isNotBlank() && cardId != null -> cardId == pin.cardId
        pin.cardAid.isNotBlank() -> cardAid == pin.cardAid
        else -> false
    }

    /** [pinMatches] for a synced snapshot, where a blank card ID means the hook could not read IDs. */
    fun pinMatches(pin: ScenarioPin, card: CardItem): Boolean =
        pinMatches(pin, card.cardId.ifBlank { null }, card.aid)

    /**
     * The AID the eSE default card should follow, or null when no sync is wanted: pinning and
     * eSE sync are on and the card that NFC taps pin is non-secure.
     */
    fun eseTargetAid(config: HookConfig): String? {
        val nfc = config.pinFor(TriggerScenario.RF_ON)
        return nfc.cardAid.takeIf {
            config.enabled && config.syncEseForNonSecure && nfc.hasCard() && !nfc.isSecure && it.isNotBlank()
        }
    }

    /** True while [config] still asks for its eSE request. */
    fun isEseRequestCurrent(config: HookConfig): Boolean {
        val request = config.eseSyncRequest
        return request.isPending() && eseTargetAid(config) == request.aid
    }

    /**
     * True when no transit card may wait in the eSE: pinning and the switch are on and the card
     * NFC taps pin is secure. A reader then finds no usable card until the bank card is verified.
     */
    fun stopsTransitStandby(config: HookConfig): Boolean {
        val nfc = config.pinFor(TriggerScenario.RF_ON)
        return config.enabled && config.stopTransitForBankCard && nfc.hasCard() && nfc.isSecure
    }

    /**
     * Gives transit standby a new [HookConfig.transitCheckId] from [newId] when it starts to
     * apply, when the card NFC taps pin changes while it applies, or when it applies without
     * an ID yet. tsmclient then selects its card again and reports on the new ID, and results
     * about earlier settings are no longer shown. The ID is cleared while it does not apply.
     */
    fun withTransitCheck(old: HookConfig, edited: HookConfig, newId: () -> String): HookConfig {
        if (!stopsTransitStandby(edited)) {
            return if (edited.transitCheckId.isEmpty()) edited else edited.copy(transitCheckId = "")
        }
        fun pinKey(config: HookConfig) = config.pinFor(TriggerScenario.RF_ON).let { it.cardId to it.cardAid }
        val restart = edited.transitCheckId.isBlank() || !stopsTransitStandby(old) || pinKey(old) != pinKey(edited)
        return if (restart) edited.copy(transitCheckId = newId()) else edited
    }

    /**
     * What the main screen says about transit standby, or null when it does not apply. Only a
     * result tsmclient reported for the current check ID counts; [moduleActive] is false when
     * the framework does not run the module in tsmclient.
     */
    fun transitStandbyNotice(config: HookConfig, result: TransitStandbyResult?, moduleActive: Boolean): TransitStandbyNotice? {
        if (!stopsTransitStandby(config)) return null
        if (!moduleActive) return TransitStandbyNotice.ModuleInactive
        val current = result?.takeIf { config.transitCheckId.isNotBlank() && it.checkId == config.transitCheckId }
        return if (current == null) TransitStandbyNotice.Waiting else TransitStandbyNotice.Reported(current)
    }

    /** The transit standby state [config] asks tsmclient for. */
    fun transitTarget(config: HookConfig): TransitTarget =
        if (stopsTransitStandby(config)) TransitTarget(true, config.transitCheckId) else TransitTarget.NATIVE

    /**
     * Whether tsmclient must select its eSE card again to reach [target]. [applied] is the state
     * its last automatic selection left behind, or null when none was recorded: then only a
     * standby that applies needs a selection, since tsmclient's own default needs nothing.
     */
    fun needsTransitReselect(target: TransitTarget, applied: TransitTarget?): Boolean =
        if (applied == null) target.stops else applied != target

    /** How long a selection asked of tsmclient may stay unanswered before the same one may be asked again. */
    const val TRANSIT_REQUEST_TIMEOUT_MS = 60_000L

    /**
     * Whether to ask tsmclient for a selection at [now]: [target] differs from [applied], or a
     * [recheck] is due while standby applies, and [pending], the last request not known to have
     * failed, is for another target or older than [TRANSIT_REQUEST_TIMEOUT_MS]. A request that
     * never led to a selection is asked again at the first check after that; checks follow
     * events, not a timer.
     */
    fun shouldRequestTransitReselect(
        target: TransitTarget, applied: TransitTarget?, pending: TransitRequest?, now: Long, recheck: Boolean = false
    ): Boolean = (needsTransitReselect(target, applied) || (recheck && target.stops)) &&
        (pending == null || pending.target != target || now - pending.askedAt >= TRANSIT_REQUEST_TIMEOUT_MS)

    /**
     * Whether a selection that started under [captured] may still block or stop a card now
     * that the settings are [latest]: standby must still apply, for the same check.
     */
    fun isTransitSelectionCurrent(captured: HookConfig, latest: HookConfig): Boolean =
        stopsTransitStandby(latest) && latest.transitCheckId == captured.transitCheckId

    /** Whether a result tsmclient reported for [checkId] is about [config]; a late one about earlier settings is not. */
    fun acceptsTransitResult(config: HookConfig, checkId: String): Boolean =
        checkId.isNotBlank() && checkId == config.transitCheckId

    /** Drops an eSE request that the current settings no longer ask for. */
    fun normalizeEseRequest(config: HookConfig): HookConfig =
        if (config.eseSyncRequest == EseSyncRequest() || isEseRequestCurrent(config)) config
        else config.copy(eseSyncRequest = EseSyncRequest())

    /**
     * Finishes an edit from [old] to [edited] and keeps the eSE request in step with the card
     * NFC taps pin. A request is queued under [requestId] when the target card changes or sync
     * starts, or when [forceEse] re-selects the same card; it is dropped when sync stops.
     */
    fun applyEdit(old: HookConfig, edited: HookConfig, requestId: String, forceEse: Boolean = false): HookConfig {
        val target = eseTargetAid(edited) ?: return edited.copy(eseSyncRequest = EseSyncRequest())
        return if (forceEse || target != eseTargetAid(old)) {
            edited.copy(eseSyncRequest = EseSyncRequest(requestId, target))
        } else {
            normalizeEseRequest(edited)
        }
    }

    private fun pinOf(card: CardItem?): ScenarioPin =
        card?.let { ScenarioPin(it.cardId, it.aid, it.displayTitle(), it.isSecure, it.cardGroupId) } ?: ScenarioPin()

    /** Sets one entry's pin, or the shared pin when [scenario] is null. Does not touch eSE. */
    fun pinCard(config: HookConfig, scenario: TriggerScenario?, card: CardItem?): HookConfig {
        val pin = pinOf(card)
        return when (scenario) {
            null -> config.copy(unifiedPin = pin)
            TriggerScenario.RF_ON -> config.copy(rfOnPin = pin)
            TriggerScenario.DOUBLE_CLICK -> config.copy(doubleClickPin = pin)
            TriggerScenario.OTHER -> config.copy(otherPin = pin)
        }
    }

    /**
     * Pins [card] for [scenario] (null for the shared pin) and enables pinning. Selecting the
     * card NFC taps use always re-queues the eSE default request, so tapping it again retries.
     */
    fun selectCard(config: HookConfig, scenario: TriggerScenario?, card: CardItem, requestId: String): HookConfig {
        val edited = pinCard(config, scenario, card).copy(enabled = true)
        val selectsNfcPin = if (edited.perEntryPins) scenario == TriggerScenario.RF_ON else scenario == null
        return applyEdit(config, edited, requestId, forceEse = selectsNfcPin)
    }

    /**
     * True only when every card was extracted. A card that failed to extract would otherwise
     * look removed, and the module would drop its face and grey out its home screen shortcut.
     * An empty list without failures is real: every card was removed or filtered.
     */
    fun shouldReplaceSnapshot(failures: Int): Boolean = failures == 0

    fun fromSharedPreferences(prefs: SharedPreferences): HookConfig {
        fun pin(prefix: String): ScenarioPin = ScenarioPin(
            cardId = prefs.getString("${prefix}_card_id", "") ?: "",
            cardAid = prefs.getString("${prefix}_card_aid", "") ?: "",
            cardName = prefs.getString("${prefix}_card_name", "") ?: "",
            isSecure = prefs.getBoolean("${prefix}_is_secure", false),
            cardGroupId = prefs.getInt("${prefix}_card_group_id", -1)
        )
        val rfOn = pin(TriggerScenario.RF_ON.key)
        val doubleClick = pin(TriggerScenario.DOUBLE_CLICK.key)
        val other = pin(TriggerScenario.OTHER.key)
        val (perEntry, unified) = if (prefs.contains(KEY_PER_ENTRY_PINS)) {
            prefs.getBoolean(KEY_PER_ENTRY_PINS, false) to pin(UNIFIED_PIN_PREFIX)
        } else {
            legacyPinMode(rfOn, doubleClick, other)
        }
        return HookConfig(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            perEntryPins = perEntry,
            unifiedPin = unified,
            rfOnPin = rfOn,
            doubleClickPin = doubleClick,
            otherPin = other,
            skipIslandForBankCard = prefs.getBoolean(KEY_SKIP_ISLAND_FOR_BANK_CARD, true),
            syncEseForNonSecure = prefs.getBoolean(KEY_SYNC_ESE_FOR_NON_SECURE, true),
            stopTransitForBankCard = prefs.getBoolean(KEY_STOP_TRANSIT_FOR_BANK_CARD, false),
            transitCheckId = prefs.getString(KEY_TRANSIT_CHECK_ID, "") ?: "",
            eseSyncRequest = EseSyncRequest(
                id = prefs.getString(KEY_ESE_REQUEST_ID, "") ?: "",
                aid = prefs.getString(KEY_ESE_REQUEST_AID, "") ?: ""
            ),
            cardSyncRequestId = prefs.getString(KEY_CARD_SYNC_REQUEST_ID, "") ?: "",
            verboseLogging = prefs.getBoolean(KEY_VERBOSE_LOGGING, false),
            logRequestId = prefs.getString(KEY_LOG_REQUEST_ID, "") ?: ""
        )
    }

    /**
     * Mode for preferences written before the per-entry switch existed. Different per-entry
     * pins keep per-entry pinning on; otherwise their common pin becomes the shared pin. The NFC
     * pin seeds the shared pin for when per-entry pinning is later turned off.
     */
    internal fun legacyPinMode(rfOn: ScenarioPin, doubleClick: ScenarioPin, other: ScenarioPin): Pair<Boolean, ScenarioPin> {
        val allSame = rfOn.sameCardAs(doubleClick) && rfOn.sameCardAs(other)
        val seed = listOf(rfOn, doubleClick, other).firstOrNull { it.hasCard() } ?: ScenarioPin()
        return if (allSame) false to rfOn else true to (if (rfOn.hasCard()) rfOn else seed)
    }

    fun writeConfig(editor: SharedPreferences.Editor, config: HookConfig): SharedPreferences.Editor {
        fun put(prefix: String, pin: ScenarioPin) {
            editor.putString("${prefix}_card_id", pin.cardId)
                .putString("${prefix}_card_aid", pin.cardAid)
                .putString("${prefix}_card_name", pin.cardName)
                .putBoolean("${prefix}_is_secure", pin.isSecure)
                .putInt("${prefix}_card_group_id", pin.cardGroupId)
        }
        editor.putBoolean(KEY_ENABLED, config.enabled)
            .putBoolean(KEY_PER_ENTRY_PINS, config.perEntryPins)
            .putBoolean(KEY_SKIP_ISLAND_FOR_BANK_CARD, config.skipIslandForBankCard)
            .putBoolean(KEY_SYNC_ESE_FOR_NON_SECURE, config.syncEseForNonSecure)
            .putBoolean(KEY_STOP_TRANSIT_FOR_BANK_CARD, config.stopTransitForBankCard)
            .putString(KEY_TRANSIT_CHECK_ID, config.transitCheckId)
            .putString(KEY_ESE_REQUEST_ID, config.eseSyncRequest.id)
            .putString(KEY_ESE_REQUEST_AID, config.eseSyncRequest.aid)
            .putString(KEY_CARD_SYNC_REQUEST_ID, config.cardSyncRequestId)
            .putBoolean(KEY_VERBOSE_LOGGING, config.verboseLogging)
            .putString(KEY_LOG_REQUEST_ID, config.logRequestId)
        put(UNIFIED_PIN_PREFIX, config.unifiedPin)
        for (scenario in TriggerScenario.entries) put(scenario.key, config.entryPin(scenario))
        return editor
    }

    // StackItemList.remove(int) changes card counts. Rotate uses only set(int, E).
    fun <T> rotateCardToFirst(list: MutableList<T>, matcher: (T) -> Boolean): Boolean {
        val idx = list.indexOfFirst(matcher)
        if (idx < 0) return false
        if (idx > 0) Collections.rotate(list.subList(0, idx + 1), 1)
        return true
    }
}

/** How the main screen lays out the card picker. A UI preference that never leaves this app. */
enum class CardLayout(val key: String) {
    GRID("grid"), LIST("list");

    companion object {
        fun fromKey(key: String?): CardLayout = entries.firstOrNull { it.key == key } ?: GRID
    }
}

class ModulePrefs(context: Context) {
    private val local: SharedPreferences

    init {
        val app = context.applicationContext
        check(app.getSystemService(UserManager::class.java).isUserUnlocked) {
            "Credential-protected preferences require an unlocked user"
        }
        local = app.getSharedPreferences(ModuleConfig.PREFS_NAME, Context.MODE_PRIVATE)
    }

    companion object {
        private val configLock = Any()
        private const val KEY_PENDING_REMOTE = "pending_remote_config"
        private const val KEY_ESE_RESULT_REQUEST_ID = "ese_result_request_id"
        private const val KEY_ESE_RESULT_AID = "ese_result_aid"
        private const val KEY_ESE_RESULT_STATUS = "ese_result_status"
        private const val KEY_ESE_RESULT_TIME = "ese_result_time"
        private const val KEY_TRANSIT_RESULT_CHECK_ID = "transit_result_check_id"
        private const val KEY_TRANSIT_RESULT_STATUS = "transit_result_status"
        private const val KEY_TRANSIT_RESULT_TIME = "transit_result_time"
        private const val KEY_CARD_LAYOUT = "ui_card_layout"
        private const val KEY_CARD_ALIASES = "card_aliases"
        private const val KEY_SHORTCUT_SIGNATURE = "shortcut_signature"

        // RemotePreferences writes are binder calls. One worker keeps them off the caller's
        // thread and applies them in submission order.
        private val remoteWorker: ExecutorService = Executors.newSingleThreadExecutor { task ->
            Thread(task, "CardPinner-prefs-sync").apply { isDaemon = true }
        }

        /** Internal bookkeeping keys; the UI does not need to re-render when they change. */
        fun isBookkeepingKey(key: String?): Boolean = key == KEY_PENDING_REMOTE || key == KEY_SHORTCUT_SIGNATURE

        private fun newRequestId(): String = UUID.randomUUID().toString()
    }

    /** Snapshot of the local mirror. Reads never block on IPC or trigger writes. */
    fun getHookConfig(): HookConfig = synchronized(configLock) { ModuleConfig.fromSharedPreferences(local) }

    /**
     * Reconciles the local mirror with RemotePreferences on the worker thread. Pending local
     * edits are pushed; otherwise RemotePreferences is authoritative and restores the mirror.
     */
    fun syncRemoteAsync() {
        remoteWorker.execute { syncRemote() }
    }

    private fun syncRemote() {
        val remote = try {
            CardPinnerApp.service?.getRemotePreferences(ModuleConfig.PREFS_NAME)
        } catch (_: RuntimeException) {
            null
        } ?: return
        try {
            val (pending, snapshot) = synchronized(configLock) {
                local.getBoolean(KEY_PENDING_REMOTE, false) to ModuleConfig.fromSharedPreferences(local)
            }
            if (pending || !remote.contains(ModuleConfig.KEY_ENABLED)) {
                if (!ModuleConfig.writeConfig(remote.edit(), snapshot).commit()) return
                synchronized(configLock) {
                    // An edit made during the IPC keeps its flag; its own queued sync pushes it.
                    if (ModuleConfig.fromSharedPreferences(local) == snapshot) {
                        local.edit().putBoolean(KEY_PENDING_REMOTE, false).apply()
                    }
                }
            } else {
                val remoteConfig = ModuleConfig.fromSharedPreferences(remote)
                synchronized(configLock) {
                    if (!local.getBoolean(KEY_PENDING_REMOTE, false) &&
                        ModuleConfig.fromSharedPreferences(local) != remoteConfig
                    ) {
                        ModuleConfig.writeConfig(local.edit(), remoteConfig).apply()
                    }
                }
            }
        } catch (_: RuntimeException) {
            // The service died mid-call. The pending flag stays set and the next bind retries.
        }
    }

    /** Applies an edit that already went through [ModuleConfig.applyEdit] or keeps eSE as is. */
    private fun update(transform: (HookConfig) -> HookConfig) {
        synchronized(configLock) {
            val old = ModuleConfig.fromSharedPreferences(local)
            val config = ModuleConfig.withTransitCheck(
                old, ModuleConfig.normalizeEseRequest(transform(old)), ::newRequestId
            )
            // Mirror first so a dead service cannot lose the edit. apply() updates memory now
            // and persists in order off the calling thread.
            ModuleConfig.writeConfig(local.edit(), config).putBoolean(KEY_PENDING_REMOTE, true).apply()
        }
        syncRemoteAsync()
    }

    /**
     * Gives settings that apply transit standby without a check ID one, so tsmclient selects
     * its card again and reports on it. Does nothing when no ID is missing.
     */
    fun ensureTransitCheck() {
        val config = getHookConfig()
        if (ModuleConfig.stopsTransitStandby(config) && config.transitCheckId.isBlank()) update { it }
    }

    private fun edit(change: (HookConfig) -> HookConfig) = update { old ->
        ModuleConfig.applyEdit(old, change(old), newRequestId())
    }

    fun setEnabled(value: Boolean) = edit { it.copy(enabled = value) }
    fun setPerEntryPins(value: Boolean) = edit { it.copy(perEntryPins = value) }
    fun setSkipIslandForBankCard(value: Boolean) = update { it.copy(skipIslandForBankCard = value) }
    fun setSyncEseForNonSecure(value: Boolean) = edit { it.copy(syncEseForNonSecure = value) }
    fun setStopTransitForBankCard(value: Boolean) = update { it.copy(stopTransitForBankCard = value) }

    /** Clears or sets a pin without enabling pinning; [scenario] null is the shared pin. */
    fun setPinnedCard(scenario: TriggerScenario?, card: CardItem?) = edit { ModuleConfig.pinCard(it, scenario, card) }

    fun selectPinnedCard(scenario: TriggerScenario?, card: CardItem) = update { old ->
        ModuleConfig.selectCard(old, scenario, card, newRequestId())
    }

    /** Asks a running tsmclient for a full card sync. It acts on the changed ID. */
    fun requestCardSync() = update { it.copy(cardSyncRequestId = newRequestId()) }

    fun setVerboseLogging(value: Boolean) = update { it.copy(verboseLogging = value) }

    /** Asks every running hooked process for its log lines; they answer with [requestId]. */
    fun requestLogs(requestId: String) = update { it.copy(logRequestId = requestId) }

    /**
     * Records tsmclient's outcome for [requestId]. A finished request is cleared so later
     * tsmclient starts do not replay it. Results for superseded requests are ignored.
     */
    fun completeEseSync(requestId: String, status: EseSyncStatus, timestamp: Long) {
        val cleared = synchronized(configLock) {
            val config = ModuleConfig.fromSharedPreferences(local)
            val request = config.eseSyncRequest
            if (requestId.isBlank() || request.id != requestId) return
            val editor = local.edit()
                .putString(KEY_ESE_RESULT_REQUEST_ID, requestId)
                .putString(KEY_ESE_RESULT_AID, request.aid)
                .putString(KEY_ESE_RESULT_STATUS, status.key)
                .putLong(KEY_ESE_RESULT_TIME, timestamp)
            if (status.completesRequest) {
                ModuleConfig.writeConfig(editor, config.copy(eseSyncRequest = EseSyncRequest()))
                    .putBoolean(KEY_PENDING_REMOTE, true)
            }
            editor.apply()
            status.completesRequest
        }
        if (cleared) syncRemoteAsync()
    }

    fun getEseSyncResult(): EseSyncResult? {
        val status = EseSyncStatus.fromKey(local.getString(KEY_ESE_RESULT_STATUS, null)) ?: return null
        return EseSyncResult(
            requestId = local.getString(KEY_ESE_RESULT_REQUEST_ID, "") ?: "",
            aid = local.getString(KEY_ESE_RESULT_AID, "") ?: "",
            status = status,
            time = local.getLong(KEY_ESE_RESULT_TIME, 0L)
        )
    }

    /**
     * Records what tsmclient found after a card selection, when it is about the current
     * settings. A late result about earlier settings is dropped, so it cannot replace the
     * current one. Returns whether the result was stored.
     */
    fun recordTransitStandby(checkId: String, status: TransitStandbyStatus, timestamp: Long): Boolean {
        synchronized(configLock) {
            if (!ModuleConfig.acceptsTransitResult(ModuleConfig.fromSharedPreferences(local), checkId)) return false
            local.edit()
                .putString(KEY_TRANSIT_RESULT_CHECK_ID, checkId)
                .putString(KEY_TRANSIT_RESULT_STATUS, status.key)
                .putLong(KEY_TRANSIT_RESULT_TIME, timestamp)
                .apply()
        }
        return true
    }

    fun getTransitStandbyResult(): TransitStandbyResult? {
        val status = TransitStandbyStatus.fromKey(local.getString(KEY_TRANSIT_RESULT_STATUS, null)) ?: return null
        return TransitStandbyResult(
            checkId = local.getString(KEY_TRANSIT_RESULT_CHECK_ID, "") ?: "",
            status = status,
            time = local.getLong(KEY_TRANSIT_RESULT_TIME, 0L)
        )
    }

    fun getCardLayout(): CardLayout = CardLayout.fromKey(local.getString(KEY_CARD_LAYOUT, null))
    fun setCardLayout(layout: CardLayout) = local.edit().putString(KEY_CARD_LAYOUT, layout.key).apply()

    // Aliases are display names for this app only: local, never sent to tsmclient.
    fun getCardAliases(): CardAliases = CardAliases.fromJson(local.getString(KEY_CARD_ALIASES, null))

    /** Sets or, for a blank [alias], removes the alias of [cardKey]. Returns the stored alias. */
    fun setCardAlias(cardKey: String, alias: String?): String? = synchronized(configLock) {
        val updated = getCardAliases().with(cardKey, alias)
        local.edit().putString(KEY_CARD_ALIASES, updated.toJson()).apply()
        updated.of(cardKey)
    }

    /** Fingerprint of the launcher shortcuts last published, so unchanged ones are not re-sent. */
    fun getShortcutSignature(): String = local.getString(KEY_SHORTCUT_SIGNATURE, "") ?: ""
    fun setShortcutSignature(signature: String) = local.edit().putString(KEY_SHORTCUT_SIGNATURE, signature).apply()

    fun registerChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        local.registerOnSharedPreferenceChangeListener(listener)

    fun unregisterChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        local.unregisterOnSharedPreferenceChangeListener(listener)

    // Card snapshots never leave local MODE_PRIVATE storage.
    fun saveSyncedCards(json: String, versionName: String, timestamp: Long): Boolean =
        local.edit().putString(ModuleConfig.KEY_SYNCED_CARDS_JSON, json)
            .putString(ModuleConfig.KEY_TARGET_VERSION_NAME, versionName)
            .putLong(ModuleConfig.KEY_SYNCED_CARDS_TIME, timestamp).commit()

    fun getSyncedCards(): List<CardItem> =
        CardItem.listFromJson(local.getString(ModuleConfig.KEY_SYNCED_CARDS_JSON, null))
    fun getSyncedCardsTime(): Long = local.getLong(ModuleConfig.KEY_SYNCED_CARDS_TIME, 0L)
    fun getTargetVersionName(): String =
        local.getString(ModuleConfig.KEY_TARGET_VERSION_NAME, "") ?: ""
}
