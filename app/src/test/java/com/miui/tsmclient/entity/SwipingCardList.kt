package com.miui.tsmclient.entity

/** JVM fixtures for validating cache hits and stale member rejection without DexKit/Android. */
@Suppress("UNUSED_PARAMETER")
class SwipingCardList {
    fun buildStackItemListByEventSource(items: List<Any>, mode: TestPageMode, flags: Int) = Unit
    fun renamedStack(items: List<Any>, mode: TestPageMode, flags: Int) = Unit
}

class TestPageMode {
    @JvmField var source: String? = null
    @JvmField var aid: String? = null
    @JvmField var wrongType: Int = 0
    fun isIsland(): Boolean = source == "island_notification"
}
