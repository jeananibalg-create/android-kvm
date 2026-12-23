package com.galaxyflow.mouse.dex

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display

class DexDisplayManager(context: Context) {
    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

    fun getPresentationDisplays(): List<Display> =
        displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).toList()

    fun registerListener(listener: DisplayManager.DisplayListener) {
        displayManager.registerDisplayListener(listener, null)
    }

    fun unregisterListener(listener: DisplayManager.DisplayListener) {
        displayManager.unregisterDisplayListener(listener)
    }
}
