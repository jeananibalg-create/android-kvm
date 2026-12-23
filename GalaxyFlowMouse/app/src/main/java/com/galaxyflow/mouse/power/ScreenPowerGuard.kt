package com.galaxyflow.mouse.power

class ScreenPowerGuard {
    var isPrimarySleeping: Boolean = false
        private set
    var keepScreenOn: Boolean = true
        private set
    var blockedEventsOnPrimary: Int = 0
        private set
    var wakeCount: Int = 0
        private set

    fun onEnterSecondary() {
        keepScreenOn = false
        isPrimarySleeping = true
    }

    fun onSecondaryPointerEvent() {
        if (isPrimarySleeping) {
            blockedEventsOnPrimary++
        }
    }

    fun onEdgeReturnToPrimary() {
        if (isPrimarySleeping) {
            isPrimarySleeping = false
            keepScreenOn = true
            wakeCount++
        }
    }
}
