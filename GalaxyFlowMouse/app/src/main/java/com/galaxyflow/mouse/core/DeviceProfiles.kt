package com.galaxyflow.mouse.core

data class DeviceProfile(
    val id: String,
    val modelCode: String,
    val label: String,
    val widthPx: Int,
    val heightPx: Int,
    val refreshHz: Int = 120
)

object DeviceProfiles {
    val S25_PLUS = DeviceProfile("s25", "SM-S936", "S25+ (Principal)", 1440, 3120, 120)
    val S23_ULTRA = DeviceProfile("s23", "SM-S918", "S23 Ultra", 1440, 3088, 120)
    val Z_FOLD_4_OPEN = DeviceProfile("fold", "SM-F936", "Z Fold 4 (Aberto)", 1812, 2176, 120)
    val Z_FOLD_4_COVER = DeviceProfile("fold", "SM-F936", "Z Fold 4 (Capa)", 904, 2316, 120)
    val DEX_QHD = DeviceProfile("dex", "DEX", "Monitor Samsung DeX", 2560, 1440, 60)
}
