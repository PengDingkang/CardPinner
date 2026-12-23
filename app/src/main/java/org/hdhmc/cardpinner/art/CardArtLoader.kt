package org.hdhmc.cardpinner.art

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Decodes stored card faces off the main thread for the UI. Entries are keyed by card key and
 * source hash, so an updated face replaces the old bitmap instead of reusing it.
 */
class CardArtLoader(context: Context) {
    private val store = CardArtStore(context)
    private val main = Handler(Looper.getMainLooper())
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "CardPinner-card-art").apply { isDaemon = true }
    }
    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 8).toInt()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    @Volatile private var index: Map<String, String> = emptyMap()

    /** Re-reads which faces are stored. Call once per render. */
    fun refreshIndex() {
        index = store.hashes()
    }

    fun hasArt(cardKey: String): Boolean = index.containsKey(cardKey)

    /**
     * Delivers the face of [cardKey] to [onLoaded] on the main thread, or null when none is
     * stored. [token] is compared again before delivery so recycled views are not overwritten.
     */
    fun load(cardKey: String, token: () -> Any?, onLoaded: (Bitmap?) -> Unit) {
        val hash = index[cardKey] ?: return onLoaded(null)
        val key = "$cardKey:$hash"
        cache.get(key)?.let { return onLoaded(it) }
        val expected = token()
        onLoaded(null)
        worker.execute {
            val bitmap = store.file(cardKey)?.let { runCatching { BitmapFactory.decodeFile(it.path) }.getOrNull() }
            main.post {
                if (bitmap != null) cache.put(key, bitmap)
                if (token() == expected) onLoaded(bitmap)
            }
        }
    }

    fun close() {
        worker.shutdownNow()
        cache.evictAll()
    }
}
