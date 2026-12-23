package com.miui.tsmclient.service

import android.content.Context
import android.os.Bundle

/** JVM fixture with the static INIT_SE_CARDS sender. */
@Suppress("UNUSED_PARAMETER")
class DaemonService {
    companion object {
        @JvmStatic
        fun j(context: Context, extras: Bundle?) = Unit
    }
}
