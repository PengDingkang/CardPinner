package org.hdhmc.cardpinner.config

import org.hdhmc.cardpinner.model.CardItem
import org.json.JSONObject

/**
 * Names the user gave to cards, keyed by [CardItem.uniqueKey]. They are shown only in this
 * app (main screen, tile and launcher shortcuts); tsmclient keeps its own card names.
 */
class CardAliases private constructor(private val byKey: Map<String, String>) {

    fun of(cardKey: String): String? = byKey[cardKey]

    /** The alias, or the card name without its number suffix. */
    fun nameOf(card: CardItem): String = of(card.uniqueKey()) ?: card.displayName()

    /** The alias, or the full card title including a bank card's number suffix. */
    fun titleOf(card: CardItem): String = of(card.uniqueKey()) ?: card.displayTitle()

    /** The alias of a pinned card, or the name stored with the pin. */
    fun titleOf(pin: ScenarioPin): String = of(keyOf(pin)) ?: pin.cardName

    /** Every alias, so a log export can hide them. */
    fun values(): Collection<String> = byKey.values

    /** A copy with [alias] set for [cardKey]; a blank alias removes it. */
    fun with(cardKey: String, alias: String?): CardAliases {
        val normalized = normalize(alias)
        return CardAliases(if (normalized == null) byKey - cardKey else byKey + (cardKey to normalized))
    }

    fun toJson(): String = JSONObject().apply {
        for ((key, alias) in byKey.toSortedMap()) put(key, alias)
    }.toString()

    companion object {
        /** Longest alias in characters (code points). */
        const val MAX_LENGTH = 16

        val EMPTY = CardAliases(emptyMap())

        /** Same key as [CardItem.uniqueKey] for the pinned card. */
        fun keyOf(pin: ScenarioPin): String = pin.cardId.ifBlank { pin.cardAid }

        /** Single line, trimmed and at most [MAX_LENGTH] characters; null when nothing is left. */
        fun normalize(value: String?): String? {
            val cleaned = value.orEmpty()
                .map { if (it.isISOControl() || it.isWhitespace()) ' ' else it }
                .joinToString("")
                .trim()
                .replace(Regex(" {2,}"), " ")
            if (cleaned.isEmpty()) return null
            val codePoints = cleaned.codePoints().limit(MAX_LENGTH.toLong()).toArray()
            return String(codePoints, 0, codePoints.size).trim().ifEmpty { null }
        }

        fun fromJson(json: String?): CardAliases {
            if (json.isNullOrBlank()) return EMPTY
            return runCatching {
                val obj = JSONObject(json)
                CardAliases(buildMap {
                    for (key in obj.keys()) {
                        val alias = normalize(obj.optString(key, ""))
                        if (key.isNotBlank() && alias != null) put(key, alias)
                    }
                })
            }.getOrDefault(EMPTY)
        }
    }
}
