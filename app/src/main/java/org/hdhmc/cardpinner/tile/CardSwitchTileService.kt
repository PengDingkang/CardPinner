package org.hdhmc.cardpinner.tile

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.content.SharedPreferences
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import org.hdhmc.cardpinner.config.ModulePrefs
import org.hdhmc.cardpinner.config.ModuleConfig
import org.hdhmc.cardpinner.CardPinnerApp
import org.hdhmc.cardpinner.ui.MainActivity
import io.github.libxposed.service.XposedService

class CardSwitchTileService : TileService(), CardPinnerApp.ServiceStateListener {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var observedPrefs: SharedPreferences? = null
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        mainHandler.post { refreshTile() }
    }

    override fun onStartListening() {
        super.onStartListening()
        CardPinnerApp.addServiceStateListener(this)
    }

    override fun onStopListening() {
        CardPinnerApp.removeServiceStateListener(this)
        observedPrefs?.unregisterOnSharedPreferenceChangeListener(prefsListener)
        observedPrefs = null
        mainHandler.removeCallbacksAndMessages(null)
        super.onStopListening()
    }

    override fun onServiceStateChanged(service: XposedService?) {
        mainHandler.post {
            observedPrefs?.unregisterOnSharedPreferenceChangeListener(prefsListener)
            observedPrefs = try {
                service?.getRemotePreferences(ModuleConfig.PREFS_NAME)
            } catch (_: RuntimeException) { null }
            observedPrefs?.registerOnSharedPreferenceChangeListener(prefsListener)
            refreshTile()
        }
    }

    override fun onClick() {
        super.onClick()
        // Credential storage stays readable after the first unlock, so check the keyguard
        // itself: changing settings from the lock screen requires unlocking.
        if (isLocked || !getSystemService(UserManager::class.java).isUserUnlocked) {
            unlockAndRun { toggleEnabled() }
            return
        }
        toggleEnabled()
    }

    private fun toggleEnabled() {
        if (!getSystemService(UserManager::class.java).isUserUnlocked) return
        val prefs = ModulePrefs(this)
        val config = prefs.getHookConfig()
        if (!config.hasPinnedCard()) {
            openMainActivity()
            return
        }
        prefs.setEnabled(!config.enabled)
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        if (!getSystemService(UserManager::class.java).isUserUnlocked) {
            tile.state = Tile.STATE_UNAVAILABLE
            tile.subtitle = "解锁后配置"
            tile.updateTile()
            return
        }
        val prefs = ModulePrefs(this)
        val config = prefs.getHookConfig()
        tile.state = if (config.enabled && config.hasPinnedCard()) {
            Tile.STATE_ACTIVE
        } else {
            Tile.STATE_INACTIVE
        }
        val aliases = prefs.getCardAliases()
        val summary = config.scenarioSummary { aliases.titleOf(it) }
        tile.subtitle = when {
            !config.hasPinnedCard() -> "未选卡"
            // Card names and aliases may include bank names and number suffixes; keep them off the lock screen.
            isLocked -> if (config.enabled) "已开启" else "已关闭"
            !config.enabled -> "已关闭 · $summary"
            else -> summary
        }
        tile.updateTile()
    }

    private fun openMainActivity() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pi)
        } else {
            startActivityAndCollapseLegacy(intent)
        }
    }

    // Only reached below Android 14, where the Intent overload is still supported.
    @Suppress("DEPRECATION")
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun startActivityAndCollapseLegacy(intent: Intent) {
        startActivityAndCollapse(intent)
    }
}
