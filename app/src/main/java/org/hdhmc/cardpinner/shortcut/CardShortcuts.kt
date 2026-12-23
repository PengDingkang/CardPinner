package org.hdhmc.cardpinner.shortcut

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Icon
import android.os.UserManager
import androidx.core.graphics.createBitmap
import org.hdhmc.cardpinner.R
import org.hdhmc.cardpinner.art.CardArtFiles
import org.hdhmc.cardpinner.art.CardArtStore
import org.hdhmc.cardpinner.config.CardAliases
import org.hdhmc.cardpinner.config.ModuleConfig
import org.hdhmc.cardpinner.config.ModulePrefs
import org.hdhmc.cardpinner.model.CardItem
import org.hdhmc.cardpinner.ui.faceGradientColors
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Launcher shortcuts, one per synced card in the picker's order. Each one opens tsmclient's
 * swipe page with only that card, through [CardShortcutActivity].
 */
object CardShortcuts {
    const val ACTION_OPEN_CARD = "org.hdhmc.cardpinner.action.OPEN_CARD"
    const val EXTRA_CARD_REF = "card_ref"
    private const val ID_PREFIX = "card_"
    /** Bump when icons or labels are drawn differently, so published shortcuts are rebuilt. */
    private const val FORMAT = 1
    /** tsmclient's swipe page action, the same one the double-click gesture sends. */
    private const val ACTION_SWIPE_PAGE = "com.miui.intent.action.DOUBLE_CLICK"
    /**
     * The swipe page copies this extra into SwitchCardPageMode. When it is set, SwipingCardList
     * builds a stack of the one card whose CardInfo.getCardId() equals it.
     */
    private const val EXTRA_SWIPE_CARD_ID = "aid"
    private const val DEBOUNCE_MS = 800L
    private const val CARD_ASPECT = 1.586f
    private const val ICON_BACKGROUND = 0xFFEEF2F7.toInt()

    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "CardPinner-shortcuts").apply { isDaemon = true }
    }
    private val lock = Any()
    private var pending: ScheduledFuture<*>? = null

    /** Opaque card reference, so the system's shortcut storage holds no card ID or AID. */
    fun refOf(card: CardItem): String = CardArtFiles.sha256Hex(card.uniqueKey().toByteArray(Charsets.UTF_8))

    fun shortcutId(card: CardItem): String = ID_PREFIX + refOf(card)

    /** The swipe page with only [card]. The snapshot's card ID is tsmclient's getCardId(). */
    fun swipePageIntent(card: CardItem): Intent = Intent(ACTION_SWIPE_PAGE)
        .setPackage(ModuleConfig.TARGET_PACKAGE)
        .putExtra(EXTRA_SWIPE_CARD_ID, card.uniqueKey())

    /** Republishes the shortcuts shortly. A card sync and the faces that follow it become one update. */
    fun requestRefresh(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            pending?.cancel(false)
            pending = worker.schedule({ refresh(app) }, DEBOUNCE_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun refresh(context: Context) {
        try {
            publish(context)
        } catch (_: RuntimeException) {
            // Only the shortcuts are affected; the next refresh tries again.
        }
    }

    private fun publish(context: Context) {
        if (!context.getSystemService(UserManager::class.java).isUserUnlocked) return
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return
        val prefs = ModulePrefs(context)
        val cards = prefs.getSyncedCards().sortedBy { it.categoryRank() }
        val aliases = prefs.getCardAliases()
        val store = CardArtStore(context)
        val dynamic = cards.take(manager.maxShortcutCountPerActivity)
        val signature = signatureOf(cards, aliases, store.hashes())
        if (signature == prefs.getShortcutSignature() && manager.dynamicShortcuts.size == dynamic.size) return
        // Updates from the background are rate limited; opening the app later catches up.
        if (manager.isRateLimitingActive) return

        val cardIds = cards.mapTo(HashSet()) { shortcutId(it) }
        val pinned = manager.pinnedShortcuts.filter { it.id.startsWith(ID_PREFIX) }
        val pinnedIds = pinned.mapTo(HashSet()) { it.id }
        // The system stores an adaptive bitmap at 1.5 times its icon size: 72dp of the 108dp layer.
        val iconSize = (max(manager.iconMaxWidth, manager.iconMaxHeight) * 1.5f).roundToInt().coerceIn(108, 432)
        val plan = ShortcutPlan(
            // A card that is back re-enables its home screen shortcut before the updates.
            returning = pinned.filter { !it.isEnabled && it.id in cardIds }.map { it.id },
            dynamic = dynamic.mapIndexed { rank, card -> build(context, card, aliases, store, iconSize, rank) },
            // Home screen shortcuts of cards past the dynamic limit get their new label and icon too.
            beyond = cards.drop(dynamic.size).filter { shortcutId(it) in pinnedIds }
                .mapIndexed { i, card -> build(context, card, aliases, store, iconSize, dynamic.size + i) },
            removed = pinned.filter { it.isEnabled && it.id !in cardIds }.map { it.id }
        )
        val disabledMessage = context.getString(R.string.shortcut_card_removed)
        val applied = plan.applyTo(object : ShortcutCalls<ShortcutInfo> {
            override fun enable(ids: List<String>) = manager.enableShortcuts(ids)
            override fun setDynamic(shortcuts: List<ShortcutInfo>) = manager.setDynamicShortcuts(shortcuts)
            override fun update(shortcuts: List<ShortcutInfo>) = manager.updateShortcuts(shortcuts)
            override fun disable(ids: List<String>) = manager.disableShortcuts(ids, disabledMessage)
        })
        // A step the rate limit refused is retried on the next refresh, so the signature waits.
        if (applied) prefs.setShortcutSignature(signature)
    }

    private fun signatureOf(cards: List<CardItem>, aliases: CardAliases, faces: Map<String, String>): String {
        val text = buildString {
            append(FORMAT)
            for (card in cards) {
                append('\n').append(card.uniqueKey())
                    .append('\u0000').append(aliases.nameOf(card))
                    .append('\u0000').append(aliases.titleOf(card))
                    .append('\u0000').append(card.categoryRank())
                    .append('\u0000').append(faces[card.uniqueKey()].orEmpty())
            }
        }
        return CardArtFiles.sha256Hex(text.toByteArray(Charsets.UTF_8))
    }

    private fun build(
        context: Context, card: CardItem, aliases: CardAliases, store: CardArtStore, iconSize: Int, rank: Int
    ): ShortcutInfo =
        ShortcutInfo.Builder(context, shortcutId(card))
            .setShortLabel(aliases.nameOf(card).ifBlank { card.categoryLabel() })
            .setLongLabel(aliases.titleOf(card).ifBlank { card.categoryLabel() })
            .setDisabledMessage(context.getString(R.string.shortcut_card_removed))
            .setIcon(icon(card, store.file(card.uniqueKey()), iconSize))
            .setRank(rank)
            .setIntent(
                Intent(ACTION_OPEN_CARD)
                    .setClass(context, CardShortcutActivity::class.java)
                    .putExtra(EXTRA_CARD_REF, refOf(card))
            )
            .build()

    /** A small card on a light background: the synced face, or the generated face colours. */
    private fun icon(card: CardItem, face: File?, size: Int): Icon {
        // Adaptive bitmap: [size] covers the whole 108dp layer; launchers show the middle 72dp or less.
        val bitmap = createBitmap(size, size)
        val canvas = Canvas(bitmap)
        canvas.drawColor(ICON_BACKGROUND)
        // At half the width, the card's corners stay inside the 66dp circle that round masks keep.
        val width = size * 0.5f
        val height = width / CARD_ASPECT
        val rect = RectF((size - width) / 2f, (size - height) / 2f, (size + width) / 2f, (size + height) / 2f)
        val radius = width * 0.08f
        val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            setShadowLayer(size * 0.02f, 0f, size * 0.008f, 0x33000000)
        }
        canvas.drawRoundRect(rect, radius, radius, shadow)
        val art = face?.let { decode(it, rect.width().roundToInt()) }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        paint.shader = if (art != null) {
            BitmapShader(art, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                val scale = max(rect.width() / art.width, rect.height() / art.height)
                setLocalMatrix(Matrix().apply {
                    setScale(scale, scale)
                    postTranslate(rect.centerX() - art.width * scale / 2f, rect.centerY() - art.height * scale / 2f)
                })
            }
        } else {
            val colors = faceGradientColors(card)
            LinearGradient(rect.left, rect.top, rect.right, rect.bottom, colors[0], colors[1], Shader.TileMode.CLAMP)
        }
        canvas.drawRoundRect(rect, radius, radius, paint)
        art?.recycle()
        return Icon.createWithAdaptiveBitmap(bitmap)
    }

    private fun decode(file: File, targetWidth: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= targetWidth) sample *= 2
        BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()
}
