package org.hdhmc.cardpinner.ipc

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import org.hdhmc.cardpinner.art.CardArtStore
import org.hdhmc.cardpinner.config.EseSyncStatus
import org.hdhmc.cardpinner.config.ModuleConfig
import org.hdhmc.cardpinner.config.ModulePrefs
import org.hdhmc.cardpinner.config.TransitStandbyStatus
import org.hdhmc.cardpinner.feedback.LogCollector
import org.hdhmc.cardpinner.feedback.ProcessLog
import org.hdhmc.cardpinner.model.CardItem
import org.hdhmc.cardpinner.shortcut.CardShortcuts

/**
 * IPC bridge between the hooked com.miui.tsmclient process and the module app.
 *
 * Accepts only non-sensitive card display metadata snapshots, card face images, eSE sync and
 * transit standby outcomes, and log lines for an export, from the target UID.
 */
class CardSyncProvider : ContentProvider() {

    companion object {
        /** Extra on [ModuleConfig.ACTION_CARDS_UPDATED]: "cards" for a new snapshot, "art" for faces. */
        const val EXTRA_UPDATE_KIND = "update_kind"
        const val UPDATE_CARDS = "cards"
        const val UPDATE_ART = "art"
        /** Upper bound for one process's log lines; hooks send at most about 96 K characters. */
        private const val MAX_LOG_CHARS = 256 * 1024
    }

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        if (!isAuthorizedCaller()) {
            throw SecurityException("Unauthorized caller UID: ${Binder.getCallingUid()}")
        }

        val modulePrefs = ModulePrefs(ctx)
        return when (method) {
            ModuleConfig.METHOD_SYNC_CARDS -> {
                // A payload that does not parse is an error, not an empty card list.
                val cards = CardItem.parseList(arg) ?: return Bundle().apply { putBoolean("ok", false) }
                val json = CardItem.listToJson(cards)
                val versionName = extras?.getString("version_name", "") ?: ""
                val timestamp = System.currentTimeMillis()
                val saved = modulePrefs.saveSyncedCards(json, versionName, timestamp)
                val store = CardArtStore(ctx)
                if (saved) store.retainOnly(cards.mapTo(HashSet()) { it.uniqueKey() })
                notifyUpdated(ctx, UPDATE_CARDS)
                if (saved) CardShortcuts.requestRefresh(ctx)

                // Lets tsmclient send only faces this app lacks or stores in an older version.
                val faces = store.hashes()
                Bundle().apply {
                    putBoolean("ok", saved)
                    putLong("timestamp", timestamp)
                    putStringArray(ModuleConfig.EXTRA_ART_KEYS, faces.keys.toTypedArray())
                    putStringArray(ModuleConfig.EXTRA_ART_HASHES, faces.values.toTypedArray())
                }
            }

            ModuleConfig.METHOD_PUT_CARD_ART -> {
                val cardKey = arg.orEmpty()
                val hash = extras?.getString(ModuleConfig.EXTRA_ART_HASH).orEmpty()
                val bytes = extras?.getByteArray(ModuleConfig.EXTRA_ART_BYTES) ?: ByteArray(0)
                // Faces of cards outside the current snapshot would be pruned again at once.
                val known = modulePrefs.getSyncedCards().any { it.uniqueKey() == cardKey }
                val stored = known && CardArtStore(ctx).put(cardKey, hash, bytes)
                if (stored) {
                    notifyUpdated(ctx, UPDATE_ART)
                    // Shortcut icons use the card faces.
                    CardShortcuts.requestRefresh(ctx)
                }
                Bundle().apply { putBoolean("ok", stored) }
            }

            ModuleConfig.METHOD_REPORT_ESE_SYNC -> {
                val requestId = arg.orEmpty()
                val status = EseSyncStatus.fromKey(extras?.getString(ModuleConfig.EXTRA_ESE_STATUS))
                    ?: throw IllegalArgumentException("Unknown eSE sync status")
                modulePrefs.completeEseSync(requestId, status, System.currentTimeMillis())
                Bundle().apply { putBoolean("ok", true) }
            }

            ModuleConfig.METHOD_REPORT_TRANSIT_STANDBY -> {
                val status = TransitStandbyStatus.fromKey(extras?.getString(ModuleConfig.EXTRA_TRANSIT_STATUS))
                    ?: throw IllegalArgumentException("Unknown transit standby status")
                // A result about earlier settings is acknowledged but not stored.
                val stored = modulePrefs.recordTransitStandby(arg.orEmpty(), status, System.currentTimeMillis())
                Bundle().apply {
                    putBoolean("ok", true)
                    putBoolean("stored", stored)
                }
            }

            ModuleConfig.METHOD_PUT_LOGS -> {
                // Held in memory for the export that asked; nothing is stored.
                val process = extras?.getString(ModuleConfig.EXTRA_LOG_PROCESS).orEmpty()
                val log = ProcessLog(
                    process = process,
                    pid = extras?.getInt(ModuleConfig.EXTRA_LOG_PID, 0) ?: 0,
                    text = extras?.getString(ModuleConfig.EXTRA_LOG_TEXT).orEmpty().take(MAX_LOG_CHARS)
                )
                Bundle().apply { putBoolean("ok", process.isNotBlank() && LogCollector.receive(arg.orEmpty(), log)) }
            }

            else -> null
        }
    }

    private fun notifyUpdated(ctx: Context, kind: String) {
        ctx.sendBroadcast(Intent(ModuleConfig.ACTION_CARDS_UPDATED).apply {
            setPackage(ModuleConfig.MODULE_PACKAGE)
            putExtra(EXTRA_UPDATE_KIND, kind)
        })
    }

    private fun isAuthorizedCaller(): Boolean {
        val callingUid = Binder.getCallingUid()
        if (callingUid == Process.myUid()) return true
        val ctx = context ?: return false
        return try {
            val targetUid = ctx.packageManager.getPackageUid(ModuleConfig.TARGET_PACKAGE, 0)
            callingUid == targetUid
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
