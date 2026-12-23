package org.hdhmc.cardpinner.feedback

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import org.hdhmc.cardpinner.BuildConfig
import org.hdhmc.cardpinner.config.ModuleConfig
import org.hdhmc.cardpinner.config.ModulePrefs
import org.hdhmc.cardpinner.config.TriggerScenario
import org.hdhmc.cardpinner.ui.ModuleState
import java.io.IOException
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Runs a log export: asks every running hooked process for its lines, waits for them, builds
 * the report and writes it to the document the user picked. Off the main thread.
 */
internal object LogExporter {
    /** How long the hooked processes get to answer. They normally answer within a second. */
    private const val WAIT_MS = 4000L

    private val worker: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "CardPinner-log-export").apply { isDaemon = true }
    }

    /** What the export got: whether the file was written, and how many processes answered of those running. */
    data class Outcome(val written: Boolean, val running: Int, val answered: Int)

    /** Exports to [uri] and calls [onDone] on the worker thread. */
    fun export(context: Context, uri: Uri, onDone: (Outcome) -> Unit) {
        val app = context.applicationContext
        worker.execute { onDone(run(app, uri)) }
    }

    private fun run(context: Context, uri: Uri): Outcome {
        val prefs = ModulePrefs(context)
        val state = ModuleState.read()
        val connected = state as? ModuleState.Connected
        val running = connected?.runningTargets.orEmpty()
        // Collect first, then ask, so an answer that comes quickly is not missed.
        val requestId = UUID.randomUUID().toString()
        LogCollector.start(requestId)
        prefs.requestLogs(requestId)
        val logs = if (running.isEmpty()) emptyList() else LogCollector.await(requestId, running, WAIT_MS)

        val config = prefs.getHookConfig()
        val cards = prefs.getSyncedCards()
        val secrets = LogScrubber.secretsOf(buildList {
            for (card in cards) addAll(listOf(card.aid, card.cardId, card.cardName, card.cardSubName, card.bankName, card.panLastDigits))
            for (pin in TriggerScenario.entries.map { config.entryPin(it) } + config.unifiedPin) {
                addAll(listOf(pin.cardId, pin.cardAid, pin.cardName))
            }
            add(config.eseSyncRequest.aid)
            add(prefs.getEseSyncResult()?.aid)
            addAll(prefs.getCardAliases().values())
        })
        val text = FeedbackReport.build(ReportInput(
            exportedAt = System.currentTimeMillis(),
            zone = ZoneId.systemDefault(),
            module = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}, ${BuildConfig.BUILD_TYPE})",
            target = targetVersion(context),
            device = "${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}) · Android ${Build.VERSION.RELEASE} " +
                "(API ${Build.VERSION.SDK_INT}) · ${Build.VERSION.INCREMENTAL}",
            framework = connected?.let { "${it.framework} ${it.frameworkVersion} · API ${it.apiVersion}" }
                ?: (state as? ModuleState.Error)?.let { "不可用" },
            scoped = connected?.scoped,
            runningTargets = running,
            config = config,
            cards = cards,
            cardsSyncedAt = prefs.getSyncedCardsTime(),
            transitResult = prefs.getTransitStandbyResult(),
            eseResult = prefs.getEseSyncResult(),
            logs = logs,
            secrets = secrets
        ))
        val written = try {
            context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray(Charsets.UTF_8)) } != null
        } catch (_: IOException) {
            false
        } catch (_: RuntimeException) {
            // SecurityException, or a provider that does not support truncation.
            false
        }
        return Outcome(written, running.size, logs.count { it.process in running })
    }

    private fun targetVersion(context: Context): String? = try {
        context.packageManager.getPackageInfo(ModuleConfig.TARGET_PACKAGE, 0).let { "${it.versionName} (${it.longVersionCode})" }
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }
}
