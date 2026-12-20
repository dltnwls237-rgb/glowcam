package com.glowcam.app

data class BeautyValues(
    val smooth: Float = 0.6f,
    val whiten: Float = 0.3f,
    val slim: Float = 0.35f,
    val eye: Float = 0.3f,
    val filter: Int = 0,
)

object BeautySettings {
    @Volatile
    var values = BeautyValues()
}
