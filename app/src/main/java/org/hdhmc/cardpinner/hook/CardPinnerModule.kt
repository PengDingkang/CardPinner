package org.hdhmc.cardpinner.hook

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import androidx.core.content.edit
import androidx.core.net.toUri
import org.hdhmc.cardpinner.BuildConfig
import org.hdhmc.cardpinner.art.CardArtCodec
import org.hdhmc.cardpinner.art.CardArtFiles
import org.hdhmc.cardpinner.config.EseSyncRequest
import org.hdhmc.cardpinner.config.EseSyncStatus
import org.hdhmc.cardpinner.config.HookConfig
import org.hdhmc.cardpinner.config.ModuleConfig
import org.hdhmc.cardpinner.config.ScenarioPin
import org.hdhmc.cardpinner.config.TransitRequest
import org.hdhmc.cardpinner.config.TransitStandbyStatus
import org.hdhmc.cardpinner.config.TransitTarget
import org.hdhmc.cardpinner.config.TriggerScenario
import org.hdhmc.cardpinner.model.CardItem
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedInterface.HookHandle
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.*
import java.io.File
import java.io.IOException
import java.lang.reflect.Executable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class CardPinnerModule : XposedModule() {
    companion object {
        const val HOOK_SWIPING_CTOR = "swiping_card_list_ctor"
        const val HOOK_SWIPING_BUILD = "swiping_card_list_build"
        const val HOOK_APP_ON_CREATE = "tsm_app_on_create"
        const val HOOK_NFC_MONITOR_SIMPLE = "nfc_monitor_simple_swipe"
        const val HOOK_CARD_FACE_BIND = "slide_view_bind_card"
        const val HOOK_CARD_FACE_LOAD = "slide_view_load_face"
        const val HOOK_SE_INIT = "se_init_cards"
        const val HOOK_SE_ACTIVATE = "se_activate_card"
        private const val TAG = "CardPinner"
        /** Glide downloads a face after the stack binds it; look for the cache entry later. */
        private const val ART_CAPTURE_DELAY_MS = 1500L
        private const val ART_RETRY_DELAY_MS = 3000L
        private const val ART_MAX_ATTEMPTS = 10
        /** Lines are written to tsmclient's cache at most this often, so a restarted process keeps them. */
        private const val LOG_FLUSH_DELAY_MS = 3000L
    }

    private var processName = ""
    private var targetClassLoader: ClassLoader? = null
    private var targetApkPath: String? = null
    private var targetDataDir: String? = null
    private var targetSplitDirs: List<String> = emptyList()
    private var targetDescriptors: TsmTargetDescriptors? = null
    @Volatile private var appContext: Context? = null
    @Volatile private var reflection: TsmReflectionCache? = null
    @Volatile private var cachedConfig = HookConfig()
    @Volatile private var lastSyncedJson = ""
    @Volatile private var lastHandledEseRequestId = ""
    @Volatile private var lastCardSyncRequestId = ""
    @Volatile private var lastLogRequestId = ""
    @Volatile private var undeterminedModeLogged = false
    @Volatile private var retiring = false
    @Volatile private var syncExecutor: ScheduledExecutorService? = newSyncExecutor()
    private val requestLock = Any()
    private var remotePrefs: SharedPreferences? = null
    private var prefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private val handles = HashMap<String, HookHandle>()
    private val providerUri = "content://${ModuleConfig.PROVIDER_AUTHORITY}".toUri()

    // Card faces. The swipe stack binds a card, then asks Glide for its face URL on the same
    // thread; the URL is kept per card key until its cache entry has been sent to the module.
    private val boundFaceCard = ThreadLocal<Any?>()
    private val faceUrls = ConcurrentHashMap<String, String>()
    private val faceAttempts = ConcurrentHashMap<String, Int>()
    private val sentFaceHashes = ConcurrentHashMap<String, String>()
    /** The module's stored face hashes from the last card sync; null until known. */
    @Volatile private var moduleFaceHashes: Map<String, String>? = null
    private val artJob = PendingJob()

    // Log export. Lines of this process, also kept in tsmclient's cache; see LogBuffer.
    private val logBuffer = LogBuffer()
    private val logFlush = PendingJob()
    @Volatile private var flushedLogVersion = -1L

    // Transit standby. While tsmclient's INIT_SE_CARDS handler runs on this thread, this holds the
    // selection it started, so only its automatic choice is blocked, and by one set of settings.
    private val seInitSelection = ThreadLocal<TransitSelection?>()
    /** Both transit standby hooks are installed in this generation. With one missing nothing is stopped. */
    @Volatile private var transitHooksReady = false
    /** Guards [requestedTransit] and the record in [TransitStandbyRules.HOOK_STATE_PREFS]. */
    private val transitLock = Any()
    /** The last selection this generation asked of tsmclient, until the request fails or times out. */
    private var requestedTransit: TransitRequest? = null
    /** The record of tsmclient's last automatic selection, read once from [TransitStandbyRules.HOOK_STATE_PREFS]. */
    @Volatile private var appliedTransitCache: AppliedTransit? = null
    @Volatile private var appliedTransitLoaded = false
    /** Results go out in order; an unchanged result is not sent again. */
    private val transitReports = LatestResultSender<TransitReport>()

    private data class TransitReport(val checkId: String, val status: TransitStandbyStatus)

    /** One automatic selection under [config], the settings it started with. */
    private class TransitSelection(val config: HookConfig) {
        /** Set once the selection kept a transit card from being activated. */
        var blocked = false
    }

    private fun newSyncExecutor(): ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "CardPinner-card-sync") }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        processName = param.processName
        bindPreferences()
    }

    /**
     * RemotePreferences is the only channel from the module app. Only the module can write it,
     * so the tsmclient process exposes no entry point that other apps could call.
     */
    private fun bindPreferences() {
        try {
            val prefs = getRemotePreferences(ModuleConfig.PREFS_NAME)
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
                if (!retiring) {
                    val config = ModuleConfig.fromSharedPreferences(prefs)
                    // One edit notifies once per key; log the settings once per change.
                    if (config != cachedConfig) detailLog { "Settings: ${describeSettings(config)}" }
                    cachedConfig = config
                    onConfigChanged()
                }
            }
            remotePrefs = prefs
            prefsListener = listener
            prefs.registerOnSharedPreferenceChangeListener(listener)
            val config = ModuleConfig.fromSharedPreferences(prefs)
            cachedConfig = config
            // A sync or log request made while this process was not running is stale; opening
            // the swipe page syncs anyway, and the export that asked has given up.
            lastCardSyncRequestId = config.cardSyncRequestId
            lastLogRequestId = config.logRequestId
        } catch (t: Throwable) {
            cachedConfig = HookConfig()
            report("RemotePreferences unavailable; pinning disabled", t)
        }
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (param.packageName != ModuleConfig.TARGET_PACKAGE || !param.isFirstPackage) return
        targetClassLoader = param.classLoader
        targetApkPath = param.applicationInfo.sourceDir
        targetDataDir = param.applicationInfo.dataDir
        targetSplitDirs = param.applicationInfo.splitSourceDirs?.toList().orEmpty()
        restoreLogFile()
        diag("Process started: process=$processName, pid=${Process.myPid()}, module=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        try {
            reflection = rebuildReflection(param.classLoader)
            val counts = installHooks(emptyList())
            transitHooksReady = handles.containsKey(HOOK_SE_INIT) && handles.containsKey(HOOK_SE_ACTIVATE)
            write(Log.INFO, "Package ready: installed=${counts.installed}, process=$processName")
            diag("Hooks: ${handles.keys.sorted().joinToString()}")
        } catch (t: Throwable) {
            report("Target reflection cache could not be initialized", t)
        }
    }

    private fun rebuildReflection(classLoader: ClassLoader, savedCacheJson: String? = null): TsmReflectionCache {
        val descriptors = DexKitResolver(
            classLoader, targetApkPath.orEmpty(), targetDataDir.orEmpty(), targetSplitDirs
        ) { priority, message, error ->
            // DEBUG lines are diagnostics (the symbol table): kept for exports, logged in detail mode.
            if (priority == Log.DEBUG) diag(message) else write(priority, message, error)
        }.resolve(savedCacheJson)
        targetDescriptors = descriptors
        return TsmReflectionCache(classLoader, descriptors).also { cache ->
            if (cache.missingFeatures.isNotEmpty()) {
                write(Log.WARN, "Optional target members unavailable: ${cache.missingFeatures.joinToString()}")
            }
        }
    }

    private fun hookDefinitions(): Map<String, Pair<Executable, Hooker>> {
        val cache = reflection ?: return emptyMap()
        val hooks = linkedMapOf<String, Pair<Executable, Hooker>>()
        cache.swipingConstructor?.let { constructor ->
            hooks[HOOK_SWIPING_CTOR] = constructor to Hooker { chain ->
                val result = chain.proceed()
                if (!retiring) {
                    val context = (chain.args[0] as? Context)?.applicationContext
                    val cards = chain.args[1] as? List<*>
                    if (context != null) {
                        appContext = context
                        if (cards != null) syncCardsAsync(context, cards)
                        // Cards are loaded here, so this also retries a request that found no card.
                        maybeApplyEseRequest()
                        reconcileTransitStandby()
                    }
                }
                result
            }
        }
        hooks[HOOK_SWIPING_BUILD] = cache.buildStack to Hooker { chain ->
            val result = chain.proceed()
            if (!retiring) {
                @Suppress("UNCHECKED_CAST")
                val list = chain.args[0] as? MutableList<Any>
                val mode = chain.args[1]
                val config = cachedConfig
                if (config.enabled && list != null && list.isNotEmpty() && mode != null) {
                    val info = cache.modeInfo(mode)
                    if (!info.determinate && !undeterminedModeLogged) {
                        undeterminedModeLogged = true
                        write(Log.WARN, "Swipe page launch context unreadable; keeping tsmclient's order")
                    }
                    val pin = ModuleConfig.resolvePinForEvent(
                        config, info.source, info.specificAid, info.island, info.determinate
                    )
                    // rotateCardToFirst also returns true when already first; tell the cases apart.
                    val outcome = when {
                        pin == null -> "kept"
                        cache.matches(list.first(), pin) -> "already first"
                        ModuleConfig.rotateCardToFirst(list) { cache.matches(it, pin) } -> "moved"
                        else -> "not in list"
                    }
                    detailLog {
                        "Swipe page: source=${info.source ?: "none"}, determinate=${info.determinate}, " +
                            "island=${info.island}, explicit=${info.specificAid}, cards=${list.size}, " +
                            "pin=${pinKind(pin)}, $outcome"
                    }
                } else {
                    detailLog { "Swipe page: enabled=${config.enabled}, cards=${list?.size ?: -1}, mode=${mode != null}, kept" }
                }
            }
            result
        }
        // Every process: a context lets this process answer a log export.
        cache.appOnCreate?.let { onCreate ->
            hooks[HOOK_APP_ON_CREATE] = onCreate to Hooker { chain ->
                val result = chain.proceed()
                if (!retiring) {
                    val context = (chain.thisObject as? Context)?.applicationContext
                    if (context != null) {
                        appContext = context
                        // Replays an eSE request made while tsmclient was not running (main process only).
                        maybeApplyEseRequest()
                        // Applies a transit standby change made while tsmclient was not running (main process only).
                        reconcileTransitStandby()
                    }
                }
                result
            }
        }
        cache.nfcSimpleSwipe?.let { method ->
            hooks[HOOK_NFC_MONITOR_SIMPLE] = method to Hooker { chain ->
                if (!retiring && appContext == null) appContext = (chain.thisObject as? Context)?.applicationContext
                val config = cachedConfig
                val nfcPin = config.pinFor(TriggerScenario.RF_ON)
                if (!retiring && config.enabled && config.skipIslandForBankCard &&
                    nfcPin.hasCard() && nfcPin.isSecure
                ) {
                    detailLog { "NFC tap: skipping the simple swipe delay for a pinned secure card" }
                    false
                } else {
                    detailLog { "NFC tap: simple swipe left to tsmclient, skipIsland=${config.skipIslandForBankCard}, pin=${pinKind(nfcPin)}" }
                    chain.proceed()
                }
            }
        }
        val bind = cache.cardFaceBind
        val load = cache.cardFaceLoad
        if (processName == ModuleConfig.TARGET_PACKAGE && bind != null && load != null && cache.cardFaces != null) {
            hooks[HOOK_CARD_FACE_BIND] = bind to Hooker { chain ->
                val card = chain.args[0]
                if (retiring || card == null) {
                    chain.proceed()
                } else {
                    boundFaceCard.set(card)
                    try {
                        chain.proceed()
                    } finally {
                        boundFaceCard.remove()
                    }
                }
            }
            hooks[HOOK_CARD_FACE_LOAD] = load to Hooker { chain ->
                val card = boundFaceCard.get()
                val url = chain.args[1] as? String
                if (!retiring && card != null && !url.isNullOrBlank()) onCardFaceRequested(card, url)
                chain.proceed()
            }
        }
        // InternalDaemonService runs in the main process; DaemonService in :daemon calls it.
        val standby = cache.transitStandby
        if (processName == ModuleConfig.TARGET_PACKAGE && standby != null) {
            hooks[HOOK_SE_INIT] = standby.init to Hooker { chain ->
                // One selection runs under the settings it started with. Without both hooks the
                // feature is off: the main screen shows it as unsupported, so nothing is stopped.
                val config = cachedConfig
                val binder = chain.thisObject
                if (retiring || !transitHooksReady || !ModuleConfig.stopsTransitStandby(config)) {
                    detailLog { "eSE selection: left to tsmclient, hooksReady=$transitHooksReady" }
                    val result = chain.proceed()
                    if (!retiring) {
                        // tsmclient chose by its own rules: record it, so no reselect is asked for again.
                        val context = contextFor(standby, binder)
                        recordAppliedTransit(context, TransitTarget.NATIVE, null)
                        // The settings may have changed while it ran.
                        reconcileTransitStandby(context)
                    }
                    result
                } else {
                    detailLog { "eSE selection: transit standby applies, check=${shortId(config.transitCheckId)}" }
                    val selection = TransitSelection(config)
                    seInitSelection.set(selection)
                    val result = try {
                        chain.proceed()
                    } finally {
                        seInitSelection.remove()
                    }
                    // tsmclient keeps a card that is already active instead of activating it again.
                    if (!retiring) afterAutomaticSelection(standby, binder, selection)
                    result
                }
            }
            hooks[HOOK_SE_ACTIVATE] = standby.activate to Hooker { chain ->
                val card = chain.args[0]
                val selection = seInitSelection.get()
                if (!retiring && selection != null && card != null &&
                    ModuleConfig.isTransitSelectionCurrent(selection.config, cachedConfig) &&
                    keepsTransitInactive(standby, chain.thisObject, card, selection.config)
                ) {
                    selection.blocked = true
                    detailLog { "Transit card kept inactive: a bank card is pinned for NFC taps" }
                    false
                } else chain.proceed()
            }
        }
        return hooks
    }

    private data class HookCounts(val replaced: Int, val installed: Int)

    private fun installHooks(oldHandles: List<HookHandle>): HookCounts {
        val definitions = hookDefinitions()
        var replaced = 0
        var installed = 0
        for (handle in oldHandles) {
            val id = handle.id
            val definition = definitions[id]
            if (definition == null || handle.executable != definition.first || handles.containsKey(id)) {
                handle.unhook()
                continue
            }
            try {
                handles[id!!] = handle.replaceHook(definition.second)
                replaced++
            } catch (t: Throwable) {
                handle.unhook()
                report("Could not replace hook $id; reinstalling", t)
            }
        }
        for ((id, definition) in definitions) {
            if (handles.containsKey(id)) continue
            try {
                handles[id] = hook(definition.first).setId(id)
                    .setExceptionMode(ExceptionMode.PROTECTIVE).intercept(definition.second)
                installed++
            } catch (t: Throwable) {
                report("Could not install hook $id", t)
            }
        }
        return HookCounts(replaced, installed)
    }

    @Synchronized
    override fun onHotReloading(param: HotReloadingParam): Boolean {
        detailLog { "Hot reload retiring: hooks=${handles.size}, process=$processName" }
        retiring = true
        try {
            syncExecutor?.shutdownNow()
            if (syncExecutor?.awaitTermination(1500, TimeUnit.MILLISECONDS) == false) {
                // Refuse retirement while an IPC call still owns an old-generation worker.
                resumeAfterRefusedReload()
                report("Hot reload refused: card sync worker is still running")
                return false
            }
        } catch (t: InterruptedException) {
            Thread.currentThread().interrupt()
            resumeAfterRefusedReload()
            report("Hot reload interrupted", t)
            return false
        }
        prefsListener?.let { listener ->
            remotePrefs?.unregisterOnSharedPreferenceChangeListener(listener)
        }
        param.setSavedInstanceState(hashMapOf<String, Any?>(
            "classLoader" to targetClassLoader,
            "appContext" to appContext,
            "lastSyncedJson" to lastSyncedJson,
            "lastHandledEseRequestId" to lastHandledEseRequestId,
            "faceUrls" to HashMap(faceUrls),
            "apkPath" to targetApkPath,
            "dataDir" to targetDataDir,
            "splitSourceDirs" to targetSplitDirs.toTypedArray(),
            "dexkitCacheJson" to targetDescriptors?.toJson(),
            "logLines" to ArrayList(logBuffer.snapshot())
        ))
        remotePrefs = null
        prefsListener = null
        syncExecutor = null
        reflection = null
        targetClassLoader = null
        targetApkPath = null
        targetDataDir = null
        targetSplitDirs = emptyList()
        targetDescriptors = null
        appContext = null
        cachedConfig = HookConfig()
        handles.clear()
        transitHooksReady = false
        detailLog { "Hot reload retirement ready: process=$processName" }
        return true
    }

    /**
     * Keeps this generation running after it refused to retire. The preference listener ignored
     * changes while retiring, so the settings are read again first. shutdownNow() dropped queued
     * work, including a delayed face job that would otherwise stay marked as pending forever,
     * so every idempotent entry point is queued again on the new executor, from the new settings.
     */
    private fun resumeAfterRefusedReload() {
        syncExecutor = newSyncExecutor()
        retiring = false
        remotePrefs?.let { prefs ->
            try {
                cachedConfig = ModuleConfig.fromSharedPreferences(prefs)
            } catch (t: Throwable) {
                report("Could not read the settings again after a refused reload", t)
            }
        }
        artJob.reset()
        if (faceUrls.isNotEmpty()) scheduleArtJob(0)
        logFlush.reset()
        scheduleLogFlush()
        synchronized(requestLock) { lastCardSyncRequestId = "" }
        // A queued INIT_SE_CARDS request may have been dropped; ask again if still needed.
        synchronized(transitLock) { requestedTransit = null }
        onConfigChanged()
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        processName = param.processName
        val state = param.savedInstanceState as? Map<*, *>
        // The old generation's lines come first, so the export reads in order.
        (state?.get("logLines") as? List<*>)?.filterIsInstance<String>()?.let { logBuffer.restore(it) }
        targetClassLoader = state?.get("classLoader") as? ClassLoader
        appContext = state?.get("appContext") as? Context
        targetApkPath = state?.get("apkPath") as? String ?: appContext?.applicationInfo?.sourceDir
        targetDataDir = state?.get("dataDir") as? String ?: appContext?.applicationInfo?.dataDir
        targetSplitDirs = (state?.get("splitSourceDirs") as? Array<*>)?.filterIsInstance<String>()
            ?: appContext?.applicationInfo?.splitSourceDirs?.toList().orEmpty()
        val savedCacheJson = state?.get("dexkitCacheJson") as? String
        lastSyncedJson = state?.get("lastSyncedJson") as? String ?: ""
        lastHandledEseRequestId = state?.get("lastHandledEseRequestId") as? String ?: ""
        (state?.get("faceUrls") as? Map<*, *>)?.forEach { (key, url) ->
            if (key is String && url is String) faceUrls[key] = url
        }
        retiring = false
        syncExecutor = newSyncExecutor()
        bindPreferences()
        try {
            reflection = targetClassLoader?.let { rebuildReflection(it, savedCacheJson) }
        } catch (t: Throwable) {
            report("Could not rebuild reflection cache after reload", t)
        }
        val counts = installHooks(param.oldHookHandles)
        transitHooksReady = handles.containsKey(HOOK_SE_INIT) && handles.containsKey(HOOK_SE_ACTIVATE)
        // Picks up an eSE request that arrived while the old generation was retiring.
        maybeApplyEseRequest()
        // Asks for a selection only when the recorded state differs from the settings.
        reconcileTransitStandby()
        // Faces recorded by the old generation; the new one may not have sent them yet.
        if (faceUrls.isNotEmpty()) scheduleArtJob(ART_CAPTURE_DELAY_MS)
        write(Log.INFO, "Hot reload complete: replaced=${counts.replaced}, installed=${counts.installed}, process=$processName")
        diag("Hooks: ${handles.keys.sorted().joinToString()}")
    }

    private fun onConfigChanged() {
        // Every hooked process answers a log export; the rest is the main process's work.
        maybeSendLogs(cachedConfig)
        if (processName != ModuleConfig.TARGET_PACKAGE) return
        maybeSyncRequestedCards(cachedConfig)
        maybeApplyEseRequest()
        reconcileTransitStandby()
    }

    /**
     * Asks tsmclient to select its eSE card again when the transit state the settings ask for
     * differs from the one its last automatic selection left behind. That state is recorded in
     * tsmclient's data, so a change made while tsmclient was not running, or before its main
     * process had a context, is applied once it is ready, and nothing is asked when it matches.
     * Turning standby on stops the waiting transit card; turning it off restores tsmclient's
     * own default. When the state matches, a result the module app has not accepted yet is
     * sent again. Runs on events (settings, start, swipe page, reload, end of a selection),
     * never on a timer. [fallback] is used while this process has no application context.
     */
    private fun reconcileTransitStandby(fallback: Context? = null) {
        if (processName != ModuleConfig.TARGET_PACKAGE || retiring) return
        val context = appContext ?: fallback ?: return
        val config = cachedConfig
        val target = ModuleConfig.transitTarget(config)
        val standby = reflection?.transitStandby
        if (standby == null || !transitHooksReady) {
            // This version cannot do it; the main screen says so while standby applies. The record
            // asks for a new selection once it can, so the old result is not taken as current then.
            if (target.stops) {
                markTransitRecheck(context)
                reportTransitStandby(context, config.transitCheckId, TransitStandbyStatus.UNSUPPORTED)
            }
            return
        }
        val now = SystemClock.elapsedRealtime()
        val (applied, request) = synchronized(transitLock) {
            val applied = appliedTransit(context)
            val due = ModuleConfig.shouldRequestTransitReselect(
                target, applied?.target, requestedTransit, now, recheck = applied?.recheck == true
            )
            applied to (if (due) TransitRequest(target, now).also { requestedTransit = it } else null)
        }
        if (request != null) {
            detailLog { "Transit reselect asked: stops=${target.stops}, check=${shortId(target.checkId)}, recheck=${applied?.recheck == true}" }
            submit { requestReselect(standby, context, request) }
            return
        }
        TransitStandbyRules.undeliveredResult(target, applied)?.let { reportTransitStandby(context, target.checkId, it) }
    }

    /** Sends INIT_SE_CARDS for [request]. When that fails nothing was asked, so the next check asks again. */
    private fun requestReselect(standby: TsmReflectionCache.TransitStandby, context: Context, request: TransitRequest) {
        try {
            standby.reinitialize(context)
        } catch (t: Throwable) {
            synchronized(transitLock) { if (requestedTransit === request) requestedTransit = null }
            report("Could not ask tsmclient to select its eSE card: ${describeError(t)}")
            if (request.target.stops) reportTransitStandby(context, request.target.checkId, TransitStandbyStatus.FAILED)
        }
    }

    private fun hookState(context: Context): SharedPreferences =
        context.getSharedPreferences(TransitStandbyRules.HOOK_STATE_PREFS, Context.MODE_PRIVATE)

    /** The record of tsmclient's last automatic selection, or null when none was recorded. */
    private fun appliedTransit(context: Context): AppliedTransit? = synchronized(transitLock) {
        if (!appliedTransitLoaded) {
            appliedTransitCache = try {
                val prefs = hookState(context)
                if (!prefs.contains(TransitStandbyRules.KEY_APPLIED_STOPS)) null else AppliedTransit(
                    TransitTarget(
                        prefs.getBoolean(TransitStandbyRules.KEY_APPLIED_STOPS, false),
                        prefs.getString(TransitStandbyRules.KEY_APPLIED_CHECK_ID, "") ?: ""
                    ),
                    TransitStandbyStatus.fromKey(prefs.getString(TransitStandbyRules.KEY_RESULT_STATUS, null)),
                    prefs.getBoolean(TransitStandbyRules.KEY_RESULT_DELIVERED, false),
                    prefs.getBoolean(TransitStandbyRules.KEY_RECHECK, false)
                )
            } catch (t: RuntimeException) {
                report("Could not read the transit standby state: ${describeError(t)}")
                null
            }
            appliedTransitLoaded = true
        }
        appliedTransitCache
    }

    /** Records that tsmclient's automatic selection left [target] behind and found [result]. Written only when it changes. */
    private fun recordAppliedTransit(context: Context?, target: TransitTarget, result: TransitStandbyStatus?) {
        if (context == null) return
        synchronized(transitLock) {
            val old = appliedTransit(context)
            val next = TransitStandbyRules.recordSelection(old, target, result)
            if (next != old) storeAppliedTransit(context, next)
        }
    }

    /** Marks [report] as accepted by the module app while it is still the recorded result. */
    private fun markTransitResultDelivered(context: Context, report: TransitReport) {
        synchronized(transitLock) {
            val next = TransitStandbyRules.markDelivered(appliedTransit(context), report.checkId, report.status) ?: return
            storeAppliedTransit(context, next)
        }
    }

    /** Asks for a new selection once standby can be applied again; see [AppliedTransit.recheck]. */
    private fun markTransitRecheck(context: Context) {
        synchronized(transitLock) {
            val next = TransitStandbyRules.needingRecheck(appliedTransit(context)) ?: return
            storeAppliedTransit(context, next)
        }
    }

    private fun storeAppliedTransit(context: Context, applied: AppliedTransit) {
        appliedTransitCache = applied
        detailLog {
            "Transit record: stops=${applied.target.stops}, check=${shortId(applied.target.checkId)}, " +
                "result=${applied.result?.key ?: "none"}, delivered=${applied.delivered}, recheck=${applied.recheck}"
        }
        try {
            hookState(context).edit {
                putBoolean(TransitStandbyRules.KEY_APPLIED_STOPS, applied.target.stops)
                putString(TransitStandbyRules.KEY_APPLIED_CHECK_ID, applied.target.checkId)
                val result = applied.result
                if (result == null) remove(TransitStandbyRules.KEY_RESULT_STATUS)
                else putString(TransitStandbyRules.KEY_RESULT_STATUS, result.key)
                putBoolean(TransitStandbyRules.KEY_RESULT_DELIVERED, applied.delivered)
                putBoolean(TransitStandbyRules.KEY_RECHECK, applied.recheck)
            }
        } catch (t: RuntimeException) {
            report("Could not record the transit standby state: ${describeError(t)}")
        }
    }

    private fun contextFor(standby: TsmReflectionCache.TransitStandby, binder: Any?): Context? =
        binder?.let { standby.contextOf(it) } ?: appContext

    /** tsmclient's station entry record, read the way tsmclient reads it. */
    private fun stationEntry(context: Context): StationEntry {
        val prefs = try {
            context.getSharedPreferences(TransitStandbyRules.TSM_PREFS, Context.MODE_PRIVATE)
        } catch (_: RuntimeException) {
            return StationEntry.Unreadable
        }
        return TransitStandbyRules.stationEntry(
            { prefs.getString(TransitStandbyRules.KEY_ENTER_AID, null) },
            { prefs.getLong(TransitStandbyRules.KEY_ENTER_MILLIS, -1L) },
            System.currentTimeMillis()
        )
    }

    /**
     * Whether the card NFC taps pin under [config] still exists in tsmclient and still needs
     * verification. Stored pins are never trusted for this: a removed bank card must not keep
     * transit cards stopped. The card is identified by the sorting rule, card ID first, since
     * tsmclient's lookup by AID may return another card that shares the AID.
     */
    private fun pinnedCardNeedsVerification(
        standby: TsmReflectionCache.TransitStandby, context: Context, config: HookConfig
    ): Boolean {
        val cache = reflection ?: return false
        val pin = config.pinFor(TriggerScenario.RF_ON)
        val aid = pin.cardAid.ifBlank { pin.cardId }
        val card = TransitStandbyRules.findPinnedCard(
            byAid = { aid.takeIf { it.isNotBlank() }?.let { standby.card(context, it) } },
            all = { cache.cardLister?.all(context) },
            matches = { cache.matches(it, pin) }
        ) ?: return false
        return standby.isSecureCard(card)
    }

    /** Whether the automatic selection running under [selection] must not activate [card]. Errors keep its choice. */
    private fun keepsTransitInactive(
        standby: TsmReflectionCache.TransitStandby, binder: Any?, card: Any, selection: HookConfig
    ): Boolean = try {
        val context = contextFor(standby, binder)
        context != null && pinnedCardNeedsVerification(standby, context, selection) && TransitStandbyRules.mustStayInactive(
            standby.aidOf(card), standby.isTransit(card), standby.isSecureCard(card), stationEntry(context)
        )
    } catch (t: Throwable) {
        report("Transit standby check failed: ${describeError(t)}")
        false
    }

    /**
     * After tsmclient's automatic selection: checks the active card while the settings it started
     * under still apply, records what the selection left behind, then checks the settings again.
     * The result reaches the module app from that check, as a recorded result it has not
     * accepted yet. When the settings changed meanwhile nothing more is stopped or reported, but
     * an activation it blocked still left the transit card inactive; recording that lets the
     * check ask for a selection under the new settings.
     */
    private fun afterAutomaticSelection(standby: TsmReflectionCache.TransitStandby, binder: Any?, selection: TransitSelection) {
        val context = contextFor(standby, binder)
        val status = checkAfterSelection(standby, binder, context, selection.config)
        detailLog { "eSE selection done: result=${status?.key ?: "settings changed"}, blocked=${selection.blocked}" }
        val target = ModuleConfig.transitTarget(selection.config)
        recordAppliedTransit(context, TransitStandbyRules.leftBehind(target, status, selection.blocked), status)
        reconcileTransitStandby(context)
    }

    /**
     * Checks the card tsmclient left active and stops it when it is a transit card that must not
     * wait in the eSE. Returns what was found, or null when the settings changed meanwhile.
     */
    private fun checkAfterSelection(
        standby: TsmReflectionCache.TransitStandby, binder: Any?, context: Context?, selection: HookConfig
    ): TransitStandbyStatus? {
        fun current() = ModuleConfig.isTransitSelectionCurrent(selection, cachedConfig)
        if (!current()) return null
        if (binder == null || context == null) return TransitStandbyStatus.FAILED
        return try {
            if (!pinnedCardNeedsVerification(standby, context, selection)) return TransitStandbyStatus.PIN_UNAVAILABLE
            val aid = TransitStandbyRules.activeAid(
                Settings.Secure.getString(context.contentResolver, TransitStandbyRules.ACTIVATE_RECORD_KEY)
            ) ?: return TransitStandbyStatus.INACTIVE
            // An active card that tsmclient cannot look up might be a transit card.
            val card = standby.card(context, aid) ?: return TransitStandbyStatus.FAILED
            when (TransitStandbyRules.afterSelection(aid, standby.isTransit(card), standby.isSecureCard(card), stationEntry(context))) {
                AfterSelection.NO_TRANSIT -> TransitStandbyStatus.INACTIVE
                AfterSelection.KEEP_ENTERED -> TransitStandbyStatus.ENTERED_KEPT
                AfterSelection.ENTRY_UNREADABLE -> TransitStandbyStatus.ENTRY_UNREADABLE
                AfterSelection.DEACTIVATE -> when {
                    // Turned off or another card pinned while checking: leave the card to the change.
                    !current() -> null
                    standby.deactivate(binder, context) -> {
                        detailLog { "Standby transit card deactivated" }
                        TransitStandbyStatus.INACTIVE
                    }
                    else -> TransitStandbyStatus.FAILED
                }
            }
        } catch (t: Throwable) {
            report("Transit standby check failed: ${describeError(t)}")
            TransitStandbyStatus.FAILED
        }
    }

    /**
     * Sends [status] for [checkId], the check of the settings it is about. Results go out in
     * order; one equal to the last result sent is skipped, so a selection does not start the
     * module app every time. The module drops a result whose check is no longer current. Once
     * the module app has a selection's result, its record says so and it is not sent again.
     */
    private fun reportTransitStandby(context: Context, checkId: String, status: TransitStandbyStatus) {
        if (retiring) return
        transitReports.offer(::submit, TransitReport(checkId, status), send = { pending ->
            when (pending.status) {
                TransitStandbyStatus.INACTIVE, TransitStandbyStatus.ENTERED_KEPT, TransitStandbyStatus.PIN_UNAVAILABLE ->
                    detailLog { "Transit standby: status=${pending.status.key}" }
                else -> write(Log.WARN, "Transit standby: status=${pending.status.key}")
            }
            try {
                val extras = Bundle().apply { putString(ModuleConfig.EXTRA_TRANSIT_STATUS, pending.status.key) }
                context.contentResolver.call(providerUri, ModuleConfig.METHOD_REPORT_TRANSIT_STANDBY, pending.checkId, extras)
                    ?.getBoolean("ok", false) == true
            } catch (t: RuntimeException) {
                report("Could not report transit standby: ${describeError(t)}")
                false
            }
        }, onDelivered = { delivered -> markTransitResultDelivered(context, delivered) })
    }

    private fun maybeSyncRequestedCards(config: HookConfig) {
        val context = appContext ?: return
        val requestId = config.cardSyncRequestId
        synchronized(requestLock) {
            if (requestId.isBlank() || requestId == lastCardSyncRequestId) return
            lastCardSyncRequestId = requestId
        }
        submit {
            val lister = reflection?.cardLister
            if (lister == null) {
                report("Manual card sync is unavailable for this tsmclient version")
                return@submit
            }
            val cards = lister.all(context) ?: return@submit
            syncCardsNow(context, cards, force = true)
        }
    }

    /** Only tsmclient's main process changes the eSE default, one request at a time. */
    private fun maybeApplyEseRequest() {
        if (processName != ModuleConfig.TARGET_PACKAGE || retiring) return
        val context = appContext ?: return
        val request = cachedConfig.eseSyncRequest
        if (!request.isPending() || request.id == lastHandledEseRequestId) return
        submit { applyEseRequest(context, request) }
    }

    private fun applyEseRequest(context: Context, request: EseSyncRequest) {
        if (request.id == lastHandledEseRequestId) return
        if (!context.getSystemService(UserManager::class.java).isUserUnlocked) return
        val config = cachedConfig
        // Act only on the request the module still asks for. A newer change triggers again.
        if (config.eseSyncRequest != request || !ModuleConfig.isEseRequestCurrent(config)) return
        val status = try {
            syncEseDefault(context, request) ?: return
        } catch (t: Throwable) {
            report("eSE default sync failed: ${describeError(t)}")
            EseSyncStatus.FAILED
        }
        // A missing card is retried in this process (e.g. once the swipe page loads the cards);
        // other outcomes are not retried until the next tsmclient start.
        if (status != EseSyncStatus.CARD_MISSING) lastHandledEseRequestId = request.id
        val reported = try {
            val extras = Bundle().apply { putString(ModuleConfig.EXTRA_ESE_STATUS, status.key) }
            context.contentResolver.call(providerUri, ModuleConfig.METHOD_REPORT_ESE_SYNC, request.id, extras)
                ?.getBoolean("ok", false) == true
        } catch (t: RuntimeException) {
            report("Could not report eSE default sync: ${describeError(t)}")
            false
        }
        // Success is routine; any other outcome is worth a line in release builds too.
        if (status == EseSyncStatus.APPLIED && reported) {
            detailLog { "eSE default sync: status=${status.key}, reported=true" }
        } else {
            write(Log.WARN, "eSE default sync: status=${status.key}, reported=$reported")
        }
    }

    /** Returns null when nothing was attempted, so the request stays eligible for a retry. */
    private fun syncEseDefault(context: Context, request: EseSyncRequest): EseSyncStatus? {
        val cache = reflection ?: return null
        val ese = cache.eseDefault ?: return EseSyncStatus.UNSUPPORTED
        return EseDefaultSteps.run(
            findCard = { ese.card(context, request.aid) },
            isNonSecure = ese::isNonSecure,
            // The user may turn sync off or pin a bank card while the lookup runs.
            stillWanted = {
                val config = cachedConfig
                !retiring && config.eseSyncRequest == request && ModuleConfig.isEseRequestCurrent(config)
            },
            saveDefault = { card ->
                val prefs = context.getSharedPreferences("pref_com_miui_tsmclient", Context.MODE_PRIVATE)
                val saved = prefs.edit().putString("key_rf_default_card_aid", "${request.aid}&${ese.groupId(card)}&1&0").commit()
                saved
            },
            activate = { card -> ese.activate(context, card) }
        )
    }

    private fun submit(task: () -> Unit) {
        if (retiring) return
        try {
            syncExecutor?.execute {
                if (!retiring) try {
                    task()
                } catch (t: Throwable) {
                    report("Card sync task failed: ${describeError(t)}")
                }
            }
        } catch (_: RejectedExecutionException) {
            // A reload may retire the executor between the check and execute.
        }
    }

    private fun syncCardsAsync(context: Context, cards: List<*>) {
        val snapshot = cards.toList()
        submit { syncCardsNow(context, snapshot, force = false) }
    }

    private fun syncCardsNow(context: Context, cards: List<*>, force: Boolean) {
        if (retiring || !context.getSystemService(UserManager::class.java).isUserUnlocked) return
        val extractor = reflection?.extractor ?: return
        var failures = 0
        var firstError: Throwable? = null
        val items = cards.mapNotNull { card ->
            try {
                extractor.extract(card)
            } catch (e: Exception) {
                failures++
                if (firstError == null) firstError = e
                null
            } catch (e: LinkageError) {
                failures++
                if (firstError == null) firstError = e
                null
            }
        }
        if (failures > 0) {
            report("Card extraction failed: failed=$failures, total=${cards.size}, error=${describeError(firstError)}")
        }
        // A card that failed to extract would look removed; keep the last snapshot until all succeed.
        if (!ModuleConfig.shouldReplaceSnapshot(failures)) return
        val json = CardItem.listToJson(items)
        if (!force && json == lastSyncedJson) return
        val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
        val extras = Bundle().apply { putString("version_name", version) }
        if (retiring) return
        val result = context.contentResolver.call(providerUri, ModuleConfig.METHOD_SYNC_CARDS, json, extras)
        // Failed provider calls must remain eligible for retry.
        if (result?.getBoolean("ok", false) == true) {
            lastSyncedJson = json
            detailLog { "Synced cards: count=${items.size}, version=$version" }
            readModuleFaceHashes(result)?.let { hashes ->
                moduleFaceHashes = hashes
                // The module may have dropped faces of removed cards; resend any still shown.
                if (faceUrls.isNotEmpty()) scheduleArtJob(0)
            }
        }
    }

    private fun readModuleFaceHashes(result: Bundle): Map<String, String>? {
        val keys = result.getStringArray(ModuleConfig.EXTRA_ART_KEYS) ?: return null
        val hashes = result.getStringArray(ModuleConfig.EXTRA_ART_HASHES) ?: return null
        if (keys.size != hashes.size) return null
        return keys.indices.associate { keys[it] to hashes[it] }
    }

    /** Main thread, once per card face the swipe stack binds. Only records; work is deferred. */
    private fun onCardFaceRequested(card: Any, url: String) {
        val key = runCatching { reflection?.cardKey(card) }.getOrNull() ?: return
        if (faceUrls.put(key, url) != url) faceAttempts.remove(key)
        scheduleArtJob(ART_CAPTURE_DELAY_MS)
    }

    private fun scheduleArtJob(delayMs: Long) {
        if (retiring || processName != ModuleConfig.TARGET_PACKAGE) return
        artJob.schedule(syncExecutor, delayMs) {
            if (!retiring) try {
                runArtJob()
            } catch (t: Throwable) {
                report("Card face sync failed: ${describeError(t)}")
            }
        }
    }

    /**
     * Sends each recorded card face whose cached image differs from what the module stores.
     * Faces not cached yet are retried a few times while Glide finishes downloading them.
     */
    private fun runArtJob() {
        val context = appContext ?: return
        if (!context.getSystemService(UserManager::class.java).isUserUnlocked) return
        val faces = reflection?.cardFaces ?: return
        var waiting = false
        var sent = 0
        for ((cardKey, url) in faceUrls.entries.toList()) {
            if (retiring) return
            val file = runCatching { faces.cacheFile(context.cacheDir, url) }.getOrNull()
            if (file == null) {
                faceUrls.remove(cardKey, url)
                continue
            }
            if (!file.isFile) {
                val attempts = faceAttempts.merge(cardKey, 1) { old, add -> old + add } ?: 1
                if (attempts < ART_MAX_ATTEMPTS) waiting = true
                continue
            }
            faceAttempts.remove(cardKey)
            val raw = readBounded(file) ?: continue
            val hash = CardArtFiles.sha256Hex(raw)
            if (!CardArtFiles.needsUpload(moduleFaceHashes, sentFaceHashes, cardKey, hash)) continue
            val encoded = CardArtCodec.encodeForTransfer(raw) ?: continue
            if (putCardFace(context, cardKey, hash, encoded)) {
                sentFaceHashes[cardKey] = hash
                moduleFaceHashes = moduleFaceHashes?.plus(cardKey to hash)
                sent++
            }
        }
        if (sent > 0) detailLog { "Card faces sent: count=$sent" }
        if (waiting) scheduleArtJob(ART_RETRY_DELAY_MS)
    }

    private fun readBounded(file: File): ByteArray? {
        val length = file.length()
        if (length <= 0 || length > CardArtFiles.MAX_SOURCE_BYTES) return null
        return runCatching { file.readBytes() }.getOrNull()
    }

    private fun putCardFace(context: Context, cardKey: String, hash: String, bytes: ByteArray): Boolean = try {
        val extras = Bundle().apply {
            putString(ModuleConfig.EXTRA_ART_HASH, hash)
            putByteArray(ModuleConfig.EXTRA_ART_BYTES, bytes)
        }
        context.contentResolver.call(providerUri, ModuleConfig.METHOD_PUT_CARD_ART, cardKey, extras)
            ?.getBoolean("ok", false) == true
    } catch (t: RuntimeException) {
        report("Could not send card face: ${describeError(t)}")
        false
    }

    /**
     * Per-event detail: what each swipe page, NFC tap and eSE selection decided. Kept only in
     * debug builds and while detail logging is on, when it also goes to the LSPosed module log.
     * The message is built only then.
     */
    private inline fun detailLog(message: () -> String) {
        if (BuildConfig.DEBUG || cachedConfig.verboseLogging) {
            val text = message()
            log(Log.INFO, TAG, text)
            record('V', text)
        }
    }

    /** Once-per-start facts for compatibility reports: always kept for the export, logged in detail mode. */
    private fun diag(message: String) {
        if (BuildConfig.DEBUG || cachedConfig.verboseLogging) log(Log.INFO, TAG, message)
        record('D', message)
    }

    /** INFO and WARN lines: the LSPosed module log and the export. */
    private fun write(priority: Int, message: String, error: Throwable? = null) {
        log(priority, TAG, message, error)
        record(if (priority >= Log.WARN) 'W' else 'I', message, error)
    }

    private fun report(message: String, error: Throwable? = null) = write(Log.WARN, message, error)

    /** Adds a line for the export. An error adds its causes and frames, without data-bearing messages. */
    private fun record(level: Char, message: String, error: Throwable? = null) {
        val now = System.currentTimeMillis()
        logBuffer.add(LogBuffer.line(now, level, message))
        error?.let { e -> logBuffer.add(describeErrorForExport(e).joinToString("\n") { "    $it" }) }
        scheduleLogFlush()
    }

    private fun logFile(): File? {
        val dir = targetDataDir ?: return null
        // The main process and :daemon each keep their own file.
        return File(dir, "cache/card_pinner_log_${processName.substringAfter(':', "main")}.txt")
    }

    /** Puts what an earlier process of this kind left in tsmclient's cache before this process's lines. */
    private fun restoreLogFile() {
        val file = logFile() ?: return
        val older = try {
            if (file.isFile) file.readLines() else emptyList()
        } catch (_: IOException) {
            emptyList()
        } catch (_: SecurityException) {
            emptyList()
        }
        if (older.isNotEmpty()) logBuffer.restore(older)
    }

    private fun scheduleLogFlush() {
        if (retiring || targetDataDir == null) return
        logFlush.schedule(syncExecutor, LOG_FLUSH_DELAY_MS) { flushLogs() }
    }

    /** Writes the lines to tsmclient's cache, so a process the system restarts still has them. */
    private fun flushLogs() {
        val file = logFile() ?: return
        val version = logBuffer.version
        if (version == flushedLogVersion) return
        val text = logBuffer.text()
        try {
            file.parentFile?.mkdirs()
            val temp = File(file.parentFile, "${file.name}.tmp")
            temp.writeText(text)
            if (temp.renameTo(file)) flushedLogVersion = version else temp.delete()
        } catch (_: IOException) {
            // Storage unavailable (e.g. before the first unlock): the lines stay in memory.
        } catch (_: SecurityException) {
        }
    }

    /** Sends this process's lines when the module app exports logs. Any process with a context answers. */
    private fun maybeSendLogs(config: HookConfig) {
        val requestId = config.logRequestId
        synchronized(requestLock) {
            if (requestId.isBlank() || requestId == lastLogRequestId) return
            lastLogRequestId = requestId
        }
        val context = appContext ?: currentApplication() ?: return
        submit {
            val extras = Bundle().apply {
                putString(ModuleConfig.EXTRA_LOG_PROCESS, processName)
                putInt(ModuleConfig.EXTRA_LOG_PID, Process.myPid())
                putString(ModuleConfig.EXTRA_LOG_TEXT, logBuffer.text())
            }
            try {
                context.contentResolver.call(providerUri, ModuleConfig.METHOD_PUT_LOGS, requestId, extras)
            } catch (t: RuntimeException) {
                report("Could not send logs: ${describeError(t)}")
            }
        }
    }

    /**
     * The process's Application, for a process no hook has seen a context in yet: one that was
     * already running when the module was loaded by a hot reload. Null when it cannot be read.
     * Reflection on the framework is deliberate here: this runs inside tsmclient, only for a log
     * export, and the export simply lacks this process's lines when it fails.
     */
    @SuppressLint("PrivateApi")
    private fun currentApplication(): Context? = try {
        (Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as? Context)
            ?.also { if (!retiring && appContext == null) appContext = it }
    } catch (_: ReflectiveOperationException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    private fun pinKind(pin: ScenarioPin?): String = when {
        pin == null || !pin.hasCard() -> "none"
        pin.isSecure -> "secure"
        else -> "non-secure"
    }

    /** The settings as switches and the kind of card each entry pins; no card data. */
    private fun describeSettings(config: HookConfig): String =
        "enabled=${config.enabled}, perEntry=${config.perEntryPins}, " +
            "pins=${TriggerScenario.entries.joinToString("/") { pinKind(config.pinFor(it)) }}, " +
            "skipIsland=${config.skipIslandForBankCard}, stopTransit=${config.stopTransitForBankCard}, " +
            "syncEse=${config.syncEseForNonSecure}, check=${shortId(config.transitCheckId)}, detail=${config.verboseLogging}"
}
