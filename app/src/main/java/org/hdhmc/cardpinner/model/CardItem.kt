package org.hdhmc.cardpinner.model

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Non-sensitive display and routing metadata for a card saved in tsmclient.
 */
data class CardItem(
    val aid: String,
    val cardId: String,
    val cardName: String,
    val cardSubName: String,
    val cardType: String,
    val cardGroupId: Int,
    val isBankCard: Boolean,
    val isTransCard: Boolean,
    val isMiFareCard: Boolean,
    val isSecure: Boolean,
    val bankName: String,
    val panLastDigits: String,
    /** Colour tsmclient draws the card number suffix in on a bank card face, e.g. "#9c9e9e". */
    val frontColor: String = ""
) {
    fun uniqueKey(): String = cardId.ifBlank { aid }

    fun displayTitle(): String = numberLabel()?.let { "${displayName()} · $it" } ?: displayName()

    /** Card name without the number suffix, for layouts that show the suffix separately. */
    fun displayName(): String =
        if (isBankCard) bankName.ifBlank { cardName.ifBlank { "银行卡" } } else cardName.ifBlank { cardType.ifBlank { aid } }

    /** "尾号 8888" for bank cards with a known suffix, otherwise null. */
    fun numberLabel(): String? = panLastDigits.takeIf { isBankCard && it.isNotBlank() }?.let { "尾号 $it" }

    /** "•••• 8888", drawn on bank card faces as tsmclient does, otherwise null. */
    fun maskedNumber(): String? = panLastDigits.takeIf { isBankCard && it.isNotBlank() }?.let { "•••• $it" }

    fun categoryLabel(): String = when {
        isBankCard -> "银行卡"
        isTransCard -> "交通卡"
        isMiFareCard -> "门禁卡"
        else -> "其他卡片"
    }

    /** Sort rank for the picker: bank cards first, then transit, door and other cards. */
    fun categoryRank(): Int = when {
        isBankCard -> 0
        isTransCard -> 1
        isMiFareCard -> 2
        else -> 3
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("aid", aid)
        put("cardId", cardId)
        put("cardName", cardName)
        put("cardSubName", cardSubName)
        put("cardType", cardType)
        put("cardGroupId", cardGroupId)
        put("isBankCard", isBankCard)
        put("isTransCard", isTransCard)
        put("isMiFareCard", isMiFareCard)
        put("isSecure", isSecure)
        put("bankName", bankName)
        put("panLastDigits", panLastDigits)
        put("frontColor", frontColor)
    }

    companion object {
        private val COLOR = Regex("^#(?:[0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})$")

        /** Accepts only #RRGGBB or #AARRGGBB, so the UI can parse it without failing. */
        fun normalizeColor(value: String?): String = value?.trim()?.takeIf { COLOR.matches(it) } ?: ""

        fun fromJson(obj: JSONObject): CardItem? {
            val aid = obj.optString("aid", "")
            val cardId = obj.optString("cardId", "")
            if (aid.isBlank() && cardId.isBlank()) return null
            return CardItem(
                aid = aid,
                cardId = cardId,
                cardName = obj.optString("cardName", ""),
                cardSubName = obj.optString("cardSubName", ""),
                cardType = obj.optString("cardType", ""),
                cardGroupId = obj.optInt("cardGroupId", -1),
                isBankCard = obj.optBoolean("isBankCard", false),
                isTransCard = obj.optBoolean("isTransCard", false),
                isMiFareCard = obj.optBoolean("isMiFareCard", false),
                isSecure = obj.optBoolean("isSecure", false),
                bankName = obj.optString("bankName", ""),
                panLastDigits = obj.optString("panLastDigits", ""),
                frontColor = normalizeColor(obj.optString("frontColor", ""))
            )
        }

        fun listToJson(items: List<CardItem>): String {
            val array = JSONArray()
            for (item in items) {
                array.put(item.toJson())
            }
            return array.toString()
        }

        /**
         * Strict parse of a snapshot sent by the hook: null unless [json] is an array whose every
         * element is a valid card. "[]" is a real empty list. Callers must not treat null as
         * "no cards", because that would delete every card's face and shortcut.
         */
        fun parseList(json: String?): List<CardItem>? {
            if (json.isNullOrBlank()) return null
            return try {
                val array = JSONArray(json)
                buildList(array.length()) {
                    for (i in 0 until array.length()) {
                        val obj = array.optJSONObject(i) ?: return null
                        add(fromJson(obj) ?: return null)
                    }
                }
            } catch (_: JSONException) {
                null
            }
        }

        fun listFromJson(json: String?): List<CardItem> {
            if (json.isNullOrBlank()) return emptyList()
            return try {
                val array = JSONArray(json)
                buildList(array.length()) {
                    for (i in 0 until array.length()) {
                        val obj = array.optJSONObject(i) ?: continue
                        fromJson(obj)?.let { add(it) }
                    }
                }
            } catch (_: Throwable) {
                emptyList()
            }
        }
    }
}
