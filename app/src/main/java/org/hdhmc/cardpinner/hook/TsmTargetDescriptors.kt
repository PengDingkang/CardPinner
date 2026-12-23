package org.hdhmc.cardpinner.hook

import org.json.JSONObject
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** Only classloader-neutral names cross disk and hot-reload boundaries. */
data class TsmTargetDescriptors(
    val schemaVersion: Int = SCHEMA_VERSION,
    val apkPath: String,
    val apkLastModified: Long,
    val apkLength: Long,
    val buildStackMethod: String? = null,
    val daemonDefaultClass: String? = null,
    val daemonDefaultMethod: String? = null,
    val daemonDefaultParamCount: Int = 0,
    val nfcSimpleSwipeClass: String? = null,
    val nfcSimpleSwipeMethod: String? = null,
    val modeClass: String? = null,
    val modeEventSourceField: String? = null,
    val modeAidField: String? = null,
    val modeIsIslandMethod: String? = null,
    /** Static factory that turns a card face URL into tsmclient's Glide model object. */
    val cardFaceModelClass: String? = null,
    val cardFaceModelMethod: String? = null,
    /**
     * tsmclient's eSE card binder (an InternalDaemonService inner class): its INIT_SE_CARDS
     * handler, single-card activation and deactivation. Resolved all together or not at all.
     */
    val seCardsClass: String? = null,
    val seInitMethod: String? = null,
    val seActivateMethod: String? = null,
    val seDeactivateMethod: String? = null,
    /** DaemonService's static INIT_SE_CARDS sender, (Context, Bundle). */
    val seInitTriggerMethod: String? = null
) {
    fun matches(apkPath: String, apkLastModified: Long, apkLength: Long): Boolean =
        schemaVersion == SCHEMA_VERSION && this.apkPath.isNotBlank() && this.apkPath == apkPath &&
            this.apkLastModified == apkLastModified && this.apkLength == apkLength

    fun toJson(): String = JSONObject().apply {
        put("schemaVersion", schemaVersion)
        put("apkPath", apkPath)
        put("apkLastModified", apkLastModified)
        put("apkLength", apkLength)
        put("buildStackMethod", buildStackMethod ?: JSONObject.NULL)
        put("daemonDefaultClass", daemonDefaultClass ?: JSONObject.NULL)
        put("daemonDefaultMethod", daemonDefaultMethod ?: JSONObject.NULL)
        put("daemonDefaultParamCount", daemonDefaultParamCount)
        put("nfcSimpleSwipeClass", nfcSimpleSwipeClass ?: JSONObject.NULL)
        put("nfcSimpleSwipeMethod", nfcSimpleSwipeMethod ?: JSONObject.NULL)
        put("modeClass", modeClass ?: JSONObject.NULL)
        put("modeEventSourceField", modeEventSourceField ?: JSONObject.NULL)
        put("modeAidField", modeAidField ?: JSONObject.NULL)
        put("modeIsIslandMethod", modeIsIslandMethod ?: JSONObject.NULL)
        put("cardFaceModelClass", cardFaceModelClass ?: JSONObject.NULL)
        put("cardFaceModelMethod", cardFaceModelMethod ?: JSONObject.NULL)
        put("seCardsClass", seCardsClass ?: JSONObject.NULL)
        put("seInitMethod", seInitMethod ?: JSONObject.NULL)
        put("seActivateMethod", seActivateMethod ?: JSONObject.NULL)
        put("seDeactivateMethod", seDeactivateMethod ?: JSONObject.NULL)
        put("seInitTriggerMethod", seInitTriggerMethod ?: JSONObject.NULL)
    }.toString()

    /** The eSE card symbols, which are only usable as a complete set. */
    fun seSymbols(): List<String?> =
        listOf(seCardsClass, seInitMethod, seActivateMethod, seDeactivateMethod, seInitTriggerMethod)

    companion object {
        /** Bumped whenever a symbol is added, so older caches trigger one fresh scan. */
        const val SCHEMA_VERSION = 3

        fun fromJson(json: String?): TsmTargetDescriptors? {
            if (json.isNullOrBlank()) return null
            return runCatching {
                val obj = JSONObject(json)
                require(obj.get("schemaVersion") == SCHEMA_VERSION)
                fun name(key: String): String? {
                    if (!obj.has(key) || obj.isNull(key)) return null
                    return (obj.get(key) as? String ?: error("Invalid $key")).takeIf { it.isNotBlank() }
                }
                val count = if (obj.has("daemonDefaultParamCount")) {
                    obj.get("daemonDefaultParamCount") as? Int ?: error("Invalid daemonDefaultParamCount")
                } else 0
                require(count in listOf(0, 3, 4))
                TsmTargetDescriptors(
                    apkPath = obj.getString("apkPath"),
                    apkLastModified = obj.getLong("apkLastModified"),
                    apkLength = obj.getLong("apkLength"),
                    buildStackMethod = name("buildStackMethod"),
                    daemonDefaultClass = name("daemonDefaultClass"),
                    daemonDefaultMethod = name("daemonDefaultMethod"),
                    daemonDefaultParamCount = count,
                    nfcSimpleSwipeClass = name("nfcSimpleSwipeClass"),
                    nfcSimpleSwipeMethod = name("nfcSimpleSwipeMethod"),
                    modeClass = name("modeClass"),
                    modeEventSourceField = name("modeEventSourceField"),
                    modeAidField = name("modeAidField"),
                    modeIsIslandMethod = name("modeIsIslandMethod"),
                    cardFaceModelClass = name("cardFaceModelClass"),
                    cardFaceModelMethod = name("cardFaceModelMethod"),
                    seCardsClass = name("seCardsClass"),
                    seInitMethod = name("seInitMethod"),
                    seActivateMethod = name("seActivateMethod"),
                    seDeactivateMethod = name("seDeactivateMethod"),
                    seInitTriggerMethod = name("seInitTriggerMethod")
                )
            }.getOrNull()
        }
    }
}

