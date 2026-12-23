package com.miui.tsmclient.util

import java.security.MessageDigest

/** Stands in for tsmclient's Glide URL subclass: the cache key drops the query string. */
class FakeGlideUrl(private val url: String) {
    fun updateDiskCacheKey(digest: MessageDigest) {
        digest.update(url.substringBefore('?').toByteArray(Charsets.UTF_8))
    }
}

/** Stands in for the static factory SlideView passes each face URL through. */
object FakeFaceModels {
    @JvmStatic
    fun i(url: String): Any = FakeGlideUrl(url)
}
