package org.hdhmc.cardpinner.feedback

import org.hdhmc.cardpinner.config.EseSyncResult
import org.hdhmc.cardpinner.config.HookConfig
import org.hdhmc.cardpinner.config.ModuleConfig
import org.hdhmc.cardpinner.config.ScenarioPin
import org.hdhmc.cardpinner.config.TransitStandbyResult
import org.hdhmc.cardpinner.config.TriggerScenario
import org.hdhmc.cardpinner.hook.shortId
import org.hdhmc.cardpinner.model.CardItem
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Log lines one hooked process sent for an export. */
data class ProcessLog(val process: String, val pid: Int, val text: String)

/**
 * The lines hooked processes send for the current export. Lives in the module app process:
 * CardSyncProvider adds what tsmclient sends, the export waits for it.
 */
object LogCollector {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var requestId = ""
    private val received = LinkedHashMap<String, ProcessLog>()

    /** Starts collecting for [id]; lines for earlier requests are dropped. */
    fun start(id: String) = lock.withLock {
        requestId = id
        received.clear()
    }

    /** Keeps [log] when it answers the current request. */
    fun receive(id: String, log: ProcessLog): Boolean = lock.withLock {
        if (id.isBlank() || id != requestId) return false
        received[log.process] = log
        changed.signalAll()
        true
    }

    /** Waits until every process in [expected] answered [id], or [timeoutMs] passed, and returns what arrived. */
    fun await(id: String, expected: Collection<String>, timeoutMs: Long): List<ProcessLog> = lock.withLock {
        var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (id == requestId && !received.keys.containsAll(expected) && left > 0) left = changed.awaitNanos(left)
        if (id == requestId) received.values.toList() else emptyList()
    }
}

/**
 * Last pass over exported log lines. The hooks never log card data; this still replaces every
 * value the module knows to be card data (synced cards, pins, aliases) and anything shaped
 * like an AID or hash, a URL or a long number, in case a line slipped through.
 */
object LogScrubber {
    const val HIDDEN = "<card>"
    private val URL = Regex("""\b[A-Za-z][A-Za-z0-9+.-]*://\S+""")
    /** Ten or more hex digits with at least one letter: AIDs, hashes. Plain numbers are left to [LONG_NUMBER]. */
    private val HEX = Regex("""(?<![0-9A-Za-z])(?=[0-9]*[A-Fa-f])[0-9A-Fa-f]{10,}(?![0-9A-Za-z])""")
    /** Card numbers and phone numbers. Log lines carry no epoch times, so nothing else is this long. */
    private val LONG_NUMBER = Regex("""(?<![0-9])[0-9]{11,}(?![0-9])""")

    /**
     * The values worth hiding: a name with a non-ASCII character needs two characters, any other
     * value four, so a one-letter alias or a short code does not wipe out ordinary log text.
     */
    fun secretsOf(values: Iterable<String?>): Set<String> = values.mapNotNull { it?.trim() }
        .filter { value -> value.length >= 4 || (value.length >= 2 && value.any { it.code > 0x7f }) }
        .toSet()

    fun scrub(text: String, secrets: Set<String>): String {
        var out = text
        for (secret in secrets.sortedByDescending { it.length }) {
            out = if (secret.all { it.code <= 0x7f }) {
                // Whole words only, so a card number suffix does not eat part of a pid or a time.
                Regex("(?<![0-9A-Za-z])${Regex.escape(secret)}(?![0-9A-Za-z])", RegexOption.IGNORE_CASE)
                    .replace(out, HIDDEN)
            } else {
                out.replace(secret, HIDDEN)
            }
        }
        out = URL.replace(out, "<url>")
        out = HEX.replace(out, "<hex>")
        return LONG_NUMBER.replace(out, "<number>")
    }
}

/** Everything an export shows. The screen gathers it, so building the text needs no Android calls. */
data class ReportInput(
    val exportedAt: Long,
    val zone: ZoneId,
    /** "0.1.0 (1, release)". */
    val module: String,
    /** tsmclient's installed version, or null when it is not installed. */
    val target: String?,
    /** Brand, model and system version only. */
    val device: String,
    /** Framework name, version and API, or null when the module is not active. */
    val framework: String?,
    val scoped: Boolean?,
    val runningTargets: List<String>,
    val config: HookConfig,
    val cards: List<CardItem>,
    val cardsSyncedAt: Long,
    val transitResult: TransitStandbyResult?,
    val eseResult: EseSyncResult?,
    val logs: List<ProcessLog>,
    val secrets: Set<String>
)

/**
 * The text of a log export: versions, device, framework, settings and the kind of card each
 * entry pins, card counts and the latest results, then each hooked process's lines. The
 * summary is built from switches, kinds and counts only, never from card names, numbers or
 * AIDs; the log lines go through [LogScrubber].
 */
