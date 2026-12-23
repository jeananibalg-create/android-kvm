package com.galaxyflow.mouse.power

import android.content.Context
import android.graphics.Color
import android.view.View

class OledBlackoutOverlay(context: Context) : View(context) {
    init {
        setBackgroundColor(Color.parseColor("#000000"))
        visibility = GONE
    }

    fun show() { visibility = VISIBLE }
    fun hide() { visibility = GONE }
}
