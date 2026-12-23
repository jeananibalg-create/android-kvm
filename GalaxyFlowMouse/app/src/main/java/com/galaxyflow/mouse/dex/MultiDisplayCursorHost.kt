package com.galaxyflow.mouse.dex

import android.content.Context
import android.view.Display
import android.view.WindowManager

class MultiDisplayCursorHost(private val context: Context) {
    private val hosts = mutableMapOf<Int, WindowManager>()

    fun ensureHost(display: Display): WindowManager {
        return hosts.getOrPut(display.displayId) {
            val displayContext = context.createDisplayContext(display)
            displayContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        }
    }

    fun removeHost(displayId: Int) {
        hosts.remove(displayId)
    }
}