object FeedbackReport {
    private val FILE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    private val FULL_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss xxx")
    private val SHORT_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm")

    fun fileName(timeMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        "card-pinner-log-${FILE_TIME.format(Instant.ofEpochMilli(timeMillis).atZone(zone))}.txt"

    fun build(input: ReportInput): String = buildString {
        fun time(millis: Long, format: DateTimeFormatter) = format.format(Instant.ofEpochMilli(millis).atZone(input.zone))
        fun onOff(value: Boolean) = if (value) "开" else "关"
        val config = input.config

        appendLine("刷卡置顶日志")
        appendLine("导出时间：${time(input.exportedAt, FULL_TIME)}")
        appendLine("模块：${input.module}")
        appendLine("小米智能卡：${input.target ?: "未安装"}")
        appendLine("设备：${input.device}")
        appendLine("框架：${input.framework ?: "未连接（模块未激活）"}")
        input.scoped?.let { appendLine("作用域：${if (it) "已包含小米智能卡" else "缺少小米智能卡"}") }
        appendLine("运行中的 Hook 进程：${input.runningTargets.joinToString().ifEmpty { "无" }}")
        appendLine()

        appendLine("[设置]")
        appendLine("刷卡时首位显示：${onOff(config.enabled)}")
        appendLine("按入口分别置顶：${onOff(config.perEntryPins)}")
        if (config.perEntryPins) {
            for (scenario in TriggerScenario.entries) {
                appendLine("置顶 · ${scenario.label}：${pinLabel(config.pinFor(scenario), input.cards)}")
            }
        } else {
            appendLine("置顶 · 所有入口：${pinLabel(config.unifiedPin, input.cards)}")
        }
        appendLine("跳过超级岛延时：${onOff(config.skipIslandForBankCard)}")
        appendLine("停用交通卡：${onOff(config.stopTransitForBankCard)}" +
            if (config.transitCheckId.isNotBlank()) " · 检查 ID ${shortId(config.transitCheckId)}" else "")
        appendLine("同步 eSE 默认卡：${onOff(config.syncEseForNonSecure)}")
        appendLine("详细日志：${onOff(config.verboseLogging)}")
        appendLine()

        appendLine("[卡片]")
        if (input.cards.isEmpty()) {
            appendLine("尚未同步卡片")
        } else {
            val counts = input.cards.sortedBy { it.categoryRank() }.groupingBy { it.categoryLabel() }.eachCount()
            appendLine("已同步 ${input.cards.size} 张（${counts.entries.joinToString(" · ") { "${it.key} ${it.value}" }}）" +
                if (input.cardsSyncedAt > 0) "，同步于 ${time(input.cardsSyncedAt, SHORT_TIME)}" else "")
        }
        appendLine()

        appendLine("[结果]")
        val transit = input.transitResult
        appendLine("停用交通卡：" + if (transit == null) "无" else "${transit.status.key} · ${time(transit.time, SHORT_TIME)} · " +
            "检查 ID ${shortId(transit.checkId)}（${if (transit.checkId == config.transitCheckId) "当前设置" else "旧设置"}）")
        val ese = input.eseResult
        appendLine("eSE 默认卡：" + if (ese == null) "无" else "${ese.status.key} · ${time(ese.time, SHORT_TIME)}")
        appendLine()

        appendLine("[日志] 手机本地时间；I 信息，W 警告，D 启动诊断，V 详细日志")
        val byProcess = input.logs.associateBy { it.process }
        val processes = (input.runningTargets + input.logs.map { it.process }).distinct()
        if (processes.isEmpty()) {
            appendLine("没有 Hook 日志：小米智能卡没有运行，或模块没有在其中生效。打开一次刷卡页后再导出。")
        }
        for (process in processes) {
            val log = byProcess[process]
            if (log == null) {
                appendLine("== $process ==")
                appendLine("（这个进程没有返回日志）")
            } else {
                appendLine("== $process (pid ${log.pid}) ==")
                appendLine(LogScrubber.scrub(log.text, input.secrets))
            }
            appendLine()
        }
    }

    /** The kind of card [pin] selects and whether it needs verification, from the synced cards. */
    private fun pinLabel(pin: ScenarioPin, cards: List<CardItem>): String {
        if (!pin.hasCard()) return "不置顶"
        val verify = if (pin.isSecure) "需验证" else "免验证"
        val card = cards.firstOrNull { ModuleConfig.pinMatches(pin, it) } ?: return "已选卡（$verify，不在已同步的卡片里）"
        return "${card.categoryLabel()}（$verify）"
    }
}