/** Reflection-only validation; this code never touches the DexKit native bridge. */
internal object TsmDescriptorReflection {
    const val SWIPING = "com.miui.tsmclient.entity.SwipingCardList"
    const val CARD = "com.miui.tsmclient.entity.CardInfo"
    const val DAEMON = "com.miui.tsmclient.service.DaemonService"
    const val NFC = "com.miui.tsmclient.service.NfcEventMonitorService"
    /** Swipe page card view. Layouts name it, so the class name survives obfuscation. */
    const val SLIDE_VIEW = "com.miui.tsmclient.ui.widget.SlideView"
    const val BUILD_STACK = "buildStackItemListByEventSource"
    const val INIT_SE_CARDS = "com.miui.tsmclient.action.INIT_SE_CARDS"
    /** Log strings that identify the eSE card binder methods in every observed version. */
    const val SE_INIT_LOG = "InternalDaemonService initSeCards called"
    const val SE_ACTIVATE_LOG = "start activate card, card is keepActivated:"
    const val SE_DEACTIVATE_LOG = "start deactivate card"

    class SeCards(val init: Method, val activate: Method, val deactivate: Method, val trigger: Method)

    /**
     * tsmclient's eSE card methods, or null when none were resolved. Throws when only part of
     * the set is known or a signature no longer matches.
     */
    fun seCards(loader: ClassLoader, descriptors: TsmTargetDescriptors): SeCards? {
        val symbols = descriptors.seSymbols()
        if (symbols.all { it.isNullOrBlank() }) return null
        require(symbols.none { it.isNullOrBlank() }) { "Incomplete eSE card symbols" }
        val owner = type(loader, descriptors.seCardsClass!!)
        val context = type(loader, "android.content.Context")
        val boolean = Boolean::class.javaPrimitiveType!!
        fun Method.checked(returns: Class<*>, static: Boolean = false): Method = apply {
            require(returnType == returns && Modifier.isStatic(modifiers) == static)
            isAccessible = true
        }
        return SeCards(
            init = owner.getDeclaredMethod(descriptors.seInitMethod!!, type(loader, "android.content.Intent"))
                .checked(Void.TYPE),
            activate = owner.getDeclaredMethod(descriptors.seActivateMethod!!, type(loader, CARD),
                Long::class.javaPrimitiveType!!, boolean).checked(boolean),
            deactivate = owner.getDeclaredMethod(descriptors.seDeactivateMethod!!, context, boolean).checked(boolean),
            trigger = type(loader, DAEMON).getDeclaredMethod(descriptors.seInitTriggerMethod!!, context,
                type(loader, "android.os.Bundle")).checked(Void.TYPE, static = true)
        )
    }

    fun type(loader: ClassLoader, name: String): Class<*> = Class.forName(name, false, loader)

    fun buildStack(loader: ClassLoader, name: String? = null): Method =
        type(loader, SWIPING).declaredMethods.single { it.name == (name ?: BUILD_STACK) && it.parameterCount == 3 }
            .apply { isAccessible = true }

