package org.hdhmc.cardpinner.art

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import java.io.File

/**
 * Card faces tsmclient sent, in the module's private files. The index maps each card key to
 * the hash of tsmclient's cached source image, so tsmclient only resends a changed face.
 */
class CardArtStore(context: Context) {
    private val app = context.applicationContext
    private val dir = File(app.filesDir, DIR_NAME)
    private val prefs: SharedPreferences = app.getSharedPreferences(INDEX_PREFS, Context.MODE_PRIVATE)

    companion object {
        const val DIR_NAME = "card_art"
        const val INDEX_PREFS = "card_art_index"
        private const val KEY_INDEX = "index"
        private val lock = Any()
    }

    fun hashes(): Map<String, String> = CardArtFiles.parseIndex(prefs.getString(KEY_INDEX, null))

    fun file(cardKey: String): File? = File(dir, CardArtFiles.fileNameFor(cardKey)).takeIf { it.isFile }

    /** Stores [bytes] as the face of [cardKey]. Returns false for invalid input. */
    // commit(): the provider reports success to tsmclient only once the index is on disk,
    // and KTX edit(commit = true) returns Unit instead of commit()'s Boolean result.
    @SuppressLint("ApplySharedPref", "UseKtx")
    fun put(cardKey: String, hash: String, bytes: ByteArray): Boolean {
        if (!CardArtFiles.isValidCardKey(cardKey) || !CardArtFiles.isValidHash(hash)) return false
        if (bytes.isEmpty() || bytes.size > CardArtFiles.MAX_TRANSFER_BYTES || !CardArtCodec.isAcceptable(bytes)) return false
        synchronized(lock) {
            val index = hashes()
            val target = File(dir, CardArtFiles.fileNameFor(cardKey))
            if (index[cardKey] == hash && target.isFile) return true
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) return false
            val temp = File(dir, target.name + ".tmp")
            try {
                temp.writeBytes(bytes)
                if (!temp.renameTo(target)) return false
            } finally {
                temp.delete()
            }
            return prefs.edit().putString(KEY_INDEX, CardArtFiles.writeIndex(index + (cardKey to hash))).commit()
        }
    }

    /** Drops faces of cards that are no longer in the synced snapshot. */
    fun retainOnly(cardKeys: Set<String>) {
        synchronized(lock) {
            val index = hashes()
            val kept = index.filterKeys { it in cardKeys }
            val keptFiles = kept.keys.mapTo(HashSet()) { CardArtFiles.fileNameFor(it) }
            dir.listFiles()?.forEach { if (it.name !in keptFiles) it.delete() }
            if (kept.size != index.size) {
                prefs.edit(commit = true) { putString(KEY_INDEX, CardArtFiles.writeIndex(kept)) }
            }
        }
    }
}
