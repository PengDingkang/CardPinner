package org.hdhmc.cardpinner.ui

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.res.Configuration
import android.service.quicksettings.TileService
import android.view.View
import android.widget.ScrollView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.hdhmc.cardpinner.CardPinnerApp
import org.hdhmc.cardpinner.R
import org.hdhmc.cardpinner.config.ModuleConfig
import org.hdhmc.cardpinner.tile.CardSwitchTileService
import io.github.libxposed.service.XposedService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Edge-to-edge window setup shared by the module's screens. */
internal object EdgeToEdge {
    fun setup(activity: Activity) {
        val window = activity.window
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val night = activity.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }
        window.isNavigationBarContrastEnforced = false
    }

    /**
     * Pads a fixed [header] for the status bar and a [scroll] body for the navigation bar,
     * keeping their XML padding. [divider] fades in once the body scrolls under the header.
     */
    fun applyInsets(root: View, header: View, scroll: ScrollView, divider: View?, extra: ((WindowInsetsCompat) -> Unit)? = null) {
        val headerPadding = intArrayOf(header.paddingLeft, header.paddingTop, header.paddingRight, header.paddingBottom)
        val scrollPadding = intArrayOf(scroll.paddingLeft, scroll.paddingTop, scroll.paddingRight, scroll.paddingBottom)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            header.setPadding(headerPadding[0] + safe.left, headerPadding[1] + bars.top,
                headerPadding[2] + safe.right, headerPadding[3])
            scroll.setPadding(scrollPadding[0] + safe.left, scrollPadding[1],
                scrollPadding[2] + safe.right, scrollPadding[3] + bars.bottom)
            extra?.invoke(insets)
            insets
        }
        divider?.let { line ->
            scroll.setOnScrollChangeListener { _, _, scrollY, _, _ -> line.alpha = if (scrollY > 0) 1f else 0f }
        }
        ViewCompat.requestApplyInsets(root)
    }
}

/** What the framework reports about this module, read once per render. */
internal sealed class ModuleState {
    data object Inactive : ModuleState()
    data class Error(val message: String) : ModuleState()
    data class Connected(
        val framework: String,
        val frameworkVersion: String,
        val apiVersion: Int,
        val scoped: Boolean,
        val runningTargets: List<String>
    ) : ModuleState()

    companion object {
        fun read(): ModuleState = try {
            val service = CardPinnerApp.service
            if (service == null) Inactive else Connected(
                framework = service.frameworkName,
                frameworkVersion = service.frameworkVersion,
                apiVersion = service.apiVersion,
                scoped = ModuleConfig.TARGET_PACKAGE in service.scope,
                runningTargets = if (service.apiVersion >= 102) service.runningTargets.map { it.processName } else emptyList()
            )
        } catch (e: RuntimeException) {
            Error(e.message.orEmpty())
        }
    }
}

/** Asks the framework to add tsmclient to this module's scope. */
internal object ScopeRequest {
    /** Calls [onDone] on the main thread with null on approval, otherwise an error message. */
    fun request(activity: Activity, onDone: (String?) -> Unit) {
        val service = CardPinnerApp.service ?: return onDone(activity.getString(R.string.scope_request_failed))
        try {
            service.requestScope(listOf(ModuleConfig.TARGET_PACKAGE), object : XposedService.OnScopeEventListener {
                override fun onScopeRequestApproved(approved: List<String>) {
                    activity.runOnUiThread { if (!activity.isDestroyed) onDone(null) }
                }

                override fun onScopeRequestFailed(message: String) {
                    activity.runOnUiThread {
                        if (!activity.isDestroyed) onDone(message.ifBlank { activity.getString(R.string.scope_request_failed) })
                    }
                }
            })
        } catch (e: RuntimeException) {
            onDone(e.message ?: activity.getString(R.string.scope_request_failed))
        }
    }
}

internal fun requestTileUpdate(context: Context) {
    try {
        TileService.requestListeningState(context, ComponentName(context, CardSwitchTileService::class.java))
    } catch (_: RuntimeException) {
    }
}

internal fun formatSyncTime(time: Long): String =
    SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(time))
