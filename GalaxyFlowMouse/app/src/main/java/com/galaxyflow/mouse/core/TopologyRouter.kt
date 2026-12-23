package com.galaxyflow.mouse.core

class TopologyRouter(
    private val order: MutableList<DeviceProfile> = mutableListOf(
        DeviceProfiles.S25_PLUS,
        DeviceProfiles.S23_ULTRA,
        DeviceProfiles.Z_FOLD_4_OPEN,
        DeviceProfiles.DEX_QHD
    )
) {
    var activeIndex: Int = 0
        private set

    fun current(): DeviceProfile = order[activeIndex]

    fun moveRight(): DeviceProfile {
        if (activeIndex < order.lastIndex) activeIndex++
        return current()
    }

    fun moveLeft(): DeviceProfile {
        if (activeIndex > 0) activeIndex--
        return current()
    }

    fun setFolded(folded: Boolean) {
        val idx = order.indexOfFirst { it.id == "fold" }
        if (idx >= 0) {
            order[idx] = if (folded) DeviceProfiles.Z_FOLD_4_COVER else DeviceProfiles.Z_FOLD_4_OPEN
        }
    }

    fun screens(): List<DeviceProfile> = order.toList()
}
