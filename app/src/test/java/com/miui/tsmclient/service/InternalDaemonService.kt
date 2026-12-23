package com.miui.tsmclient.service

import android.content.Context
import android.content.Intent
import com.miui.tsmclient.entity.CardInfo
import java.lang.ref.WeakReference

/** JVM fixture: the eSE card binder methods, located by name and signature like the real ones. */
@Suppress("UNUSED_PARAMETER", "ClassName", "FunctionName", "unused")
class InternalDaemonService {
    class b(context: Context?) {
        private val contextRef = WeakReference(context)

        fun A3(intent: Intent) = Unit

        private fun e4(card: CardInfo, time: Long, recordTime: Boolean): Boolean = true

        private fun k4(context: Context, notify: Boolean): Boolean = true
    }
}
