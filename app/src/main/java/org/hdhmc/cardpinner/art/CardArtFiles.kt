package org.hdhmc.cardpinner.art

import org.json.JSONObject
import java.security.MessageDigest

/** Pure helpers shared by the tsmclient hook and the module app; no Android graphics here. */
object CardArtFiles {
    /** Card faces travel re-encoded and bounded so a binder call stays well under its limit. */
    const val MAX_TRANSFER_BYTES = 384 * 1024
    /** Largest cached source image the hook reads. */
    const val MAX_SOURCE_BYTES = 8 * 1024 * 1024
    /** Longest edge of a transferred card face, enough for a full-width hero card. */
    const val MAX_EDGE_PX = 1080
    /** Largest edge accepted from tsmclient. */
    const val MAX_ACCEPTED_EDGE_PX = 4096
    const val MAX_CARD_KEY_LENGTH = 256
    /** Glide's default disk cache directory inside tsmclient's cache dir. */
    const val GLIDE_DISK_CACHE_DIR = "image_manager_disk_cache"

    private val HASH = Regex("^[0-9a-f]{64}$")

    fun sha256Hex(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun hex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xff
            out[i * 2] = digits[v ushr 4]
            out[i * 2 + 1] = digits[v and 0x0f]
        }
        return String(out)
    }

    fun isValidHash(value: String?): Boolean = value != null && HASH.matches(value)

    fun isValidCardKey(value: String?): Boolean =
        !value.isNullOrBlank() && value.length <= MAX_CARD_KEY_LENGTH && value.none { it.isISOControl() }

    /** File names never contain the raw card key. */
    fun fileNameFor(cardKey: String): String = sha256Hex(cardKey.toByteArray(Charsets.UTF_8)) + ".webp"

    fun parseIndex(json: String?): Map<String, String> {
        if (json.isNullOrBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(json)
            buildMap {
                for (key in obj.keys()) {
                    val hash = obj.optString(key, "")
                    if (isValidCardKey(key) && isValidHash(hash)) put(key, hash)
                }
            }
        }.getOrDefault(emptyMap())
    }

    fun writeIndex(index: Map<String, String>): String = JSONObject().apply {
        for ((key, hash) in index.toSortedMap()) put(key, hash)
    }.toString()

    /** Which cards still need a face sent, given what the module reported it stores. */
    fun needsUpload(moduleHashes: Map<String, String>?, sentHashes: Map<String, String>, cardKey: String, hash: String): Boolean {
        // The module's own index is authoritative once known; it may have dropped a card's face.
        val known = if (moduleHashes != null) moduleHashes[cardKey] else sentHashes[cardKey]
        return known != hash
    }
}
