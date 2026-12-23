package org.hdhmc.cardpinner

import android.content.SharedPreferences
import org.hdhmc.cardpinner.art.CardArtFiles
import org.hdhmc.cardpinner.config.EseSyncRequest
import org.hdhmc.cardpinner.config.EseSyncStatus
import org.hdhmc.cardpinner.config.HookConfig
import org.hdhmc.cardpinner.config.ModuleConfig
import org.hdhmc.cardpinner.config.ScenarioPin
import org.hdhmc.cardpinner.config.TransitRequest
import org.hdhmc.cardpinner.config.TransitStandbyNotice
import org.hdhmc.cardpinner.config.TransitStandbyResult
import org.hdhmc.cardpinner.config.TransitStandbyStatus
import org.hdhmc.cardpinner.config.TransitTarget
import org.hdhmc.cardpinner.config.TriggerScenario
import org.hdhmc.cardpinner.model.CardItem
import org.hdhmc.cardpinner.feedback.FeedbackReport
import org.hdhmc.cardpinner.feedback.LogCollector
import org.hdhmc.cardpinner.feedback.LogScrubber
import org.hdhmc.cardpinner.feedback.ProcessLog
import org.hdhmc.cardpinner.feedback.ReportInput
import org.hdhmc.cardpinner.hook.AfterSelection
import org.hdhmc.cardpinner.hook.AppliedTransit
import org.hdhmc.cardpinner.hook.EseDefaultSteps
import org.hdhmc.cardpinner.hook.LatestResultSender
import org.hdhmc.cardpinner.hook.LogBuffer
import org.hdhmc.cardpinner.hook.ModeInfo
import org.hdhmc.cardpinner.hook.DexKitResolver
import org.hdhmc.cardpinner.hook.PendingJob
import org.hdhmc.cardpinner.hook.StationEntry
import org.hdhmc.cardpinner.hook.TransitStandbyRules
import org.hdhmc.cardpinner.hook.TsmDescriptorReflection
import org.hdhmc.cardpinner.hook.TsmReflectionCache
import org.hdhmc.cardpinner.hook.TsmTargetDescriptors
import org.hdhmc.cardpinner.hook.describeError
import org.hdhmc.cardpinner.hook.describeErrorForExport
import org.hdhmc.cardpinner.hook.parseModeInfoFromDescription
import org.hdhmc.cardpinner.hook.shortId
import org.hdhmc.cardpinner.shortcut.ShortcutCalls
import org.hdhmc.cardpinner.shortcut.ShortcutPlan
import com.miui.tsmclient.entity.CardInfo
import com.miui.tsmclient.entity.TestDerivedStackItem
import com.miui.tsmclient.entity.TestPageMode
import com.miui.tsmclient.entity.TestPlaceholderItem
import com.miui.tsmclient.entity.TestStackItem
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.io.File
import java.nio.file.Files
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ModuleLogicTest {

    /** Every resolution names its source in one DEBUG diagnostic, which the module keeps for log exports. */
    private fun assertCacheLog(messages: List<String>, source: String) {
        assertTrue(messages.toString(), messages.single().contains(source))
    }

    private val descriptors = TsmTargetDescriptors(
        apkPath = "/data/app/tsm/base.apk", apkLastModified = 1234L, apkLength = 5678L,
        buildStackMethod = "buildStackItemListByEventSource",
        daemonDefaultClass = "com.miui.tsmclient.service.DaemonService",
        daemonDefaultMethod = "setDefault", daemonDefaultParamCount = 4,
        nfcSimpleSwipeClass = "com.miui.tsmclient.service.NfcEventMonitorService",
        nfcSimpleSwipeMethod = "simpleSwipe", modeClass = "com.miui.tsmclient.entity.SwitchCardPageMode",
        modeEventSourceField = "source", modeAidField = "aid", modeIsIslandMethod = "isIsland",
        cardFaceModelClass = "com.miui.tsmclient.util.FakeFaceModels", cardFaceModelMethod = "i",
        seCardsClass = SE_CARDS, seInitMethod = "A3", seActivateMethod = "e4", seDeactivateMethod = "k4",
        seInitTriggerMethod = "j"
    )

    private companion object {
        const val SE_CARDS = "com.miui.tsmclient.service.InternalDaemonService\$b"
    }

    @Test
    fun targetDescriptorsJson_roundTripsAllSymbolsAndAbsentOptionalMembers() {
        assertEquals(descriptors, TsmTargetDescriptors.fromJson(descriptors.toJson()))
        val absent = TsmTargetDescriptors(apkPath = "/base.apk", apkLastModified = 1, apkLength = 2)
        assertEquals(absent, TsmTargetDescriptors.fromJson(absent.toJson()))
        val minimal = """{"schemaVersion":3,"apkPath":"/base.apk","apkLastModified":1,"apkLength":2}"""
        assertEquals(absent, TsmTargetDescriptors.fromJson(minimal))
        val threeArgs = descriptors.copy(daemonDefaultParamCount = 3)
        assertEquals(threeArgs, TsmTargetDescriptors.fromJson(threeArgs.toJson()))
    }

    @Test
    fun targetDescriptorsJson_rejectsMalformedEmptyAndUnsupportedSchema() {
        for (json in listOf(null, "", "  ", "null", "[]", "{}", "{broken", "{\"schemaVersion\":3}")) {
            assertNull(TsmTargetDescriptors.fromJson(json))
        }
        // Version 2 caches predate the eSE card symbols and must trigger a fresh scan.
        for (schema in listOf(0, 1, 2, 4, 2.5, "3")) {
            assertNull(TsmTargetDescriptors.fromJson(JSONObject(descriptors.toJson()).put("schemaVersion", schema).toString()))
        }
        for (count in listOf(2, 3.5, "4")) {
            assertNull(TsmTargetDescriptors.fromJson(JSONObject(descriptors.toJson()).put("daemonDefaultParamCount", count).toString()))
        }
        assertNull(TsmTargetDescriptors.fromJson(JSONObject(descriptors.toJson()).put("modeAidField", true).toString()))
    }

    @Test
    fun targetDescriptorsFingerprint_invalidatesOnEveryApkUpdateComponent() {
        fun matches(value: TsmTargetDescriptors) = value.matches(descriptors.apkPath, 1234L, 5678L)
        assertTrue(matches(descriptors))
        assertTrue(matches(TsmTargetDescriptors.fromJson(descriptors.toJson())!!))
        assertFalse(matches(descriptors.copy(apkPath = "/data/app/new/base.apk")))
        assertFalse(matches(descriptors.copy(apkLastModified = 1235L)))
        assertFalse(matches(descriptors.copy(apkLength = 5679L)))
        assertFalse(matches(descriptors.copy(schemaVersion = 1)))
        assertFalse(matches(descriptors.copy(apkPath = "")))
        assertFalse(descriptors.copy(apkPath = " ").matches(" ", 1234L, 5678L))
        assertFalse(descriptors.matches(descriptors.apkPath + ".new", 1234L, 5678L))
        assertFalse(descriptors.matches(descriptors.apkPath, 1235L, 5678L))
        assertFalse(descriptors.matches(descriptors.apkPath, 1234L, 5679L))
    }

    @Test
    fun modeDescriptionFallback_parsesAllSourcesAndExplicitAid() {
        for (source in listOf("key_rf_on", "double_click_power", "island_notification")) {
            for (aid in listOf("null", "", "  ", "A0000003330101020001")) {
                val info = parseModeInfoFromDescription("SwitchCardPageMode{mAid='$aid', mEventSource='$source'}")
                assertEquals(ModeInfo(source, aid.isNotBlank() && aid != "null", source == "island_notification"), info)
            }
        }
        assertEquals(ModeInfo(null, false, false, determinate = false), parseModeInfoFromDescription("SwitchCardPageMode{}"))
        assertEquals(ModeInfo(null, false, false), parseModeInfoFromDescription("mAid='null', mEventSource='null'"))
        // Without mAid the parser cannot tell whether a specific card was requested.
        assertEquals(
            ModeInfo("key_rf_on", false, false, determinate = false),
            parseModeInfoFromDescription("Mode(mEventSource='key_rf_on')")
        )
        assertEquals(ModeInfo(null, false, false, determinate = false), parseModeInfoFromDescription("mAid='unterminated"))
    }

    @Test
    fun undeterminedLaunchContextKeepsTsmclientOrder() {
        val pinned = config.copy(otherPin = ScenarioPin(cardId = "door"))
        fun route(description: String): ScenarioPin? = parseModeInfoFromDescription(description).let {
            ModuleConfig.resolvePinForEvent(pinned, it.source, it.specificAid, it.island, it.determinate)
        }
        // Inputs from the review: an explicit card, an unquoted format and a default toString().
        assertNull(route("Mode{mAid='chosen', mEventSource='other'}"))
        assertNull(route("Mode{mAid=chosen, mEventSource=other}"))
        assertNull(route("Mode@11ab"))
        // A readable empty source is a real "other entry" launch and still pins.
        assertEquals(pinned.otherPin, route("Mode{mAid='null', mEventSource='null'}"))
        assertEquals(pinned.otherPin, route("Mode{mAid='', mEventSource=''}"))
        assertEquals(pinned.rfOnPin, route("Mode{mAid='null', mEventSource='key_rf_on'}"))
    }

    private val coreDescriptors = descriptors.copy(
        daemonDefaultClass = null, daemonDefaultMethod = null, daemonDefaultParamCount = 0,
        nfcSimpleSwipeClass = null, nfcSimpleSwipeMethod = null,
        modeClass = "com.miui.tsmclient.entity.TestPageMode",
        cardFaceModelClass = null, cardFaceModelMethod = null,
        seCardsClass = null, seInitMethod = null, seActivateMethod = null, seDeactivateMethod = null,
        seInitTriggerMethod = null
    )

    @Test
    fun reflectionCache_missingDisplayAndSyncMembersKeepCoreSorting() {
        val cache = TsmReflectionCache(javaClass.classLoader!!, coreDescriptors)
        assertNull(cache.extractor)
        assertNull(cache.cardLister)
        assertNull(cache.eseDefault)
        assertNull(cache.swipingConstructor)
        assertNull(cache.appOnCreate)
        assertNull(cache.cardFaces)
        for (feature in listOf("card extraction", "manual card sync", "eSE default sync", "card faces")) {
            assertTrue(feature, feature in cache.missingFeatures)
        }

        val transit = CardInfo(mAid = "shared-aid", cardId = "transit")
        val bank = CardInfo(mAid = "shared-aid", cardId = "bank")
        val stack = mutableListOf<Any>(TestStackItem(transit), TestStackItem(bank))
        val pin = ScenarioPin(cardId = "bank", cardAid = "shared-aid")
        assertFalse(cache.matches(stack.first(), pin))
        assertTrue(ModuleConfig.rotateCardToFirst(stack) { cache.matches(it, pin) })
        assertSame(bank, (stack.first() as TestStackItem).card)
        // A card without an ID is matched through its AID, like snapshot extraction does.
        assertTrue(cache.matches(CardInfo(mAid = "door-aid"), ScenarioPin(cardId = "door-aid")))

        val mode = TestPageMode().apply { source = "key_rf_on" }
        assertEquals(ModeInfo("key_rf_on", false, false), cache.modeInfo(mode))
        val noAidMember = TsmReflectionCache(javaClass.classLoader!!, coreDescriptors.copy(modeAidField = null))
        assertFalse(noAidMember.modeInfo(mode).determinate)

        // Card keys match CardItem.uniqueKey(): the card ID, or the AID when the ID is blank.
        assertEquals("bank", cache.cardKey(bank))
        assertEquals("door-aid", cache.cardKey(CardInfo(mAid = "door-aid", cardId = " ")))
        assertNull(cache.cardKey(CardInfo()))
        assertNull(cache.cardKey("not a card"))
    }

    @Test
    fun reflectionCache_unwrapsEachStackItemClassOnItsOwn() {
        val cache = TsmReflectionCache(javaClass.classLoader!!, coreDescriptors)
        val bank = CardInfo(mAid = "bank-aid", cardId = "bank")
        val pin = ScenarioPin(cardId = "bank", cardAid = "bank-aid")
        // A placeholder seen first must not decide how later items are read.
        assertFalse(cache.matches(TestPlaceholderItem(), pin))
        assertTrue(cache.matches(TestStackItem(bank), pin))
        // Another wrapper class, whose field the superclass declares, alternating with the first.
        assertTrue(cache.matches(TestDerivedStackItem(bank), pin))
        assertTrue(cache.matches(TestStackItem(bank), pin))
        assertFalse(cache.matches(TestPlaceholderItem(), pin))
        val stack = mutableListOf<Any>(
            TestPlaceholderItem(), TestDerivedStackItem(CardInfo(mAid = "t", cardId = "t")), TestStackItem(bank)
        )
        assertTrue(ModuleConfig.rotateCardToFirst(stack) { cache.matches(it, pin) })
        assertSame(bank, (stack.first() as TestStackItem).card)
    }

    @Test
    fun cardFaceCache_namesGlideDataEntryFromTsmclientsOwnCacheKey() {
        val cache = TsmReflectionCache(javaClass.classLoader!!, coreDescriptors.copy(
            cardFaceModelClass = "com.miui.tsmclient.util.FakeFaceModels", cardFaceModelMethod = "i"
        ))
        val faces = cache.cardFaces
        assertNotNull(faces)
        assertNotNull(cache.cardFaceBind)
        assertNotNull(cache.cardFaceLoad)
        val dir = Files.createTempDirectory("cardpinner-glide").toFile()
        try {
            val url = "https://cdn.example/face/abc.webp?GalaxyAccessKeyId=k&Signature=s"
            val expected = CardArtFiles.sha256Hex("https://cdn.example/face/abc.webp".toByteArray()) + ".0"
            assertEquals(File(File(dir, "image_manager_disk_cache"), expected), faces!!.cacheFile(dir, url))
            // A different signature over the same object keeps the same cache entry.
            assertEquals(faces.cacheFile(dir, url), faces.cacheFile(dir, url.replace("Signature=s", "Signature=t")))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun seCards_resolveBySignatureOnlyAsACompleteSet() {
        val loader = javaClass.classLoader!!
        val full = coreDescriptors.copy(
            seCardsClass = SE_CARDS, seInitMethod = "A3", seActivateMethod = "e4", seDeactivateMethod = "k4",
            seInitTriggerMethod = "j"
        )
        val se = TsmDescriptorReflection.seCards(loader, full)
        assertNotNull(se)
        assertEquals(listOf("A3", "e4", "k4", "j"), listOf(se!!.init, se.activate, se.deactivate, se.trigger).map { it.name })
        assertTrue(TsmDescriptorReflection.validates(loader, full))
        assertNull(TsmDescriptorReflection.seCards(loader, coreDescriptors))
        assertTrue(TsmDescriptorReflection.validates(loader, coreDescriptors))
        // A partial set or a method with another signature is a stale cache.
        assertFalse(TsmDescriptorReflection.validates(loader, full.copy(seInitTriggerMethod = null)))
        assertFalse(TsmDescriptorReflection.validates(loader, full.copy(seActivateMethod = "A3")))
        assertFalse(TsmDescriptorReflection.validates(loader, full.copy(seInitTriggerMethod = "A3")))
        // The fixture CardInfo has no isSecure or CardInfoManager: the feature is off, sorting still works.
        val cache = TsmReflectionCache(loader, full)
        assertNull(cache.transitStandby)
        assertTrue("transit standby" in cache.missingFeatures)
    }

    @Test
    fun transitStandbyRules_keepOnlyNonSecureTransitInactiveExceptAnEnteredCard() {
        assertEquals("A000000003000000000001", TransitStandbyRules.activeAid("A000000003000000000001,CITY,1700000000000"))
        assertEquals("aid", TransitStandbyRules.activeAid(" aid "))
        for (empty in listOf(null, "", " ", ",CITY,1")) assertNull(TransitStandbyRules.activeAid(empty))

        val now = 1_000_000_000L
        val window = TransitStandbyRules.ENTER_WINDOW_MS
        assertEquals(4 * 3_600_000L, window)
        assertEquals("t", TransitStandbyRules.enteredAid("t", now - window, now))
        assertNull(TransitStandbyRules.enteredAid("t", now - window - 1, now))
        assertNull(TransitStandbyRules.enteredAid("t", -1L, now))
        assertNull(TransitStandbyRules.enteredAid(" ", now, now))
        assertNull(TransitStandbyRules.enteredAid(null, now, now))

        val none = StationEntry.Known(null)
        assertTrue(TransitStandbyRules.mustStayInactive("t", isTransit = true, isSecure = false, entry = none))
        assertTrue(TransitStandbyRules.mustStayInactive("t", isTransit = true, isSecure = false, entry = StationEntry.Known("other")))
        // The card that entered a station stays active so the rider can exit.
        assertFalse(TransitStandbyRules.mustStayInactive("t", isTransit = true, isSecure = false, entry = StationEntry.Known("t")))
        // Bank cards, door cards and cards without an AID are left to tsmclient.
        assertFalse(TransitStandbyRules.mustStayInactive("bank", isTransit = true, isSecure = true, entry = none))
        assertFalse(TransitStandbyRules.mustStayInactive("door", isTransit = false, isSecure = false, entry = none))
        assertFalse(TransitStandbyRules.mustStayInactive("", isTransit = true, isSecure = false, entry = none))
        assertFalse(TransitStandbyRules.mustStayInactive(null, isTransit = true, isSecure = false, entry = none))
    }

    @Test
    fun transitStandbyRules_unreadableEntryRecordNeverStopsACard() {
        val now = 1_000_000_000L
        val window = TransitStandbyRules.ENTER_WINDOW_MS
        fun entry(aid: String?, at: Long) = TransitStandbyRules.stationEntry({ aid }, { at }, now)
        // tsmclient storing the time with another type makes SharedPreferences throw.
        val unreadable = TransitStandbyRules.stationEntry({ "t" }, { throw ClassCastException("String") }, now)
        assertEquals(StationEntry.Unreadable, unreadable)
        assertEquals(StationEntry.Unreadable, TransitStandbyRules.stationEntry({ throw ClassCastException() }, { now }, now))
        assertEquals(StationEntry.Known(null), entry(null, -1L))
        assertEquals(StationEntry.Known("t"), entry("t", now - window))
        assertEquals(StationEntry.Known(null), entry("t", now - window - 1))

        fun decide(entry: StationEntry) = TransitStandbyRules.afterSelection("t", isTransit = true, isSecure = false, entry = entry)
        assertEquals(AfterSelection.ENTRY_UNREADABLE, decide(unreadable))
        assertEquals(AfterSelection.DEACTIVATE, decide(entry(null, -1L)))
        assertEquals(AfterSelection.KEEP_ENTERED, decide(entry("t", now - window)))
        assertEquals(AfterSelection.DEACTIVATE, decide(entry("t", now - window - 1)))
        // Automatic activation is blocked only when the record was read.
        assertFalse(TransitStandbyRules.mustStayInactive("t", isTransit = true, isSecure = false, entry = unreadable))
        // Non-transit cards are reported as such whether or not the record could be read.
        assertEquals(AfterSelection.NO_TRANSIT,
            TransitStandbyRules.afterSelection("door", isTransit = false, isSecure = false, entry = unreadable))
        assertEquals(AfterSelection.NO_TRANSIT,
            TransitStandbyRules.afterSelection("bank", isTransit = true, isSecure = true, entry = StationEntry.Known(null)))
    }

    @Test
    fun transitCheck_newIdWhenStandbyStartsOrTheNfcPinChanges() {
        var next = 0
        val newId = { "check-${++next}" }
        val bank = ScenarioPin(cardId = "bank", cardAid = "bank-aid", isSecure = true)
        val otherBank = ScenarioPin(cardId = "bank2", cardAid = "bank2-aid", isSecure = true)
        val off = HookConfig(enabled = true, stopTransitForBankCard = false, unifiedPin = bank)
        val on = ModuleConfig.withTransitCheck(off, off.copy(stopTransitForBankCard = true), newId)
        assertEquals("check-1", on.transitCheckId)
        // Unrelated edits keep the ID, so a result already reported stays valid.
        assertEquals("check-1", ModuleConfig.withTransitCheck(on, on.copy(skipIslandForBankCard = false), newId).transitCheckId)
        // Another bank card for NFC taps needs a new check.
        assertEquals("check-2", ModuleConfig.withTransitCheck(on, on.copy(unifiedPin = otherBank), newId).transitCheckId)
        // Settings that apply without an ID get one.
        assertEquals("check-3", ModuleConfig.withTransitCheck(on, on.copy(transitCheckId = ""), newId).transitCheckId)
        // The ID is cleared while standby does not apply, and turning it back on starts again.
        val disabled = ModuleConfig.withTransitCheck(on, on.copy(enabled = false), newId)
        assertEquals("", disabled.transitCheckId)
        assertEquals("check-4", ModuleConfig.withTransitCheck(disabled, disabled.copy(enabled = true), newId).transitCheckId)
        // Per-entry mode: only the NFC entry's pin matters.
        val perEntry = on.copy(perEntryPins = true, rfOnPin = bank, doubleClickPin = ScenarioPin(cardId = "transit"))
        val perEntryOn = ModuleConfig.withTransitCheck(on, perEntry, newId)
        assertEquals("check-1", perEntryOn.transitCheckId)
        assertEquals("check-1", ModuleConfig.withTransitCheck(perEntryOn, perEntryOn.copy(doubleClickPin = otherBank), newId).transitCheckId)
        assertEquals("check-5", ModuleConfig.withTransitCheck(perEntryOn, perEntryOn.copy(rfOnPin = otherBank), newId).transitCheckId)
        assertEquals("", ModuleConfig.withTransitCheck(perEntryOn, perEntryOn.copy(rfOnPin = ScenarioPin(cardId = "transit")), newId).transitCheckId)
    }

    @Test
    fun latestResultSender_comparesWithTheLastSendWhenTheResultGoesOut() {
        val sender = LatestResultSender<String>()
        val received = Collections.synchronizedList(mutableListOf<String>())
        val delivered = Collections.synchronizedList(mutableListOf<String>())
        val executor = Executors.newSingleThreadExecutor()
        try {
            val submit: (() -> Unit) -> Unit = { executor.execute(it) }
            val send: (String) -> Boolean = { received += it; true }
            val onDelivered: (String) -> Unit = { delivered += it }
            sender.offer(submit, "failed", send, onDelivered)
            // Hold the queue so the next two results wait behind each other.
            val release = CountDownLatch(1)
            executor.execute { release.await() }
            sender.offer(submit, "inactive", send, onDelivered)
            sender.offer(submit, "failed", send, onDelivered)
            release.countDown()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            // The third result differs from the one sent just before it, so it goes out.
            assertEquals(listOf("failed", "inactive", "failed"), received)
            // An unchanged result is skipped but counts as delivered; a refused one is sent again next time.
            val refused = Collections.synchronizedList(mutableListOf<String>())
            sender.offer(submit, "failed", send, onDelivered)
            sender.offer(submit, "inactive", { refused += it; false }, onDelivered)
            sender.offer(submit, "inactive", send, onDelivered)
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(listOf("inactive"), refused)
            assertEquals(listOf("failed", "inactive", "failed", "inactive"), received)
            assertEquals(listOf("failed", "inactive", "failed", "failed", "inactive"), delivered)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun transitSelection_changedSettingsAndLateResultsAreIgnored() {
        val bank = ScenarioPin(cardId = "bank", cardAid = "bank-aid", isSecure = true)
        val captured = HookConfig(enabled = true, stopTransitForBankCard = true, unifiedPin = bank, transitCheckId = "c1")
        assertTrue(ModuleConfig.isTransitSelectionCurrent(captured, captured.copy(skipIslandForBankCard = false)))
        // Turned off, or another card pinned (a new check), while tsmclient was selecting.
        assertFalse(ModuleConfig.isTransitSelectionCurrent(captured, captured.copy(stopTransitForBankCard = false)))
        assertFalse(ModuleConfig.isTransitSelectionCurrent(captured, captured.copy(transitCheckId = "c2")))
        // The module keeps only results about its current check.
        assertTrue(ModuleConfig.acceptsTransitResult(captured, "c1"))
        assertFalse(ModuleConfig.acceptsTransitResult(captured.copy(transitCheckId = "c2"), "c1"))
        assertFalse(ModuleConfig.acceptsTransitResult(captured.copy(transitCheckId = ""), ""))
    }

    @Test
    fun transitReselect_followsTheStateTheLastSelectionRanUnder() {
        val bank = ScenarioPin(cardId = "bank", cardAid = "bank-aid", isSecure = true)
        val on = HookConfig(enabled = true, stopTransitForBankCard = true, unifiedPin = bank, transitCheckId = "c1")
        val target = ModuleConfig.transitTarget(on)
        val off = TransitTarget(false, "")
        assertEquals(TransitTarget(true, "c1"), target)
        assertEquals(off, ModuleConfig.transitTarget(on.copy(enabled = false)))
        // Nothing recorded yet: only a standby that applies needs a selection.
        assertTrue(ModuleConfig.needsTransitReselect(target, null))
        assertFalse(ModuleConfig.needsTransitReselect(off, null))
        // Already applied: a tsmclient start asks for nothing.
        assertFalse(ModuleConfig.needsTransitReselect(target, TransitTarget(true, "c1")))
        assertFalse(ModuleConfig.needsTransitReselect(off, off))
        // Turned on, a new check, or turned off while tsmclient was not running.
        assertTrue(ModuleConfig.needsTransitReselect(target, off))
        assertTrue(ModuleConfig.needsTransitReselect(target, TransitTarget(true, "c0")))
        assertTrue(ModuleConfig.needsTransitReselect(off, TransitTarget(true, "c1")))
    }

    @Test
    fun transitRequest_asksAgainAfterAFailureOrOnceTheRequestTimesOut() {
        val target = TransitTarget(true, "c1")
        val off = TransitTarget.NATIVE
        val timeout = ModuleConfig.TRANSIT_REQUEST_TIMEOUT_MS
        val now = 1_000_000L
        fun ask(pending: TransitRequest?, applied: TransitTarget? = off, at: Long = now) =
            ModuleConfig.shouldRequestTransitReselect(target, applied, pending, at)
        // Nothing asked yet, or the last request failed and was cleared.
        assertTrue(ask(null))
        // The same request still waits for tsmclient: one change asks once.
        val asked = TransitRequest(target, now)
        assertFalse(ask(asked, at = now + timeout - 1))
        // No selection followed within the timeout: the next check asks again.
        assertTrue(ask(asked, at = now + timeout))
        // A request for other settings does not hold this one back.
        assertTrue(ask(TransitRequest(off, now)))
        assertTrue(ask(TransitRequest(TransitTarget(true, "c0"), now)))
        // Already applied: nothing is asked, whatever is pending.
        assertFalse(ask(null, applied = target))
        assertFalse(ask(asked, applied = target, at = now + timeout))
        assertFalse(ModuleConfig.shouldRequestTransitReselect(off, null, null, now))
    }

    @Test
    fun transitSelection_recordsWhatItLeftBehindWhenTheSettingsChanged() {
        val target = TransitTarget(true, "c1")
        // Finished under its settings: the state belongs to them.
        assertEquals(target, TransitStandbyRules.leftBehind(target, TransitStandbyStatus.INACTIVE, blocked = false))
        assertEquals(target, TransitStandbyRules.leftBehind(target, TransitStandbyStatus.FAILED, blocked = true))
        // Turned off after the transit card was blocked: it is still inactive, so the default is restored.
        val blocked = TransitStandbyRules.leftBehind(target, null, blocked = true)
        assertEquals(target, blocked)
        assertTrue(ModuleConfig.needsTransitReselect(TransitTarget.NATIVE, blocked))
        // Nothing blocked: tsmclient's own choice stands, and turning off needs no selection.
        val untouched = TransitStandbyRules.leftBehind(target, null, blocked = false)
        assertEquals(TransitTarget.NATIVE, untouched)
        assertFalse(ModuleConfig.needsTransitReselect(TransitTarget.NATIVE, untouched))
        // Another bank card pinned meanwhile: the new check needs its own selection either way.
        val next = TransitTarget(true, "c2")
        assertTrue(ModuleConfig.needsTransitReselect(next, blocked))
        assertTrue(ModuleConfig.needsTransitReselect(next, untouched))
    }

    @Test
    fun transitResult_isSentAgainUntilTheModuleAppAcceptsIt() {
        val target = TransitTarget(true, "c1")
        val inactive = TransitStandbyStatus.INACTIVE
        // A new result waits to be sent.
        val recorded = TransitStandbyRules.recordSelection(null, target, inactive)
        assertEquals(AppliedTransit(target, inactive, delivered = false), recorded)
        assertEquals(inactive, TransitStandbyRules.undeliveredResult(target, recorded))
        // A failed send leaves it waiting; once the module app accepted it, it is not sent again.
        val accepted = TransitStandbyRules.markDelivered(recorded, "c1", inactive)
        assertEquals(AppliedTransit(target, inactive, delivered = true), accepted)
        assertNull(TransitStandbyRules.undeliveredResult(target, accepted))
        // Another result, or one about other settings, does not mark the record.
        assertNull(TransitStandbyRules.markDelivered(recorded, "c1", TransitStandbyStatus.ENTERED_KEPT))
        assertNull(TransitStandbyRules.markDelivered(recorded, "c0", inactive))
        assertNull(TransitStandbyRules.markDelivered(accepted, "c1", inactive))
        // The same result again keeps its delivery; a changed one waits to be sent.
        assertSame(accepted, TransitStandbyRules.recordSelection(accepted, target, inactive))
        val entered = TransitStandbyRules.recordSelection(accepted, target, TransitStandbyStatus.ENTERED_KEPT)
        assertEquals(TransitStandbyStatus.ENTERED_KEPT, TransitStandbyRules.undeliveredResult(target, entered))
        // Another card pinned or standby turned off before the retry: the old result is dropped.
        assertNull(TransitStandbyRules.undeliveredResult(TransitTarget(true, "c2"), recorded))
        assertNull(TransitStandbyRules.undeliveredResult(TransitTarget.NATIVE, recorded))
        // A selection without a result has nothing to send.
        assertNull(TransitStandbyRules.undeliveredResult(target, TransitStandbyRules.recordSelection(null, target, null)))
        assertNull(TransitStandbyRules.undeliveredResult(target, null))
    }

    @Test
    fun transitRecheck_selectsAgainOnceStandbyWorksAgain() {
        val target = TransitTarget(true, "c1")
        val now = 1_000_000L
        val inactive = TransitStandbyStatus.INACTIVE
        val accepted = AppliedTransit(target, inactive, delivered = true)
        // Unsupported while standby applies: the record asks for a new selection and keeps its state.
        val marked = TransitStandbyRules.needingRecheck(accepted)
        assertEquals(AppliedTransit(target, inactive, delivered = true, recheck = true), marked)
        assertNull(TransitStandbyRules.needingRecheck(marked))
        // Nothing recorded: the settings ask for a selection anyway.
        assertNull(TransitStandbyRules.needingRecheck(null))
        assertTrue(ModuleConfig.shouldRequestTransitReselect(target, null, null, now))
        // Working again with the same settings: a selection is asked for, and the old result is not sent as current.
        assertFalse(ModuleConfig.shouldRequestTransitReselect(target, accepted.target, null, now))
        assertTrue(ModuleConfig.shouldRequestTransitReselect(target, marked?.target, null, now, recheck = true))
        assertNull(TransitStandbyRules.undeliveredResult(target, marked?.copy(delivered = false)))
        // Turned off meanwhile: the recorded stop is still undone; nothing stopped needs nothing.
        assertTrue(ModuleConfig.shouldRequestTransitReselect(TransitTarget.NATIVE, marked?.target, null, now, recheck = true))
        val native = TransitStandbyRules.needingRecheck(AppliedTransit(TransitTarget.NATIVE, null, delivered = false))
        assertFalse(ModuleConfig.shouldRequestTransitReselect(TransitTarget.NATIVE, native?.target, null, now, recheck = true))
        // The new selection replaces the record, so its result is sent even when it did not change.
        val fresh = TransitStandbyRules.recordSelection(marked, target, inactive)
        assertEquals(AppliedTransit(target, inactive, delivered = false), fresh)
        assertEquals(inactive, TransitStandbyRules.undeliveredResult(target, fresh))
    }

    private fun epoch(text: String): Long = OffsetDateTime.parse(text).toInstant().toEpochMilli()

    @Test
    fun logBuffer_keepsTheNewestLinesWithinItsBounds() {
        val buffer = LogBuffer(maxLines = 4, maxChars = 1000)
        buffer.add("one")
        buffer.add("two\n    at frame")
        assertEquals(listOf("one", "two", "    at frame"), buffer.snapshot())
        // Lines from an earlier process or generation come before this one's.
        buffer.restore(listOf("old"))
        assertEquals(listOf("old", "one", "two", "    at frame"), buffer.snapshot())
        val version = buffer.version
        buffer.add("three")
        assertTrue(buffer.version > version)
        // Full: the oldest line goes first.
        assertEquals("one\ntwo\n    at frame\nthree", buffer.text())
        val small = LogBuffer(maxLines = 100, maxChars = 12)
        for (line in listOf("aaaa", "bbbb", "cccc")) small.add(line)
        assertEquals(listOf("bbbb", "cccc"), small.snapshot())
        assertEquals("12-17 16:53:30.272 W Hook failed",
            LogBuffer.line(epoch("2026-12-17T16:53:30.272+08:00"), 'W', "Hook failed", ZoneOffset.ofHours(8)))
    }

    @Test
    fun describeErrorForExport_keepsOnlyMessagesAboutCodeSymbols() {
        val fromTsmclient = InvocationTargetException(IllegalStateException("bank 6222 0201 1234 5678"))
        val lines = describeErrorForExport(RuntimeException("card 示例交通卡 A000000003", fromTsmclient))
        // Class names of the whole chain; messages that may carry card data are left out.
        assertEquals(
            "java.lang.RuntimeException <- java.lang.reflect.InvocationTargetException <- java.lang.IllegalStateException",
            lines.first()
        )
        assertTrue(lines.drop(1).isNotEmpty() && lines.drop(1).all { it.startsWith("at ") })
        assertTrue(lines.size <= 9)
        // Messages the runtime writes about members and types tell which tsmclient member changed.
        val missing = NoSuchMethodException("com.miui.tsmclient.X.foo [class java.lang.String]")
        assertEquals("java.lang.NoSuchMethodException: com.miui.tsmclient.X.foo [class java.lang.String]",
            describeErrorForExport(missing).first())
        assertEquals("java.lang.NoSuchFieldError: mAid", describeErrorForExport(NoSuchFieldError("mAid")).first())
        assertEquals("java.lang.ClassCastException: java.lang.String cannot be cast to java.lang.Long",
            describeErrorForExport(ClassCastException("java.lang.String cannot be cast to java.lang.Long")).first())
        assertEquals(3, describeErrorForExport(missing, frames = 2).size)
        assertEquals("99677f7e", shortId("99677f7e-30fd-4342-b52f-938cddae6c42"))
        assertEquals("none", shortId(""))
    }

    @Test
    fun logScrubber_hidesCardValuesAndDataShapedText() {
        val secrets = LogScrubber.secretsOf(listOf("A000000003000000000001", "8888", "示例交通卡", "工资", "X", "ab", null, "  "))
        assertEquals(setOf("A000000003000000000001", "8888", "示例交通卡", "工资"), secrets)
        val lines = LogScrubber.scrub(listOf(
            "12-17 16:53:30.272 V Swipe page: source=rf_on, cards=4, pin=secure, moved",
            "card A000000003000000000001 name 示例交通卡 alias 工资 last 8888 pid 18888",
            "aid d156000001020304 hash 0123456789abcdef0123 url https://did-cdn.pay.xiaomi.com/mfc/x.png",
            "number 6222020112345678 phone 13800138000 check=99677f7e version 26.09.21.3.f (1975) elapsed=1500 ms"
        ).joinToString("\n"), secrets).lines()
        // Ordinary log text stays as it is.
        assertEquals("12-17 16:53:30.272 V Swipe page: source=rf_on, cards=4, pin=secure, moved", lines[0])
        // Known card values; an ASCII value only as a whole word, so the pid keeps its digits.
        assertEquals("card <card> name <card> alias <card> last <card> pid 18888", lines[1])
        assertEquals("aid <hex> hash <hex> url <url>", lines[2])
        // Card and phone numbers go; short check IDs, versions and timings stay.
        assertEquals("number <number> phone <number> check=99677f7e version 26.09.21.3.f (1975) elapsed=1500 ms", lines[3])
    }

    @Test
    fun feedbackReport_showsSettingsAndCardKindsButNoCardData() {
        val bank = CardItem(
            aid = "A000000333010101", cardId = "bank-123456", cardName = "招商银行储蓄卡", cardSubName = "一卡通",
            cardType = "BANK", cardGroupId = 1, isBankCard = true, isTransCard = false, isMiFareCard = false,
            isSecure = true, bankName = "招商银行", panLastDigits = "8888"
        )
        val transit = CardItem(
            aid = "A0000000032005464D53484D4F43", cardId = "sptc-1", cardName = "上海交通卡", cardSubName = "",
            cardType = "SPTC_MOT", cardGroupId = 2, isBankCard = false, isTransCard = true, isMiFareCard = false,
            isSecure = false, bankName = "", panLastDigits = ""
        )
        val checkId = "99677f7e-30fd-4342-b52f-938cddae6c42"
        val config = HookConfig(
            enabled = true, stopTransitForBankCard = true, transitCheckId = checkId, verboseLogging = true,
            unifiedPin = ScenarioPin(cardId = "bank-123456", cardAid = "A000000333010101", cardName = "招商银行储蓄卡", isSecure = true)
        )
        val secrets = LogScrubber.secretsOf(listOf(bank.aid, bank.cardId, bank.cardName, bank.cardSubName, bank.bankName,
            bank.panLastDigits, transit.aid, transit.cardId, transit.cardName, "工资卡"))
        val zone = ZoneOffset.ofHours(8)
        val report = FeedbackReport.build(ReportInput(
            exportedAt = epoch("2026-12-18T01:23:45+08:00"), zone = zone,
            module = "0.1.0 (1, release)", target = "26.09.21.3.f (1975)",
            device = "Xiaomi 24000SAMPLE (sample) · Android 16 (API 36) · OS3.0.0.0.SAMPLE",
            framework = "LSPosed 2.2.2 (7954) · API 102", scoped = true,
            runningTargets = listOf("com.miui.tsmclient", "com.miui.tsmclient:daemon"),
            config = config, cards = listOf(transit, bank), cardsSyncedAt = epoch("2026-12-17T16:53:00+08:00"),
            transitResult = TransitStandbyResult(checkId, TransitStandbyStatus.INACTIVE, epoch("2026-12-17T16:53:38+08:00")),
            eseResult = null,
            logs = listOf(ProcessLog("com.miui.tsmclient", 18961,
                "12-17 16:53:30.272 V Swipe page: pin=secure, moved\n12-17 16:53:31.000 W leaked 招商银行 A000000333010101 8888")),
            secrets = secrets
        ))
        // The summary names the kind of card and counts, never a card.
        assertTrue(report, report.contains("置顶 · 所有入口：银行卡（需验证）"))
        assertTrue(report, report.contains("已同步 2 张（银行卡 1 · 交通卡 1），同步于 12-17 16:53"))
        assertTrue(report, report.contains("停用交通卡：inactive · 12-17 16:53 · 检查 ID 99677f7e（当前设置）"))
        assertTrue(report, report.contains("== com.miui.tsmclient (pid 18961) ==\n12-17 16:53:30.272 V Swipe page: pin=secure, moved"))
        // A line that slipped through is filtered.
        assertTrue(report, report.contains("12-17 16:53:31.000 W leaked <card> <card> <card>"))
        // A running process that did not answer is named.
        assertTrue(report, report.contains("== com.miui.tsmclient:daemon ==\n（这个进程没有返回日志）"))
        for (secret in listOf("招商银行", "一卡通", "上海交通卡", "A000000333010101", "A0000000032005464D53484D4F43",
            "bank-123456", "sptc-1", "8888", "工资卡", "99677f7e-30fd")) {
            assertFalse(secret, report.contains(secret))
        }
        assertEquals("card-pinner-log-20261218-012345.txt", FeedbackReport.fileName(epoch("2026-12-18T01:23:45+08:00"), zone))
    }

    @Test
    fun logCollector_waitsForEveryRunningProcessUntilTheTimeout() {
        val expected = listOf("com.miui.tsmclient", "com.miui.tsmclient:daemon")
        LogCollector.start("r1")
        // Lines for another export are dropped.
        assertFalse(LogCollector.receive("r0", ProcessLog("com.miui.tsmclient", 1, "old")))
        assertTrue(LogCollector.receive("r1", ProcessLog("com.miui.tsmclient", 1, "main")))
        // A process that does not answer: the wait ends at the timeout with what arrived.
        val started = System.nanoTime()
        assertEquals(listOf("main"), LogCollector.await("r1", expected, 200).map { it.text })
        assertTrue(System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(150))
        // The last answer ends the wait early.
        val executor = Executors.newSingleThreadExecutor()
        try {
            executor.execute {
                Thread.sleep(50)
                LogCollector.receive("r1", ProcessLog("com.miui.tsmclient:daemon", 2, "daemon"))
            }
            assertEquals(setOf("main", "daemon"), LogCollector.await("r1", expected, 5000).map { it.text }.toSet())
        } finally {
            executor.shutdownNow()
        }
        // A newer export replaces the old one.
        LogCollector.start("r2")
        assertTrue(LogCollector.await("r1", expected, 10).isEmpty())
    }

    @Test
    fun findPinnedCard_usesTheSortingRuleWhenCardsShareAnAid() {
        val cache = TsmReflectionCache(javaClass.classLoader!!, coreDescriptors)
        val pinned = CardInfo(mAid = "shared", cardId = "bank-1")
        val other = CardInfo(mAid = "shared", cardId = "bank-2")
        val pin = ScenarioPin(cardId = "bank-1", cardAid = "shared", isSecure = true)
        fun find(byAid: CardInfo?, all: List<CardInfo>?) =
            TransitStandbyRules.findPinnedCard({ byAid }, { all }, { cache.matches(it, pin) })
        assertSame(pinned, find(pinned, null))
        // tsmclient's lookup by AID returns the other card: every card is searched.
        assertSame(pinned, find(other, listOf(other, pinned)))
        // The pinned card was removed: another card sharing its AID does not count.
        assertNull(find(other, listOf(other)))
        assertNull(find(other, null))
        assertNull(find(null, emptyList()))
    }

    @Test
    fun transitStandbyNotice_showsOnlyResultsForTheCurrentSettings() {
        val bank = ScenarioPin(cardId = "bank", cardAid = "bank-aid", isSecure = true)
        val config = HookConfig(enabled = true, stopTransitForBankCard = true, unifiedPin = bank, transitCheckId = "c1")
        val stopped = TransitStandbyResult("c1", TransitStandbyStatus.INACTIVE, 10L)
        assertNull(ModuleConfig.transitStandbyNotice(config.copy(stopTransitForBankCard = false), stopped, moduleActive = true))
        // Without the module in tsmclient nothing is stopped, whatever was reported before.
        assertEquals(TransitStandbyNotice.ModuleInactive, ModuleConfig.transitStandbyNotice(config, stopped, moduleActive = false))
        assertEquals(TransitStandbyNotice.Waiting, ModuleConfig.transitStandbyNotice(config, null, moduleActive = true))
        // A result about earlier settings, or settings without a check ID, is not shown.
        assertEquals(TransitStandbyNotice.Waiting,
            ModuleConfig.transitStandbyNotice(config, stopped.copy(checkId = "c0"), moduleActive = true))
        assertEquals(TransitStandbyNotice.Waiting,
            ModuleConfig.transitStandbyNotice(config.copy(transitCheckId = ""), stopped.copy(checkId = ""), moduleActive = true))
        for (status in TransitStandbyStatus.entries) {
            val result = stopped.copy(status = status)
            assertEquals(TransitStandbyNotice.Reported(result), ModuleConfig.transitStandbyNotice(config, result, moduleActive = true))
            assertEquals(status, TransitStandbyStatus.fromKey(status.key))
        }
        assertNull(TransitStandbyStatus.fromKey("unknown"))
        assertNull(TransitStandbyStatus.fromKey(null))
    }

    @Test
    fun transitStandby_appliesOnlyWhileNfcTapsPinASecureCard() {
        val bank = ScenarioPin(cardId = "bank", isSecure = true)
        val transit = ScenarioPin(cardId = "transit")
        val on = HookConfig(enabled = true, stopTransitForBankCard = true, unifiedPin = bank)
        assertTrue(ModuleConfig.stopsTransitStandby(on))
        assertFalse(ModuleConfig.stopsTransitStandby(on.copy(stopTransitForBankCard = false)))
        assertFalse(ModuleConfig.stopsTransitStandby(on.copy(enabled = false)))
        assertFalse(ModuleConfig.stopsTransitStandby(on.copy(unifiedPin = transit)))
        assertFalse(ModuleConfig.stopsTransitStandby(on.copy(unifiedPin = ScenarioPin())))
        // Per-entry mode follows the NFC entry only.
        val perEntry = on.copy(perEntryPins = true, rfOnPin = transit, doubleClickPin = bank)
        assertFalse(ModuleConfig.stopsTransitStandby(perEntry))
        assertTrue(ModuleConfig.stopsTransitStandby(perEntry.copy(rfOnPin = bank)))
        // It never competes with an eSE default request, which only follows non-secure NFC pins.
        assertNull(ModuleConfig.eseTargetAid(on))
    }

    @Test
    fun cardArtFiles_hashesIndexAndUploadDecisions() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", CardArtFiles.sha256Hex(ByteArray(0)))
        assertTrue(CardArtFiles.isValidHash(CardArtFiles.sha256Hex("x".toByteArray())))
        assertFalse(CardArtFiles.isValidHash("ABC"))
        assertFalse(CardArtFiles.isValidHash(null))
        // File names never expose the card key itself.
        val name = CardArtFiles.fileNameFor("A0000003330101020001030000001001")
        assertTrue(name.endsWith(".webp"))
        assertFalse(name.contains("A000"))
        assertEquals(name, CardArtFiles.fileNameFor("A0000003330101020001030000001001"))
        assertFalse(CardArtFiles.isValidCardKey(""))
        assertFalse(CardArtFiles.isValidCardKey("a\nb"))
        assertFalse(CardArtFiles.isValidCardKey("x".repeat(257)))

        val hash = CardArtFiles.sha256Hex("face".toByteArray())
        val index = mapOf("card-a" to hash, "card-b" to CardArtFiles.sha256Hex("other".toByteArray()))
        assertEquals(index, CardArtFiles.parseIndex(CardArtFiles.writeIndex(index)))
        val corrupt = JSONObject(CardArtFiles.writeIndex(index)).put("card-c", "not-a-hash").put("", hash).toString()
        assertEquals(index, CardArtFiles.parseIndex(corrupt))
        assertEquals(emptyMap<String, String>(), CardArtFiles.parseIndex("{broken"))

        // The module's index wins once known, including when it has dropped a face.
        assertFalse(CardArtFiles.needsUpload(index, emptyMap(), "card-a", hash))
        assertTrue(CardArtFiles.needsUpload(index, emptyMap(), "card-a", CardArtFiles.sha256Hex("new".toByteArray())))
        assertTrue(CardArtFiles.needsUpload(emptyMap(), mapOf("card-a" to hash), "card-a", hash))
        // Before the first sync this process only knows what it sent itself.
        assertFalse(CardArtFiles.needsUpload(null, mapOf("card-a" to hash), "card-a", hash))
        assertTrue(CardArtFiles.needsUpload(null, emptyMap(), "card-a", hash))
    }

    @Test
    fun pinMatches_prefersCardIdAndLimitsAidFallback() {
        val pin = ScenarioPin(cardId = "id-b", cardAid = "shared")
        assertTrue(ModuleConfig.pinMatches(pin, "id-b", "shared"))
        assertFalse(ModuleConfig.pinMatches(pin, "id-a", "shared"))
        // Only unreadable IDs allow the AID fallback for a pin that has an ID.
        assertTrue(ModuleConfig.pinMatches(pin, null, "shared"))
        val aidOnly = ScenarioPin(cardAid = "aid")
        assertTrue(ModuleConfig.pinMatches(aidOnly, "any", "aid"))
        assertFalse(ModuleConfig.pinMatches(aidOnly, "any", "other"))
        assertFalse(ModuleConfig.pinMatches(ScenarioPin(), "", ""))

        val shared = listOf(card("id-a", "shared", false), card("id-b", "shared", true))
        assertEquals(listOf("id-b"), shared.filter { ModuleConfig.pinMatches(pin, it.cardId, it.aid) }.map { it.cardId })
        // Snapshots taken without readable IDs leave the ID blank; the UI then uses the AID like the hook.
        assertTrue(ModuleConfig.pinMatches(pin, card("", "shared", false)))
        assertFalse(ModuleConfig.pinMatches(pin, card("id-a", "shared", false)))
        assertTrue(ModuleConfig.pinMatches(pin, card("id-b", "shared", false)))

        assertEquals("aid", ModuleConfig.effectiveCardId(null, "aid"))
        assertEquals("aid", ModuleConfig.effectiveCardId(" ", "aid"))
        assertEquals("id", ModuleConfig.effectiveCardId("id", "aid"))
    }

    private fun card(id: String, aid: String, secure: Boolean) = CardItem(
        aid = aid, cardId = id, cardName = id, cardSubName = "", cardType = "", cardGroupId = 1,
        isBankCard = secure, isTransCard = !secure, isMiFareCard = false, isSecure = secure,
        bankName = "", panLastDigits = ""
    )

    @Test
    fun eseRequest_followsTheCardNfcTapsPin() {
        val transit = card("transit", "transit-aid", secure = false)
        val door = card("door", "door-aid", secure = false)
        val bank = card("bank", "bank-aid", secure = true)

        // Shared pin (the default mode): every selection is also the NFC pin.
        val queued = ModuleConfig.selectCard(HookConfig(), null, transit, "r1")
        assertTrue(queued.enabled)
        assertEquals(EseSyncRequest("r1", "transit-aid"), queued.eseSyncRequest)
        assertTrue(ModuleConfig.isEseRequestCurrent(queued))
        // Selecting the same card again retries; switching quickly keeps only the newest.
        assertEquals("r2", ModuleConfig.selectCard(queued, null, transit, "r2").eseSyncRequest.id)
        assertEquals(EseSyncRequest("r3", "door-aid"), ModuleConfig.selectCard(queued, null, door, "r3").eseSyncRequest)
        // Secure cards and cleared pins cancel a pending request.
        assertEquals(EseSyncRequest(), ModuleConfig.selectCard(queued, null, bank, "r4").eseSyncRequest)
        assertEquals(EseSyncRequest(),
            ModuleConfig.applyEdit(queued, ModuleConfig.pinCard(queued, null, null), "r5").eseSyncRequest)
        // Turning sync or pinning off cancels; turning it back on queues a new request.
        val syncOff = ModuleConfig.applyEdit(queued, queued.copy(syncEseForNonSecure = false), "r6")
        assertEquals(EseSyncRequest(), syncOff.eseSyncRequest)
        assertEquals(EseSyncRequest("r7", "transit-aid"),
            ModuleConfig.applyEdit(syncOff, syncOff.copy(syncEseForNonSecure = true), "r7").eseSyncRequest)
        val disabled = ModuleConfig.applyEdit(queued, queued.copy(enabled = false), "r8")
        assertEquals(EseSyncRequest(), disabled.eseSyncRequest)
        assertEquals("r9", ModuleConfig.applyEdit(disabled, disabled.copy(enabled = true), "r9").eseSyncRequest.id)
        // Unrelated edits keep the pending request.
        assertEquals(queued.eseSyncRequest,
            ModuleConfig.applyEdit(queued, queued.copy(skipIslandForBankCard = false), "r10").eseSyncRequest)

        // Per-entry mode: only the NFC entry drives the eSE default.
        val perEntry = HookConfig(perEntryPins = true)
        assertEquals(EseSyncRequest(), ModuleConfig.selectCard(perEntry, TriggerScenario.DOUBLE_CLICK, transit, "p1").eseSyncRequest)
        val nfc = ModuleConfig.selectCard(perEntry, TriggerScenario.RF_ON, transit, "p2")
        assertEquals(EseSyncRequest("p2", "transit-aid"), nfc.eseSyncRequest)
        assertEquals(nfc.eseSyncRequest, ModuleConfig.selectCard(nfc, TriggerScenario.DOUBLE_CLICK, bank, "p3").eseSyncRequest)
        // Switching modes changes which pin NFC taps use.
        assertEquals(EseSyncRequest(), ModuleConfig.applyEdit(nfc, nfc.copy(perEntryPins = false), "p4").eseSyncRequest)
        val unifiedDoor = ModuleConfig.pinCard(nfc, null, door)
        assertEquals(EseSyncRequest("p5", "door-aid"),
            ModuleConfig.applyEdit(unifiedDoor, unifiedDoor.copy(perEntryPins = false), "p5").eseSyncRequest)

        // tsmclient ignores requests that no longer match the current settings.
        assertFalse(ModuleConfig.isEseRequestCurrent(queued.copy(unifiedPin = queued.unifiedPin.copy(cardAid = "other"))))
        assertFalse(ModuleConfig.isEseRequestCurrent(queued.copy(unifiedPin = queued.unifiedPin.copy(isSecure = true))))
        assertFalse(ModuleConfig.isEseRequestCurrent(queued.copy(syncEseForNonSecure = false)))
        assertFalse(ModuleConfig.isEseRequestCurrent(queued.copy(enabled = false)))
        assertFalse(ModuleConfig.isEseRequestCurrent(queued.copy(perEntryPins = true)))
        assertFalse(ModuleConfig.isEseRequestCurrent(HookConfig()))
    }

    @Test
    fun sharedPin_appliesToEveryEntryAndKeepsPerEntryPins() {
        val unified = config.copy(perEntryPins = false, unifiedPin = ScenarioPin(cardId = "bank"))
        for (source in listOf("key_rf_on", "double_click_power", "other", null)) {
            assertEquals(unified.unifiedPin, ModuleConfig.resolvePinForEvent(unified, source, false, false))
        }
        // The per-entry pins stay stored and return when per-entry pinning is turned back on.
        assertEquals(config.rfOnPin, unified.entryPin(TriggerScenario.RF_ON))
        assertEquals(config.rfOnPin, unified.copy(perEntryPins = true).pinFor(TriggerScenario.RF_ON))
        assertNull(ModuleConfig.resolvePinForEvent(unified.copy(unifiedPin = ScenarioPin()), "key_rf_on", false, false))
        assertEquals("跟随默认", HookConfig().scenarioSummary())
        assertEquals("NFC 贴卡：交通卡 · 双击电源键：已选卡片 · 其他入口：已选卡片", config.scenarioSummary())
        assertEquals(ModuleConfig.pinCard(unified, null, null).unifiedPin, ScenarioPin())
        assertEquals(unified.rfOnPin, ModuleConfig.pinCard(unified, null, null).rfOnPin)
    }

    @Test
    fun legacyPreferences_keepPerEntryPinsOnlyWhenEntriesDiffer() {
        val bank = ScenarioPin(cardId = "bank", cardName = "银行", isSecure = true)
        val transit = ScenarioPin(cardId = "transit", cardName = "公交")
        // The device's v0.2.2 layout: bank for NFC and power, transit for other entries.
        assertEquals(true to bank, ModuleConfig.legacyPinMode(bank, bank, transit))
        assertEquals(false to transit, ModuleConfig.legacyPinMode(transit, transit, transit))
        assertEquals(false to ScenarioPin(), ModuleConfig.legacyPinMode(ScenarioPin(), ScenarioPin(), ScenarioPin()))
        // Without an NFC pin the first pinned entry seeds the shared pin.
        assertEquals(true to transit, ModuleConfig.legacyPinMode(ScenarioPin(), transit, ScenarioPin()))
    }

    @Test
    fun eseStatus_missingCardAndUnexpectedFailuresStayPending() {
        val retryable = setOf(EseSyncStatus.CARD_MISSING, EseSyncStatus.FAILED)
        for (status in EseSyncStatus.entries) {
            assertEquals(status, EseSyncStatus.fromKey(status.key))
            assertEquals(status !in retryable, status.completesRequest)
        }
        assertNull(EseSyncStatus.fromKey("unknown"))
        assertNull(EseSyncStatus.fromKey(null))
    }

    @Test
    fun cardSnapshot_anyFailedExtractionKeepsLastSnapshot() {
        // A real empty list replaces the snapshot; any card that failed to extract keeps it.
        assertTrue(ModuleConfig.shouldReplaceSnapshot(failures = 0))
        assertFalse(ModuleConfig.shouldReplaceSnapshot(failures = 1))
        assertFalse(ModuleConfig.shouldReplaceSnapshot(failures = 3))
    }

    @Test
    fun cardItemParseList_rejectsInvalidPayloadsButKeepsARealEmptyList() {
        val cards = listOf(card("bank", "bank-aid", secure = true), card("transit", "transit-aid", secure = false))
        assertEquals(cards, CardItem.parseList(CardItem.listToJson(cards)))
        assertEquals(emptyList<CardItem>(), CardItem.parseList("[]"))
        for (invalid in listOf(null, "", " ", "not json", "{}", "[1]", "[{\"cardName\":\"no ids\"}]")) {
            assertNull(invalid, CardItem.parseList(invalid))
        }
        // One bad entry rejects the whole payload instead of dropping that card.
        val mixed = "[" + cards.first().toJson() + ",{\"cardName\":\"no ids\"}]"
        assertNull(CardItem.parseList(mixed))
        // Stored snapshots are still read leniently.
        assertEquals(listOf(cards.first()), CardItem.listFromJson(mixed))
    }

    @Test
    fun eseDefaultSteps_requestCancelledMidwayChangesNothingAfterwards() {
        val steps = mutableListOf<String>()
        var wanted = true
        fun run(findCard: () -> String? = { "card" }, nonSecure: Boolean = true, activates: Boolean = true) =
            EseDefaultSteps.run(
                findCard = { steps += "find"; findCard() },
                isNonSecure = { nonSecure },
                stillWanted = { wanted },
                saveDefault = { steps += "save"; true },
                activate = { steps += "activate"; activates }
            )
        assertEquals(EseSyncStatus.APPLIED, run())
        assertEquals(listOf("find", "save", "activate"), steps)
        // Sync turned off or a bank card pinned while the lookup runs: nothing is written.
        steps.clear()
        assertNull(run(findCard = { wanted = false; "card" }))
        assertEquals(listOf("find"), steps)
        // Cancelled after the default was saved: the card is not activated.
        steps.clear()
        wanted = true
        val cancelAfterSave = EseDefaultSteps.run(
            findCard = { "card" }, isNonSecure = { true }, stillWanted = { wanted },
            saveDefault = { steps += "save"; wanted = false; true }, activate = { steps += "activate"; true }
        )
        assertEquals(EseSyncStatus.SAVED_ONLY, cancelAfterSave)
        assertEquals(listOf("save"), steps)
        wanted = true
        assertEquals(EseSyncStatus.CARD_MISSING, run(findCard = { null }))
        assertEquals(EseSyncStatus.REJECTED_SECURE, run(nonSecure = false))
        assertEquals(EseSyncStatus.SAVED_ONLY, run(activates = false))
    }

    @Test
    fun shortcutPlan_savesSignatureOnlyWhenEveryUpdateWentThrough() {
        class FakeCalls(val dynamicAccepted: Boolean, val updateAccepted: Boolean) : ShortcutCalls<String> {
            val calls = mutableListOf<String>()
            override fun enable(ids: List<String>) { calls += "enable $ids" }
            override fun setDynamic(shortcuts: List<String>): Boolean { calls += "dynamic $shortcuts"; return dynamicAccepted }
            override fun update(shortcuts: List<String>): Boolean { calls += "update $shortcuts"; return updateAccepted }
            override fun disable(ids: List<String>) { calls += "disable $ids" }
        }
        val plan = ShortcutPlan(returning = listOf("back"), dynamic = listOf("a", "b"), beyond = listOf("pinned"), removed = listOf("gone"))
        val ok = FakeCalls(dynamicAccepted = true, updateAccepted = true)
        assertTrue(plan.applyTo(ok))
        assertEquals(listOf("enable [back]", "dynamic [a, b]", "update [pinned]", "disable [gone]"), ok.calls)
        // The rate limit refusing the home screen update keeps the old signature, so it is retried.
        val updateRefused = FakeCalls(dynamicAccepted = true, updateAccepted = false)
        assertFalse(plan.applyTo(updateRefused))
        assertEquals(listOf("enable [back]", "dynamic [a, b]", "update [pinned]"), updateRefused.calls)
        assertFalse(plan.applyTo(FakeCalls(dynamicAccepted = false, updateAccepted = true)))
        // Nothing outside the dynamic list: no update call is needed.
        val dynamicOnly = FakeCalls(dynamicAccepted = true, updateAccepted = false)
        assertTrue(ShortcutPlan(emptyList(), listOf("a"), emptyList<String>(), emptyList()).applyTo(dynamicOnly))
        assertEquals(listOf("dynamic [a]"), dynamicOnly.calls)
    }

    @Test
    fun pendingJob_resetQueuesAJobThatAShutDownExecutorDropped() {
        val job = PendingJob()
        val runs = AtomicInteger()
        val old = Executors.newSingleThreadScheduledExecutor()
        job.schedule(old, 60_000L) { runs.incrementAndGet() }
        // A refused hot reload: shutdownNow() drops the delayed run, whose pending mark stays set.
        assertEquals(1, old.shutdownNow().size)
        val replacement = Executors.newSingleThreadScheduledExecutor()
        try {
            val ran = CountDownLatch(1)
            job.schedule(replacement, 0L) { ran.countDown() }
            assertFalse(ran.await(200, TimeUnit.MILLISECONDS))
            job.reset()
            job.schedule(replacement, 0L) { ran.countDown() }
            assertTrue(ran.await(5, TimeUnit.SECONDS))
            assertEquals(0, runs.get())
            // A run that went through clears its own mark.
            val again = CountDownLatch(1)
            job.schedule(replacement, 0L) { again.countDown() }
            assertTrue(again.await(5, TimeUnit.SECONDS))
        } finally {
            replacement.shutdownNow()
        }
    }

    @Test
    fun describeError_omitsMessages() {
        val error = InvocationTargetException(IllegalStateException("card 6222 0000 1234"))
        val text = describeError(error)
        assertEquals("java.lang.reflect.InvocationTargetException <- java.lang.IllegalStateException", text)
        assertFalse(text.contains("6222"))
        assertEquals("java.lang.IllegalArgumentException", describeError(IllegalArgumentException("aid=A000")))
        assertEquals("none", describeError(null))
    }

    @Test
    fun dexkitCache_hotReloadAndDiskHitsNeverLoadNative() {
        val dir = Files.createTempDirectory("cardpinner-cache-hit").toFile()
        try {
            val apk = File(dir, "base.apk").apply { writeText("test APK fingerprint") }
            val cached = descriptors.copy(
                apkPath = apk.path, apkLastModified = apk.lastModified(), apkLength = apk.length(),
                daemonDefaultClass = null, daemonDefaultMethod = null, daemonDefaultParamCount = 0,
                nfcSimpleSwipeClass = null, nfcSimpleSwipeMethod = null,
                modeClass = "com.miui.tsmclient.entity.TestPageMode"
            )
            var nativeLoads = 0
            val messages = mutableListOf<String>()
            val resolver = DexKitResolver(javaClass.classLoader!!, apk.path, dir.path,
                loadNative = { nativeLoads++; error("Native must not load on cache hit") }
            ) { _, message, _ -> messages += message }
            assertEquals(cached, resolver.resolve(cached.toJson()))
            assertCacheLog(messages, "hot reload cache")
            val cacheFile = File(dir, "cache/card_pinner_dexkit_v3.json")
            cacheFile.writeText(cached.toJson())
            messages.clear()
            assertEquals(cached, resolver.resolve())
            assertCacheLog(messages, "disk cache")
            // A cached renamed method also resolves without touching the native bridge.
            val renamed = cached.copy(buildStackMethod = "renamedStack")
            assertEquals(renamed, resolver.resolve(renamed.toJson()))
            assertEquals(0, nativeLoads)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun dexkitCache_staleMembersAndApkChangesRescanAndNativeFailureKeepsCore() {
        val dir = Files.createTempDirectory("cardpinner-cache-stale").toFile()
        try {
            val apk = File(dir, "base.apk").apply { writeText("test APK fingerprint") }
            val cached = TsmTargetDescriptors(
                apkPath = apk.path, apkLastModified = apk.lastModified(), apkLength = apk.length(),
                buildStackMethod = "buildStackItemListByEventSource",
                modeClass = "com.miui.tsmclient.entity.TestPageMode", modeEventSourceField = "source"
            )
            var nativeLoads = 0
            val messages = mutableListOf<String>()
            val resolver = DexKitResolver(javaClass.classLoader!!, apk.path, dir.path,
                loadNative = { nativeLoads++; throw UnsatisfiedLinkError("Test: DexKit unavailable") }
            ) { _, message, _ -> messages += message }
            val stale = listOf(
                cached.copy(modeEventSourceField = "removedField"),
                cached.copy(modeEventSourceField = "wrongType"),
                cached.copy(modeAidField = "removedAid"),
                cached.copy(modeIsIslandMethod = "removedMethod"),
                cached.copy(modeClass = "removed.Mode"),
                cached.copy(buildStackMethod = "removedBuild"),
                cached.copy(daemonDefaultClass = "com.miui.tsmclient.service.DaemonService",
                    daemonDefaultMethod = "removedDefault", daemonDefaultParamCount = 4),
                cached.copy(nfcSimpleSwipeClass = "com.miui.tsmclient.service.NfcEventMonitorService",
                    nfcSimpleSwipeMethod = "removedSwipe"),
                cached.copy(cardFaceModelClass = "com.miui.tsmclient.util.FakeFaceModels",
                    cardFaceModelMethod = "removedFactory"),
                cached.copy(seCardsClass = SE_CARDS, seInitMethod = "removedInit", seActivateMethod = "e4",
                    seDeactivateMethod = "k4", seInitTriggerMethod = "j"),
                cached.copy(seCardsClass = SE_CARDS, seInitMethod = "A3"),
                cached.copy(apkPath = apk.path + ".old"),
                cached.copy(apkLastModified = apk.lastModified() + 1),
                cached.copy(apkLength = apk.length() + 1),
                cached.copy(schemaVersion = 2)
            )
            val cacheFile = File(dir, "cache/card_pinner_dexkit_v3.json")
            cacheFile.parentFile!!.mkdirs()
            for ((index, value) in stale.withIndex()) {
                cacheFile.writeText(value.toJson())
                val result = resolver.resolve(value.toJson())
                assertEquals(index + 1, nativeLoads)
                assertEquals(cached.buildStackMethod, result.buildStackMethod)
                assertEquals(cached.modeClass, result.modeClass)
                assertNull(result.daemonDefaultMethod)
                assertNull(result.nfcSimpleSwipeMethod)
                assertNull(result.modeEventSourceField)
                assertNull(result.cardFaceModelMethod)
                assertNull(result.seInitMethod)
                assertFalse(cacheFile.exists())
                assertTrue(messages.last().contains("using core reflection"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun cardItemJsonRoundTrip_preservesAllFields() {
        val original = listOf(
            CardItem(
                aid = "A0000000032005464D53484D4F43",
                cardId = "A0000000032005464D53484D4F43",
                cardName = "上海交通卡",
                cardSubName = "交通联合",
                cardType = "SPTC_MOT",
                cardGroupId = 1,
                isBankCard = false,
                isTransCard = true,
                isMiFareCard = false,
                isSecure = false,
                bankName = "",
                panLastDigits = ""
            ),
            CardItem(
                aid = "A0000003330101020001",
                cardId = "A0000003330101020001",
                cardName = "招商银行信用卡",
                cardSubName = "银联闪付",
                cardType = "BANKCARD",
                cardGroupId = 2,
                isBankCard = true,
                isTransCard = false,
                isMiFareCard = false,
                isSecure = true,
                bankName = "招商银行",
                panLastDigits = "8899",
                frontColor = "#9c9e9e"
            ),
            CardItem(
                aid = "F00000000102",
                cardId = "F00000000102",
                cardName = "小区门禁卡",
                cardSubName = "",
                cardType = "MIFARE",
                cardGroupId = 3,
                isBankCard = false,
                isTransCard = false,
                isMiFareCard = true,
                isSecure = false,
                bankName = "",
                panLastDigits = ""
            )
        )

        val json = CardItem.listToJson(original)
        val restored = CardItem.listFromJson(json)

        assertEquals(original, restored)
        assertEquals("招商银行 · 尾号 8899", restored[1].displayTitle())
        assertEquals("银行卡", restored[1].categoryLabel())
        assertEquals("交通卡", restored[0].categoryLabel())
        assertEquals("门禁卡", restored[2].categoryLabel())
        // Picker labels: the name and the number suffix are shown separately.
        assertEquals("招商银行", restored[1].displayName())
        assertEquals("小区门禁卡", restored[2].displayName())
        assertEquals("•••• 8899", restored[1].maskedNumber())
        assertEquals("尾号 8899", restored[1].numberLabel())
        assertNull(restored[0].maskedNumber())
        assertNull(restored[0].numberLabel())
        assertEquals(listOf(1, 0, 2), restored.map { it.categoryRank() })
        // Only #RRGGBB and #AARRGGBB colours survive, so the UI never fails to parse one.
        for (bad in listOf("red", "#12345", "#GGGGGG", "9c9e9e", " ")) assertEquals("", CardItem.normalizeColor(bad))
        assertEquals("#FF9c9e9e", CardItem.normalizeColor(" #FF9c9e9e "))
        val legacy = JSONObject(original[1].toJson().toString()).apply { remove("frontColor") }
        assertEquals(original[1].copy(frontColor = ""), CardItem.fromJson(legacy))
    }

    private val config = HookConfig(
        enabled = true,
        perEntryPins = true,
        rfOnPin = ScenarioPin(cardId = "rf", cardName = "交通卡"),
        doubleClickPin = ScenarioPin(cardAid = "power", isSecure = true),
        otherPin = ScenarioPin(cardId = "other")
    )

    @Test
    fun resolvePinForEvent_selectsIndependentScenarioPins() {
        assertEquals(config.rfOnPin, ModuleConfig.resolvePinForEvent(config, "key_rf_on", false, false))
        assertEquals(config.doubleClickPin, ModuleConfig.resolvePinForEvent(config, "double_click_power", false, false))
        assertEquals(config.otherPin, ModuleConfig.resolvePinForEvent(config, "com_miui_home", false, false))
        assertEquals(config.otherPin, ModuleConfig.resolvePinForEvent(config, null, false, false))
        assertEquals(config.otherPin, ModuleConfig.resolvePinForEvent(config, "", false, false))
        assertEquals(config.rfOnPin, config.pinFor(TriggerScenario.RF_ON))
        assertEquals(config.doubleClickPin, config.pinFor(TriggerScenario.DOUBLE_CLICK))
        assertEquals(config.otherPin, config.pinFor(TriggerScenario.OTHER))
    }

    @Test
    fun resolvePinForEvent_disabledOrExplicitLaunchNeverReorders() {
        for (source in listOf("key_rf_on", "double_click_power", "other", null)) {
            assertNull(ModuleConfig.resolvePinForEvent(config.copy(enabled = false), source, false, false))
            assertNull(ModuleConfig.resolvePinForEvent(config, source, true, false))
            assertNull(ModuleConfig.resolvePinForEvent(config, source, false, true))
            assertNull(ModuleConfig.resolvePinForEvent(config, source, true, true))
        }
    }

    @Test
    fun resolvePinForEvent_emptyPinOnlyDisablesItsOwnScenario() {
        val noRf = config.copy(rfOnPin = ScenarioPin())
        assertNull(ModuleConfig.resolvePinForEvent(noRf, "key_rf_on", false, false))
        assertEquals(config.doubleClickPin, ModuleConfig.resolvePinForEvent(noRf, "double_click_power", false, false))
        assertEquals(config.otherPin, ModuleConfig.resolvePinForEvent(noRf, "other", false, false))
        val noPower = config.copy(doubleClickPin = ScenarioPin())
        assertNull(ModuleConfig.resolvePinForEvent(noPower, "double_click_power", false, false))
        assertEquals(config.rfOnPin, ModuleConfig.resolvePinForEvent(noPower, "key_rf_on", false, false))
        val noOther = config.copy(otherPin = ScenarioPin())
        assertNull(ModuleConfig.resolvePinForEvent(noOther, null, false, false))
        assertEquals(config.rfOnPin, ModuleConfig.resolvePinForEvent(noOther, "key_rf_on", false, false))
    }

    @Test
    fun scenarioPin_requiresNonblankIdOrAid() {
        assertFalse(ScenarioPin(cardId = " ", cardAid = "\t", cardName = "name").hasCard())
        assertTrue(ScenarioPin(cardId = "id").hasCard())
        assertTrue(ScenarioPin(cardAid = "aid").hasCard())
        assertFalse(HookConfig().hasPinnedCard())
        assertFalse(HookConfig().enabled)
        assertTrue(HookConfig().skipIslandForBankCard)
        assertTrue(HookConfig().syncEseForNonSecure)
        assertFalse(HookConfig().stopTransitForBankCard)
    }

    @Test
    fun sharedPreferencesSchema_roundTripsEveryScenarioAndSettings() {
        val values = HashMap<String, Any?>()
        lateinit var editor: SharedPreferences.Editor
        editor = Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)
        ) { _, method, args ->
            when {
                method.name == "commit" -> true
                method.name.startsWith("put") -> {
                    values[args!![0] as String] = args[1]
                    editor
                }
                else -> error("Unexpected editor call: ${method.name}")
            }
        } as SharedPreferences.Editor
        val prefs = Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(SharedPreferences::class.java)
        ) { _, method, args ->
            when (method.name) {
                "edit" -> editor
                "contains" -> values.containsKey(args!![0])
                "getString", "getBoolean", "getInt" -> values[args!![0]] ?: args[1]
                else -> error("Unexpected preference call: ${method.name}")
            }
        } as SharedPreferences
        assertEquals(HookConfig(), ModuleConfig.fromSharedPreferences(prefs))
        val original = config.copy(
            unifiedPin = ScenarioPin("all-id", "all-aid", "通用", false, 4),
            rfOnPin = ScenarioPin("rf-id", "rf-aid", "公交", false, 1),
            doubleClickPin = ScenarioPin("bank-id", "bank-aid", "银行", true, 2),
            otherPin = ScenarioPin("door-id", "door-aid", "门禁", false, 3),
            skipIslandForBankCard = false,
            syncEseForNonSecure = false,
            stopTransitForBankCard = true,
            transitCheckId = "check-1",
            eseSyncRequest = EseSyncRequest("request-1", "rf-aid"),
            cardSyncRequestId = "sync-1",
            verboseLogging = true,
            logRequestId = "logs-1"
        )
        assertTrue(ModuleConfig.writeConfig(prefs.edit(), original).commit())
        assertEquals(original, ModuleConfig.fromSharedPreferences(prefs))
        // Per-entry pins written while the shared pin is active stay untouched.
        val shared = original.copy(perEntryPins = false)
        ModuleConfig.writeConfig(prefs.edit(), shared).commit()
        assertEquals(shared, ModuleConfig.fromSharedPreferences(prefs))
        val cleared = original.copy(rfOnPin = ScenarioPin())
        ModuleConfig.writeConfig(prefs.edit(), cleared).commit()
        assertEquals(cleared, ModuleConfig.fromSharedPreferences(prefs))
        assertFalse(values.containsKey(ModuleConfig.KEY_SYNCED_CARDS_JSON))
        assertFalse(values.containsKey(ModuleConfig.KEY_SYNCED_CARDS_TIME))
        assertFalse(values.containsKey(ModuleConfig.KEY_TARGET_VERSION_NAME))

        // Preferences from before the per-entry switch derive the mode from the stored pins.
        values.remove(ModuleConfig.KEY_PER_ENTRY_PINS)
        val legacy = ModuleConfig.fromSharedPreferences(prefs)
        assertTrue(legacy.perEntryPins)
        assertEquals(cleared.doubleClickPin, legacy.unifiedPin)
    }

    @Test
    fun rotateCardToFirst_movesTargetWithoutCallingRemoveInt() {
        class NoRemoveList(initial: List<String>) : ArrayList<String>(initial) {
            override fun removeAt(index: Int): String {
                throw AssertionError("remove(int) must not be called on StackItemList")
            }
        }

        val list = NoRemoveList(listOf("transit", "door", "bank", "other"))
        val moved = ModuleConfig.rotateCardToFirst(list) { it == "bank" }

        assertTrue(moved)
        assertEquals(listOf("bank", "transit", "door", "other"), list.toList())

        // Already at index 0 -> no-op returns true
        assertTrue(ModuleConfig.rotateCardToFirst(list) { it == "bank" })
        assertEquals(listOf("bank", "transit", "door", "other"), list.toList())

        // Missing -> returns false, list unchanged
        assertFalse(ModuleConfig.rotateCardToFirst(list) { it == "missing" })
        assertEquals(listOf("bank", "transit", "door", "other"), list.toList())
    }
}
