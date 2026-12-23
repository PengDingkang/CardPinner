package org.hdhmc.cardpinner.hook

import android.content.Context
import org.hdhmc.cardpinner.art.CardArtFiles
import org.hdhmc.cardpinner.config.ModuleConfig
import org.hdhmc.cardpinner.config.ScenarioPin
import org.hdhmc.cardpinner.model.CardItem
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * One cache per target classloader; no member discovery in the swipe path.
 *
 * Only the members needed to reorder the swipe stack are required. Every other feature is
 * resolved on its own, so a renamed member disables that feature instead of every hook.
 */
class TsmReflectionCache(
    private val classLoader: ClassLoader,
    descriptors: TsmTargetDescriptors
) {
    private val missing = mutableListOf<String>()

    /** Labels of optional members or features that this target version lacks. */
    val missingFeatures: List<String> get() = missing.toList()

    private fun target(name: String): Class<*> = Class.forName(name, false, classLoader)

    private fun field(type: Class<*>, name: String): Field {
        var current: Class<*>? = type
        while (current != null) {
            val searchClass = current
            val found = runCatching { searchClass.getDeclaredField(name) }.getOrNull()
            if (found != null) return found.apply { isAccessible = true }
            current = current.superclass
        }
        throw NoSuchFieldException("${type.name}#$name")
    }

    private fun method(type: Class<*>, name: String, vararg args: Class<*>): Method =
        type.getDeclaredMethod(name, *args).apply { isAccessible = true }

    private fun <T> optional(label: String, resolve: () -> T?): T? = try {
        resolve() ?: run { missing += label; null }
    } catch (_: ReflectiveOperationException) {
        missing += label
        null
    } catch (_: LinkageError) {
        missing += label
        null
    } catch (_: RuntimeException) {
        missing += label
        null
    }

    // Core: required to reorder the stack.
    val buildStack: Method = runCatching { TsmDescriptorReflection.buildStack(classLoader) }
        .getOrElse { TsmDescriptorReflection.buildStack(classLoader, descriptors.buildStackMethod) }
    val cardInfo: Class<*> = target(TsmDescriptorReflection.CARD)
    private val aid: Field? = optional("CardInfo#mAid") { field(cardInfo, "mAid") }
    private val getCardId: Method? = optional("CardInfo#getCardId") { method(cardInfo, "getCardId") }

    init {
        if (aid == null && getCardId == null) {
            throw NoSuchFieldException("${cardInfo.name} exposes neither mAid nor getCardId()")
        }
    }

    // Infer the mode class from the signature, avoiding a hardcoded package/obfuscated name.
    val switchCardPageMode: Class<*> = buildStack.parameterTypes[1]
    private val modeEventSourceField = optional("mode event source") {
        TsmDescriptorReflection.modeField(switchCardPageMode, descriptors.modeEventSourceField)
    }
    private val modeAidField = optional("mode AID") {
        TsmDescriptorReflection.modeField(switchCardPageMode, descriptors.modeAidField)
    }
    private val modeIsIslandMethod = optional("mode island") {
        TsmDescriptorReflection.island(switchCardPageMode, descriptors.modeIsIslandMethod)
    }

    // Optional hook targets.
    val swipingConstructor: Constructor<*>? = optional("SwipingCardList(Context, List)") {
        target(TsmDescriptorReflection.SWIPING)
            .getDeclaredConstructor(Context::class.java, List::class.java)
            .apply { isAccessible = true }
    }
    val appOnCreate: Method? = optional("App#onCreate") { method(target("com.miui.tsmclient.App"), "onCreate") }
    val nfcSimpleSwipe: Method? = optional("NFC simple swipe") { TsmDescriptorReflection.nfc(classLoader, descriptors) }

    // Members shared by card extraction and eSE sync.
    private val isSecure: Method? = optional("CardInfo#isSecure") { method(cardInfo, "isSecure") }
    private val cardGroupId: Field? = optional("CardInfo#mCardGroupId") { field(cardInfo, "mCardGroupId") }

    /** Null when card snapshots cannot be built for this target version. */
    val extractor: CardExtractor? = optional("card extraction") {
        val readAid = aid ?: return@optional null
        val readSecure = isSecure ?: return@optional null
        CardExtractor(
            aid = readAid,
            getCardId = getCardId,
            isVisible = method(cardInfo, "isVisibleInSwipingCardActivity"),
            canSwipe = method(cardInfo, "isCanSwipe"),
            isTransCard = method(cardInfo, "isTransCard"),
            isBankCard = method(cardInfo, "isBankCard"),
            isSecure = readSecure,
            cardName = optional("CardInfo#mCardName") { field(cardInfo, "mCardName") },
            cardSubName = optional("CardInfo#mCardSubName") { field(cardInfo, "mCardSubName") },
            cardType = optional("CardInfo#mCardType") { field(cardInfo, "mCardType") },
            cardGroupId = cardGroupId,
            hasIssue = optional("CardInfo#mHasIssue") { field(cardInfo, "mHasIssue") },
            isMiFareCard = optional("CardInfo#isMiFareCard") { method(cardInfo, "isMiFareCard") },
            bankFields = optional("BankCardInfo fields") {
                val bank = target("com.miui.tsmclient.entity.BankCardInfo")
                BankFields(
                    vcStatus = optional("BankCardInfo#mVCStatus") { field(bank, "mVCStatus") },
                    bankName = optional("BankCardInfo#mBankName") { field(bank, "mBankName") },
                    panLastDigits = optional("BankCardInfo#mPanLastDigits") { field(bank, "mPanLastDigits") },
                    frontColor = optional("BankCardInfo#mCardFrontColor") { field(bank, "mCardFrontColor") }
                )
            } ?: BankFields(null, null, null, null)
        )
    }

    /**
     * Swipe page card faces. The card stack binds each card to a SlideView, which hands the
     * face URL to Glide through tsmclient's model factory. All three parts must resolve.
     */
    val cardFaceBind: Method?
    val cardFaceLoad: Method?
    val cardFaces: CardFaceCache?

    init {
        val faces = optional("card faces") {
            val slideView = target(TsmDescriptorReflection.SLIDE_VIEW)
            val bind = TsmDescriptorReflection.uniqueMethod(slideView, Void.TYPE, cardInfo) ?: return@optional null
            val load = TsmDescriptorReflection.uniqueMethod(slideView, Void.TYPE,
                Context::class.java, String::class.java, Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!)
                ?: return@optional null
            val model = TsmDescriptorReflection.faceModel(classLoader, descriptors) ?: return@optional null
            Triple(bind, load, CardFaceCache(model))
        }
        cardFaceBind = faces?.first
        cardFaceLoad = faces?.second
        cardFaces = faces?.third
    }

    private val managerInstance: Method? = optional("CardInfoManager#getInstance") {
        method(target("com.miui.tsmclient.entity.CardInfoManager"), "getInstance", Context::class.java)
    }

    /** Null when tsmclient's full card list cannot be requested. */
    val cardLister: CardLister? = optional("manual card sync") {
        val instance = managerInstance ?: return@optional null
        val getAll = instance.declaringClass.declaredMethods.singleOrNull {
            it.name == "getAll" && it.parameterCount == 1 &&
                it.parameterTypes[0].simpleName == "CacheLauncher"
        }?.apply { isAccessible = true } ?: return@optional null
        CardLister(instance, getAll)
    }

    /** Null when the eSE default card cannot be changed for this target version. */
    val eseDefault: EseDefault? = optional("eSE default sync") {
        val instance = managerInstance ?: return@optional null
        EseDefault(
            managerInstance = instance,
            getCardInfo = method(instance.declaringClass, "getCardInfo", String::class.java),
            isSecure = isSecure ?: return@optional null,
            cardGroupId = cardGroupId ?: return@optional null,
            daemonDefault = optional("eSE daemon default") { TsmDescriptorReflection.daemon(classLoader, descriptors) }
        )
    }

    /** Null when transit cards cannot be kept out of the eSE for this target version. */
    val transitStandby: TransitStandby? = optional("transit standby") {
        val se = TsmDescriptorReflection.seCards(classLoader, descriptors) ?: return@optional null
        val instance = managerInstance ?: return@optional null
        TransitStandby(
            se = se,
            managerInstance = instance,
            getCardInfo = method(instance.declaringClass, "getCardInfo", String::class.java),
            isTransCard = method(cardInfo, "isTransCard"),
            isSecure = isSecure ?: return@optional null,
            aid = aid ?: return@optional null
        )
    }

    // Swipe stack items wrap a CardInfo in a field of that type. Each wrapper class is looked up
    // once; a class without such a field (a placeholder, for example) only skips its own items.
    private val stackCardFields = ConcurrentHashMap<Class<*>, Field>()
    private val classesWithoutCard: MutableSet<Class<*>> = ConcurrentHashMap.newKeySet()

    private fun unwrap(item: Any): Any? {
        if (cardInfo.isInstance(item)) return item
        val type = item.javaClass
        stackCardFields[type]?.let { return it.get(item) }
        if (type in classesWithoutCard) return null
        var field: Field? = null
        var current: Class<*>? = type
        while (current != null && field == null) {
            field = current.declaredFields.firstOrNull { it.type == cardInfo }?.apply { isAccessible = true }
            current = current.superclass
        }
        if (field == null) classesWithoutCard += type else stackCardFields[type] = field
        return field?.get(item)
    }

    fun matches(item: Any, pin: ScenarioPin): Boolean {
        val card = unwrap(item) ?: return false
        val cardAid = aid?.get(card) as? String ?: ""
        // A null ID means IDs are unreadable here, which permits the AID fallback.
        val cardId = getCardId?.let { ModuleConfig.effectiveCardId(it.invoke(card) as? String, cardAid) }
        return ModuleConfig.pinMatches(pin, cardId, cardAid)
    }

    /** The same key as [CardItem.uniqueKey] of the extracted card, or null when it has none. */
    fun cardKey(card: Any): String? {
        if (!cardInfo.isInstance(card)) return null
        val cardAid = aid?.get(card) as? String ?: ""
        val id = getCardId?.let { ModuleConfig.effectiveCardId(it.invoke(card) as? String, cardAid) } ?: ""
        return id.ifBlank { cardAid }.ifBlank { null }
    }

    fun modeInfo(mode: Any): ModeInfo {
        val description by lazy { describeMode(mode.toString()) }
        fun member(field: Field?, fallback: () -> ModeMember?): ModeMember? =
            field?.let { runCatching { ModeMember(it.get(mode) as? String) }.getOrNull() } ?: fallback()
        val source = member(modeEventSourceField) { description.eventSource }
        val aid = member(modeAidField) { description.aid }
        val island = runCatching { modeIsIslandMethod?.invoke(mode) as? Boolean }.getOrNull()
        return modeInfoOf(source, aid, island)
    }

    class BankFields(val vcStatus: Field?, val bankName: Field?, val panLastDigits: Field?, val frontColor: Field?)

    class CardExtractor internal constructor(
        private val aid: Field,
        private val getCardId: Method?,
        private val isVisible: Method,
        private val canSwipe: Method,
        private val isTransCard: Method,
        private val isBankCard: Method,
        private val isSecure: Method,
        private val cardName: Field?,
        private val cardSubName: Field?,
        private val cardType: Field?,
        private val cardGroupId: Field?,
        private val hasIssue: Field?,
        private val isMiFareCard: Method?,
        private val bankFields: BankFields
    ) {
        private val cardInfo: Class<*> = aid.declaringClass

        private fun Field?.string(card: Any): String = this?.get(card) as? String ?: ""

        /** Returns null for cards the swipe page would not show; throws on reflection errors. */
        fun extract(card: Any?): CardItem? {
            if (card == null || !cardInfo.isInstance(card)) return null
            if (isVisible.invoke(card) != true || canSwipe.invoke(card) != true) return null
            val transit = isTransCard.invoke(card) == true
            val bank = isBankCard.invoke(card) == true
            if (transit && hasIssue != null && !hasIssue.getBoolean(card)) return null
            // Without mVCStatus the swipe page's own visibility checks above still apply.
            val vcStatus = bankFields.vcStatus
            if (bank && vcStatus != null && vcStatus.declaringClass.isInstance(card) && vcStatus.getInt(card) != 0) {
                return null
            }
            val cardAid = aid.get(card) as? String ?: ""
            // Leave the ID blank when IDs are unreadable, so the UI matches by AID like the hook.
            val id = if (getCardId == null) "" else {
                ModuleConfig.effectiveCardId(getCardId.invoke(card) as? String, cardAid)
            }
            if (cardAid.isBlank() && id.isBlank()) return null
            fun bankString(field: Field?): String =
                if (bank && field?.declaringClass?.isInstance(card) == true) field.string(card) else ""
            return CardItem(
                aid = cardAid, cardId = id,
                cardName = cardName.string(card),
                cardSubName = cardSubName.string(card),
                cardType = cardType.string(card),
                cardGroupId = cardGroupId?.getInt(card) ?: -1,
                isBankCard = bank, isTransCard = transit,
                isMiFareCard = isMiFareCard?.invoke(card) == true,
                isSecure = isSecure.invoke(card) == true,
                bankName = bankString(bankFields.bankName),
                panLastDigits = bankString(bankFields.panLastDigits),
                frontColor = CardItem.normalizeColor(bankString(bankFields.frontColor))
            )
        }
    }

    /**
     * Locates tsmclient's Glide data cache file for a card face URL. Both the model and its
     * disk cache key come from tsmclient's own code, so its key rules stay in effect.
     */
    class CardFaceCache internal constructor(private val modelFactory: Method) {
        private var keyClass: Class<*>? = null
        private var keyMethod: Method? = null

        /** Glide's data cache file for [url] under tsmclient's [cacheDir], whether or not it exists yet. */
        fun cacheFile(cacheDir: File, url: String): File? {
            val model = modelFactory.invoke(null, url) ?: return null
            val update = keyMethodFor(model.javaClass) ?: return null
            // Glide names a data cache entry after SHA-256 over the source key's cache key
            // bytes; the default empty signature adds nothing. DiskLruCache appends ".0".
            val digest = MessageDigest.getInstance("SHA-256")
            update.invoke(model, digest)
            val name = CardArtFiles.hex(digest.digest()) + ".0"
            return File(File(cacheDir, CardArtFiles.GLIDE_DISK_CACHE_DIR), name)
        }

        /** Key#updateDiskCacheKey(MessageDigest), the only such method a Glide model declares. */
        @Synchronized
        private fun keyMethodFor(type: Class<*>): Method? {
            if (keyClass == type) return keyMethod
            var current: Class<*>? = type
            var found: Method? = null
            while (current != null && current != Any::class.java && found == null) {
                found = current.declaredMethods.singleOrNull {
                    !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE &&
                        it.parameterTypes.contentEquals(arrayOf(MessageDigest::class.java))
                }?.apply { isAccessible = true }
                current = current.superclass
            }
            keyClass = type
            keyMethod = found
            return found
        }
    }

    class CardLister internal constructor(private val managerInstance: Method, private val getAll: Method) {
        fun all(context: Context): List<*>? = getAll.invoke(managerInstance.invoke(null, context), null) as? List<*>
    }

    class EseDefault internal constructor(
        private val managerInstance: Method,
        private val getCardInfo: Method,
        private val isSecure: Method,
        private val cardGroupId: Field,
        private val daemonDefault: Method?
    ) {
        fun card(context: Context, aid: String): Any? = getCardInfo.invoke(managerInstance.invoke(null, context), aid)

        /** Reads the live card's flag; never trust stored or requested metadata for security. */
        fun isNonSecure(card: Any): Boolean = isSecure.invoke(card) == false

        fun groupId(card: Any): Int = cardGroupId.getInt(card)

        fun activate(context: Context, card: Any): Boolean {
            val method = daemonDefault ?: return false
            return runCatching {
                when (method.parameterCount) {
                    4 -> method.invoke(null, context, card, false, null)
                    3 -> method.invoke(null, context, card, false)
                    else -> return false
                }
                true
            }.getOrDefault(false)
        }
    }

    /**
     * tsmclient's own eSE card selection (INIT_SE_CARDS), activation and deactivation, used to
     * keep transit cards inactive while a bank card is pinned. Every SE operation stays inside
     * tsmclient's methods, on the thread tsmclient already uses for it.
     */
    class TransitStandby internal constructor(
        se: TsmDescriptorReflection.SeCards,
        private val managerInstance: Method,
        private val getCardInfo: Method,
        private val isTransCard: Method,
        private val isSecure: Method,
        private val aid: Field
    ) {
        /** INIT_SE_CARDS handler on the binder; runs on the caller's binder thread. */
        val init: Method = se.init
        /** Activates one card; also used for cards the user selects on the swipe page. */
        val activate: Method = se.activate
        private val deactivate: Method = se.deactivate
        private val trigger: Method = se.trigger
        private val contextRef: Field? = init.declaringClass.declaredFields.firstOrNull {
            it.type == WeakReference::class.java && !Modifier.isStatic(it.modifiers)
        }?.apply { isAccessible = true }

        /** The context the binder itself uses, when it still has one. */
        fun contextOf(binder: Any): Context? = (contextRef?.get(binder) as? WeakReference<*>)?.get() as? Context

        fun aidOf(card: Any): String? = aid.get(card) as? String

        fun card(context: Context, aid: String): Any? = getCardInfo.invoke(managerInstance.invoke(null, context), aid)

        /** Live flags of the card; stored or requested metadata is never trusted here. */
        fun isTransit(card: Any): Boolean = isTransCard.invoke(card) == true

        fun isSecureCard(card: Any): Boolean = isSecure.invoke(card) == true

        /** tsmclient's deactivation of the card in its activation record. */
        fun deactivate(binder: Any, context: Context): Boolean = deactivate.invoke(binder, context, true) == true

        /** Sends INIT_SE_CARDS through DaemonService, the path tsmclient itself uses. */
        fun reinitialize(context: Context) {
            trigger.invoke(null, context, null)
        }
    }
}
