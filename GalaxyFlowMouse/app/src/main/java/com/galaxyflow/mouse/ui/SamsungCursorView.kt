package com.galaxyflow.mouse.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View

class SamsungCursorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class CursorTheme(val fill: Int, val stroke: Int) {
        ONE_UI_LIGHT(Color.WHITE, Color.parseColor("#1C1C22")),
        ONE_UI_DARK(Color.parseColor("#181A20"), Color.parseColor("#F5F7FA")),
        SAMSUNG_BLUE(Color.parseColor("#0381FE"), Color.WHITE),
        DEX_PRECISION(Color.parseColor("#F8FAFC"), Color.parseColor("#0F172A"))
    }

    private var theme = CursorTheme.ONE_UI_LIGHT
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val arrowPath = Path().apply {
        moveTo(6f, 6f)
        lineTo(42f, 26f)
        lineTo(27f, 36f)
        lineTo(33f, 50f)
        lineTo(23f, 52f)
        lineTo(18f, 39f)
        lineTo(9f, 47f)
        close()
    }

    fun setCursorTheme(newTheme: CursorTheme) {
        theme = newTheme
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        fillPaint.color = theme.fill
        strokePaint.color = theme.stroke
        canvas.drawPath(arrowPath, fillPaint)
        canvas.drawPath(arrowPath, strokePaint)
    }
}
