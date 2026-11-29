package com.kvm.mouse

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.atomic.AtomicBoolean

class KvmCursorAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: KvmCursorAccessibilityService? = null
            private set

        @Volatile var lastWindowPkg: String = ""
            private set

        @Volatile var lastWindowCls: String = ""
            private set

        @Volatile var onWindowChangedCallback: ((pkg: String, cls: String) -> Unit)? = null

        fun isReady(): Boolean = instance != null

        fun sync(x: Float, y: Float, visible: Boolean, displayId: Int): Boolean {
            val svc = instance ?: return false
            svc.schedule(x, y, visible, displayId)
            return true
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val dirty = AtomicBoolean(false)

    @Volatile private var targetX = 0f
    @Volatile private var targetY = 0f
    @Volatile private var targetVisible = false
    @Volatile private var targetDisplayId = Display.DEFAULT_DISPLAY

    private var activeWm: WindowManager? = null
    private var cursorView: OneUiPointerView? = null
    private var cursorLp: WindowManager.LayoutParams? = null
    private var attachedDisplayId = -1

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        KvmState.log("camada de acessibilidade conectada (TYPE_ACCESSIBILITY_OVERLAY pronto)")
        if (targetVisible) {
            schedule(targetX, targetY, true, targetDisplayId)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString().orEmpty()
            val cls = event.className?.toString().orEmpty()
            if (pkg.isNotEmpty() && (pkg != lastWindowPkg || cls != lastWindowCls)) {
                lastWindowPkg = pkg
                lastWindowCls = cls
                onWindowChangedCallback?.invoke(pkg, cls)
            }
        }
    }

    override fun onInterrupt() {
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        removeView()
        super.onDestroy()
    }

    private fun ensureView(displayId: Int): Boolean {
        val existing = cursorView
        if (existing != null && existing.isAttachedToWindow && cursorLp != null && activeWm != null && attachedDisplayId == displayId) {
            return true
        }
        removeView()
        val ctx: Context = if (displayId > 0) {
            val dm = getSystemService(DisplayManager::class.java)
            val disp = dm?.getDisplay(displayId)
            if (disp != null) createDisplayContext(disp) else this
        } else {
            this
        }
        val wm = ctx.getSystemService(WindowManager::class.java) ?: return false
        return try {
            val d = ctx.resources.displayMetrics.density
            val size = (36f * d).toInt().coerceAtLeast(36)
            val v = OneUiPointerView(ctx).apply {
                visibility = View.GONE
            }
            val lp = WindowManager.LayoutParams(
                size,
                size,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                fitInsetsTypes = 0
            }
            wm.addView(v, lp)
            activeWm = wm
            cursorView = v
            cursorLp = lp
            attachedDisplayId = displayId
            true
        } catch (t: Throwable) {
            KvmState.log("ERRO ao criar TYPE_ACCESSIBILITY_OVERLAY: ${t.message}")
            false
        }
    }

    private fun removeView() {
        val v = cursorView
        val wm = activeWm
        if (v != null && wm != null) {
            runCatching { wm.removeViewImmediate(v) }
        }
        cursorView = null
        cursorLp = null
        activeWm = null
        attachedDisplayId = -1
    }

    private fun schedule(x: Float, y: Float, visible: Boolean, displayId: Int) {
        targetX = x
        targetY = y
        targetVisible = visible
        targetDisplayId = displayId
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dirty.set(false)
            applyState()
        } else if (dirty.compareAndSet(false, true)) {
            mainHandler.post {
                dirty.set(false)
                applyState()
            }
        }
    }

    private fun applyState() {
        if (!targetVisible) {
            val v = cursorView ?: return
            v.activeCursor = false
            if (v.visibility != View.GONE) {
                v.visibility = View.GONE
            }
            return
        }
        if (!ensureView(targetDisplayId)) return
        val v = cursorView ?: return
        val lp = cursorLp ?: return
        val wm = activeWm ?: return
        val nx = targetX.toInt() - v.hotspotPad
        val ny = targetY.toInt() - v.hotspotPad
        val wasHidden = !v.activeCursor || v.visibility != View.VISIBLE
        v.activeCursor = true
        if (v.visibility != View.VISIBLE) {
            v.visibility = View.VISIBLE
        }
        if (lp.x != nx || lp.y != ny || wasHidden) {
            lp.x = nx
            lp.y = ny
            runCatching { wm.updateViewLayout(v, lp) }
        }
        if (wasHidden) {
            v.invalidate()
        }
    }
}
