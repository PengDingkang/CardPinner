package org.hdhmc.cardpinner.hook

import android.annotation.SuppressLint
import android.util.Log
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.enums.MatchType
import org.luckypray.dexkit.query.matchers.MethodMatcher
import org.luckypray.dexkit.result.MethodData
import java.io.File
import java.lang.reflect.Modifier

class DexKitResolver(
    private val classLoader: ClassLoader,
    private val apkPath: String,
    private val dataDir: String,
    private val splitSourceDirs: List<String> = emptyList(),
    private val loadNative: () -> Unit = { System.loadLibrary("dexkit") },
    private val logger: (Int, String, Throwable?) -> Unit
) {
    // DexKit runs only on cold cache miss (APK scan, plus split fallback if targets are missing)
    // and each bridge is closed immediately via use {} instead of kept resident in memory.
    @SuppressLint("DuplicateCreateDexKit")
    fun resolve(savedCacheJson: String? = null): TsmTargetDescriptors {
        val started = System.nanoTime()
        val apk = File(apkPath)
        val fingerprint = TsmTargetDescriptors(
            apkPath = apkPath, apkLastModified = apk.lastModified(), apkLength = apk.length()
        )
        val cacheFile = cacheFile()
        fun validated(json: String?): TsmTargetDescriptors? = TsmTargetDescriptors.fromJson(json)?.takeIf {
            it.matches(apkPath, fingerprint.apkLastModified, fingerprint.apkLength) &&
                TsmDescriptorReflection.validates(classLoader, it)
        }
        validated(savedCacheJson)?.let {
            logResult("hot reload cache", started, it)
            return it
        }
        val diskJson = runCatching { cacheFile?.takeIf { it.isFile }?.readText() }.getOrNull()
        validated(diskJson)?.let {
            logResult("disk cache", started, it)
            return it
        }
        if (diskJson != null) runCatching { cacheFile?.delete() }

        // Retain the fast named reflection path even if native loading or every scan fails.
        val core = runCatching { TsmDescriptorReflection.buildStack(classLoader) }.getOrNull()
        val fallback = fingerprint.copy(buildStackMethod = core?.name, modeClass = core?.parameterTypes?.get(1)?.name)
        return runCatching {
            // Deliberately after both cache returns: valid caches never load libdexkit.
            loadNative()
            var scanned = false
            var resolved = runCatching {
                DexKitBridge.create(apkPath).use { scan(it, fallback) }.also { scanned = true }
            }.onFailure { logger(Log.WARN, "DexKit APK scan failed", it) }.getOrDefault(fallback)
            if (splitSourceDirs.isNotEmpty() && resolved.hasMissingTargets()) {
                resolved = runCatching {
                    DexKitBridge.create(classLoader, true).use { scan(it, resolved) }.also { scanned = true }
                }.onFailure { logger(Log.WARN, "DexKit split/classloader scan failed", it) }.getOrDefault(resolved)
            }
            check(scanned) { "No DexKit scan completed" }
            check(TsmDescriptorReflection.validates(classLoader, resolved)) { "Resolved symbols failed reflection validation" }
            writeAtomically(cacheFile, resolved)
            logResult("scan", started, resolved)
            resolved
        }.getOrElse {
            logger(Log.WARN, "DexKit unavailable after ${elapsedMs(started)} ms; using core reflection and mode description fallback", it)
            fallback
        }
    }

    private fun cacheFile(): File? = runCatching {
        if (dataDir.isBlank()) return null
        val dir = File(dataDir, "cache")
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) return null
        File(dir, "card_pinner_dexkit_v${TsmTargetDescriptors.SCHEMA_VERSION}.json")
    }.getOrNull()

    private fun writeAtomically(cacheFile: File?, descriptors: TsmTargetDescriptors) {
        if (cacheFile == null) return
        runCatching {
            val temp = File.createTempFile("${cacheFile.name}.tmp.", null, cacheFile.parentFile)
            try {
                temp.writeText(descriptors.toJson())
                check(temp.renameTo(cacheFile)) { "Could not rename DexKit cache" }
            } finally {
                temp.delete()
            }
        }.onFailure { logger(Log.WARN, "Could not persist DexKit cache", it) }
    }

    private fun elapsedMs(started: Long): Long = (System.nanoTime() - started) / 1_000_000

    private fun logResult(source: String, started: Long, descriptors: TsmTargetDescriptors) {
        // Symbol dumps tell which tsmclient members were found. DEBUG: the module keeps them for
        // log exports and shows them in the LSPosed log only in detail mode.
        logger(Log.DEBUG, "DexKit $source: ${elapsedMs(started)} ms, symbols=${descriptors.toJson()}", null)
    }

    private fun TsmTargetDescriptors.hasMissingTargets(): Boolean =
        (listOf(buildStackMethod, daemonDefaultClass, daemonDefaultMethod, nfcSimpleSwipeClass,
            nfcSimpleSwipeMethod, modeClass, modeEventSourceField, modeAidField, modeIsIslandMethod,
            cardFaceModelClass, cardFaceModelMethod) + seSymbols())
            .any { it.isNullOrBlank() }

    private fun scan(bridge: DexKitBridge, seed: TsmTargetDescriptors): TsmTargetDescriptors {
        fun find(owner: String, matcher: MethodMatcher): List<MethodData> = bridge.findMethod(
            FindMethod.create().searchPackages(owner.substringBeforeLast('.'))
                .matcher(matcher.declaredClass(owner))
        ).toList()
        fun <T> optional(label: String, action: () -> T?): T? = runCatching(action)
            .onFailure { logger(Log.WARN, "DexKit could not resolve $label", it) }.getOrNull()

        val buildName = seed.buildStackMethod ?: optional("buildStack") {
            find(TsmDescriptorReflection.SWIPING, MethodMatcher.create().paramCount(3)
                .usingStrings(TsmDescriptorReflection.BUILD_STACK)).singleOrNull()?.name
        }
        val modeName = optional("mode class") {
            TsmDescriptorReflection.buildStack(classLoader, buildName).parameterTypes[1].name
        }
        val daemon = if (seed.daemonDefaultMethod != null) null else optional("daemonDefault") {
            fun matcher() = MethodMatcher.create().modifiers(Modifier.STATIC, MatchType.Contains).returnType("void")
            val primary = find(TsmDescriptorReflection.DAEMON, matcher().paramTypes(
                "android.content.Context", TsmDescriptorReflection.CARD, "boolean", "android.os.Bundle"
            ).usingStrings("com.miui.tsmclient.action.INIT_SE_CARDS"))
            primary.singleOrNull() ?: find(TsmDescriptorReflection.DAEMON,
                matcher().paramTypes("android.content.Context", TsmDescriptorReflection.CARD, "boolean")).singleOrNull()
        }
        val nfc = if (seed.nfcSimpleSwipeMethod != null) null else optional("nfcSimpleSwipe") {
            fun matcher() = MethodMatcher.create().returnType("boolean").paramTypes("android.content.Intent")
            fun cardCall(name: String) = MethodMatcher.create().declaredClass(TsmDescriptorReflection.CARD)
                .name(name).paramCount(0).returnType("boolean")
            val primary = find(TsmDescriptorReflection.NFC, matcher()
                .addInvoke(cardCall("isTransCard")).addInvoke(cardCall("isMiFareCard")))
            val preferred = primary.singleOrNull() ?: primary.filter { candidate -> candidate.usingStrings.any {
                it.contains("activateRecordAid") || it.contains("issuedTransCardsCount")
            } }.singleOrNull()
            preferred ?: run {
                listOf(" onHandleIntent activateRecordAid:", " onHandleIntent issuedTransCardsCount:")
                    .flatMap { find(TsmDescriptorReflection.NFC, matcher().usingStrings(it)) }
                    .distinctBy { it.descriptor }.singleOrNull()
            }
        }

        fun modeMethods(text: String, booleanNoArgs: Boolean = false): List<MethodData> {
            if (modeName == null) return emptyList()
            val matcher = MethodMatcher.create().usingStrings(text)
            if (booleanNoArgs) matcher.paramCount(0).returnType("boolean")
            return find(modeName, matcher).filter { !Modifier.isStatic(it.modifiers) }
        }
        fun uniqueStringField(methods: List<MethodData>): String? = methods.mapNotNull { method ->
            method.usingFields.map { it.field }.filter {
                it.declaredClassName == modeName && it.typeName == "java.lang.String" && !Modifier.isStatic(it.modifiers)
            }.distinctBy { it.name }.singleOrNull()?.name
        }.distinct().singleOrNull()

        val eventField = seed.modeEventSourceField ?: optional("mode event source") {
            uniqueStringField(modeMethods("double_click_power", true))
                ?: uniqueStringField(modeMethods("key_rf_on", true))
        }
        val aidField = seed.modeAidField ?: optional("mode AID") {
            val candidates = modeMethods("specific")
            val preferred = candidates.filter { it.paramTypeNames == listOf("com.miui.tsmclient.entity.CardGroupType") }
            uniqueStringField(preferred.ifEmpty { candidates })
        }
        val island = seed.modeIsIslandMethod ?: optional("mode island") {
            modeMethods("island_notification", true).singleOrNull()?.name
        }
        // SlideView hands each card face URL to a static (String) -> Object factory whose
        // result is the Glide model; its disk cache key locates tsmclient's cached image.
        val faceModel = if (seed.cardFaceModelMethod != null) null else optional("card face model") {
            val loader = find(TsmDescriptorReflection.SLIDE_VIEW, MethodMatcher.create().returnType("void")
                .paramTypes("android.content.Context", "java.lang.String", "int", "boolean")).singleOrNull()
            loader?.invokes?.filter {
                Modifier.isStatic(it.modifiers) && it.paramTypeNames == listOf("java.lang.String") &&
                    it.returnTypeName == "java.lang.Object"
            }?.distinctBy { it.descriptor }?.singleOrNull()
        }
        // The INIT_SE_CARDS handler names the binder class; its activation and deactivation
        // methods log fixed strings. Transit standby needs all five symbols, so it is all or none.
        val seCards = if (seed.seInitMethod != null) null else optional("eSE cards") {
            val init = bridge.findMethod(FindMethod.create().searchPackages("com.miui.tsmclient.service")
                .matcher(MethodMatcher.create().returnType("void").paramTypes("android.content.Intent")
                    .usingStrings(TsmDescriptorReflection.SE_INIT_LOG))).singleOrNull() ?: return@optional null
            val owner = init.declaredClassName
            val activate = find(owner, MethodMatcher.create().returnType("boolean")
                .paramTypes(TsmDescriptorReflection.CARD, "long", "boolean")
                .usingStrings(TsmDescriptorReflection.SE_ACTIVATE_LOG)).singleOrNull() ?: return@optional null
            val deactivate = find(owner, MethodMatcher.create().returnType("boolean")
                .paramTypes("android.content.Context", "boolean")
                .usingStrings(TsmDescriptorReflection.SE_DEACTIVATE_LOG)).singleOrNull() ?: return@optional null
            val trigger = find(TsmDescriptorReflection.DAEMON, MethodMatcher.create()
                .modifiers(Modifier.STATIC, MatchType.Contains).returnType("void")
                .paramTypes("android.content.Context", "android.os.Bundle")
                .usingStrings(TsmDescriptorReflection.INIT_SE_CARDS)).singleOrNull() ?: return@optional null
            listOf(owner, init.name, activate.name, deactivate.name, trigger.name)
        }
        return seed.copy(
            buildStackMethod = buildName,
            daemonDefaultClass = seed.daemonDefaultClass ?: daemon?.declaredClassName,
            daemonDefaultMethod = seed.daemonDefaultMethod ?: daemon?.name,
            daemonDefaultParamCount = if (daemon != null) daemon.paramCount else seed.daemonDefaultParamCount,
            nfcSimpleSwipeClass = seed.nfcSimpleSwipeClass ?: nfc?.declaredClassName,
            nfcSimpleSwipeMethod = seed.nfcSimpleSwipeMethod ?: nfc?.name,
            modeClass = modeName,
            modeEventSourceField = eventField,
            modeAidField = aidField,
            modeIsIslandMethod = island,
            cardFaceModelClass = seed.cardFaceModelClass ?: faceModel?.declaredClassName,
            cardFaceModelMethod = seed.cardFaceModelMethod ?: faceModel?.name,
            seCardsClass = seed.seCardsClass ?: seCards?.get(0),
            seInitMethod = seed.seInitMethod ?: seCards?.get(1),
            seActivateMethod = seed.seActivateMethod ?: seCards?.get(2),
            seDeactivateMethod = seed.seDeactivateMethod ?: seCards?.get(3),
            seInitTriggerMethod = seed.seInitTriggerMethod ?: seCards?.get(4)
        )
    }
}
