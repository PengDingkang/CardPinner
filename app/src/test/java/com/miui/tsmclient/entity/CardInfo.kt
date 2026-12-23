package com.miui.tsmclient.entity

/**
 * Minimal tsmclient card for JVM tests: only the members needed for sorting. Display fields,
 * swipe filters, BankCardInfo and CardInfoManager are deliberately absent.
 */
class CardInfo(@JvmField var mAid: String? = null, var cardId: String? = null)

/** Swipe stack wrapper whose CardInfo is found by field type, like tsmclient's stack items. */
class TestStackItem(@JvmField val card: CardInfo)

/** A stack entry without a card, such as a placeholder. */
class TestPlaceholderItem

/** Another wrapper class; its CardInfo field is declared by the superclass. */
open class TestBaseStackItem(@JvmField val card: CardInfo)

class TestDerivedStackItem(card: CardInfo) : TestBaseStackItem(card)