    fun daemon(loader: ClassLoader, descriptors: TsmTargetDescriptors): Method? {
        val name = descriptors.daemonDefaultMethod?.takeIf { it.isNotBlank() } ?: return null
        require(descriptors.daemonDefaultClass == DAEMON && descriptors.daemonDefaultParamCount in 3..4)
        val args = mutableListOf(type(loader, "android.content.Context"), type(loader, CARD), Boolean::class.javaPrimitiveType!!)
        if (descriptors.daemonDefaultParamCount == 4) args += type(loader, "android.os.Bundle")
        return type(loader, DAEMON).getDeclaredMethod(name, *args.toTypedArray()).apply {
            require(Modifier.isStatic(modifiers) && returnType == Void.TYPE)
            isAccessible = true
        }
    }

    fun nfc(loader: ClassLoader, descriptors: TsmTargetDescriptors): Method? {
        val name = descriptors.nfcSimpleSwipeMethod?.takeIf { it.isNotBlank() } ?: return null
        require(descriptors.nfcSimpleSwipeClass == NFC)
        return type(loader, NFC).getDeclaredMethod(name, type(loader, "android.content.Intent")).apply {
            require(returnType == Boolean::class.javaPrimitiveType)
            isAccessible = true
        }
    }

    fun faceModel(loader: ClassLoader, descriptors: TsmTargetDescriptors): Method? {
        val name = descriptors.cardFaceModelMethod?.takeIf { it.isNotBlank() } ?: return null
        val owner = descriptors.cardFaceModelClass?.takeIf { it.isNotBlank() } ?: error("Card face model class missing")
        return type(loader, owner).getDeclaredMethod(name, String::class.java).apply {
            require(Modifier.isStatic(modifiers) && returnType == Any::class.java)
            isAccessible = true
        }
    }

    /** The one non-static method of [type] with exactly this signature, or null. */
    fun uniqueMethod(type: Class<*>, returnType: Class<*>, vararg params: Class<*>): Method? =
        type.declaredMethods.filter {
            !Modifier.isStatic(it.modifiers) && it.returnType == returnType && it.parameterTypes.contentEquals(params)
        }.singleOrNull()?.apply { isAccessible = true }

    fun modeField(mode: Class<*>, name: String?): Field? = name?.takeIf { it.isNotBlank() }?.let {
        mode.getDeclaredField(it).apply {
            require(type == String::class.java && !Modifier.isStatic(modifiers))
            isAccessible = true
        }
    }

    fun island(mode: Class<*>, name: String?): Method? = name?.takeIf { it.isNotBlank() }?.let {
        mode.getDeclaredMethod(it).apply {
            require(returnType == Boolean::class.javaPrimitiveType && !Modifier.isStatic(modifiers))
            isAccessible = true
        }
    }

    fun validates(loader: ClassLoader, descriptors: TsmTargetDescriptors): Boolean = runCatching {
        descriptors.buildStackMethod?.takeIf { it.isNotBlank() }?.let { buildStack(loader, it) }
        val build = runCatching { buildStack(loader) }.getOrElse { buildStack(loader, descriptors.buildStackMethod) }
        require(descriptors.daemonDefaultClass.isNullOrBlank() == descriptors.daemonDefaultMethod.isNullOrBlank())
        require(!descriptors.daemonDefaultMethod.isNullOrBlank() || descriptors.daemonDefaultParamCount == 0)
        daemon(loader, descriptors)
        require(descriptors.nfcSimpleSwipeClass.isNullOrBlank() == descriptors.nfcSimpleSwipeMethod.isNullOrBlank())
        nfc(loader, descriptors)
        require(descriptors.cardFaceModelClass.isNullOrBlank() == descriptors.cardFaceModelMethod.isNullOrBlank())
        faceModel(loader, descriptors)
        seCards(loader, descriptors)
        val mode = build.parameterTypes[1]
        descriptors.modeClass?.takeIf { it.isNotBlank() }?.let { require(type(loader, it) == mode) }
        if (listOf(descriptors.modeEventSourceField, descriptors.modeAidField, descriptors.modeIsIslandMethod)
                .any { !it.isNullOrBlank() }) require(descriptors.modeClass == mode.name)
        modeField(mode, descriptors.modeEventSourceField)
        modeField(mode, descriptors.modeAidField)
        island(mode, descriptors.modeIsIslandMethod)
    }.isSuccess
}
