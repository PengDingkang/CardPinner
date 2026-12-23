package org.hdhmc.cardpinner.shortcut

import android.app.Activity
import android.content.pm.ShortcutManager
import android.os.Bundle
import android.os.UserManager
import android.widget.Toast
import org.hdhmc.cardpinner.R
import org.hdhmc.cardpinner.config.ModulePrefs

/**
 * Invisible step between a launcher shortcut and tsmclient's swipe page. It looks the card up in
 * the latest snapshot, so a removed card shows a message instead of an empty swipe page.
 */
class CardShortcutActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Theme.NoDisplay: the activity must finish before onResume.
        if (savedInstanceState == null) open(intent?.getStringExtra(CardShortcuts.EXTRA_CARD_REF))
        finish()
    }

    private fun open(ref: String?) {
        if (ref.isNullOrBlank() || !getSystemService(UserManager::class.java).isUserUnlocked) return
        val card = ModulePrefs(this).getSyncedCards().firstOrNull { CardShortcuts.refOf(it) == ref }
        if (card == null) {
            toast(R.string.shortcut_card_missing)
            return
        }
        try {
            startActivity(CardShortcuts.swipePageIntent(card))
        } catch (_: RuntimeException) {
            toast(R.string.toast_swipe_page_failed)
            return
        }
        try {
            // Lets the launcher rank the shortcuts the user actually uses.
            getSystemService(ShortcutManager::class.java)?.reportShortcutUsed(CardShortcuts.shortcutId(card))
        } catch (_: RuntimeException) {
        }
    }

    private fun toast(message: Int) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
    }
}
