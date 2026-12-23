package org.hdhmc.cardpinner

import android.app.Application
import android.os.UserManager
import org.hdhmc.cardpinner.config.ModulePrefs
import org.hdhmc.cardpinner.shortcut.CardShortcuts
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.CopyOnWriteArraySet

class CardPinnerApp : Application(), XposedServiceHelper.OnServiceListener {
    companion object {
        @Volatile
        var service: XposedService? = null
            private set
        private val listeners = CopyOnWriteArraySet<ServiceStateListener>()

        fun addServiceStateListener(listener: ServiceStateListener, notifyImmediately: Boolean = true) {
            listeners.add(listener)
            if (notifyImmediately) listener.onServiceStateChanged(service)
        }

        fun removeServiceStateListener(listener: ServiceStateListener) {
            listeners.remove(listener)
        }
    }

    interface ServiceStateListener {
        fun onServiceStateChanged(service: XposedService?)
    }

    override fun onCreate() {
        super.onCreate()
        XposedServiceHelper.registerListener(this)
        // Publishes launcher shortcuts after an update even before the main screen is opened.
        CardShortcuts.requestRefresh(this)
    }

    override fun onServiceBind(service: XposedService) {
        Companion.service = service
        if (getSystemService(UserManager::class.java).isUserUnlocked) {
            // Pushes edits made while disconnected, or restores the mirror from the service.
            ModulePrefs(this).syncRemoteAsync()
        }
        listeners.forEach { it.onServiceStateChanged(service) }
    }

    override fun onServiceDied(service: XposedService) {
        if (Companion.service !== service) return
        Companion.service = null
        listeners.forEach { it.onServiceStateChanged(null) }
    }
}
