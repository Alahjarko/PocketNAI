package net.pocketnai.domain.model

import kotlinx.serialization.Serializable

/** Normalized center in the original image. Zoom 1 covers the shortest edge. */
@Serializable
data class AvatarCrop(val x: Float = .5f, val y: Float = .5f, val zoom: Float = 1f) {
    fun move(
        width: Int, height: Int, panX: Float = 0f, panY: Float = 0f,
        scale: Float = 1f, pivotX: Float = 0f, pivotY: Float = 0f,
    ): AvatarCrop {
        val next = (zoom * scale).coerceIn(1f, MAX_ZOOM)
        val shortest = minOf(width, height).coerceAtLeast(1).toFloat()
        // Pans and the pivot are fractions of the viewport measured from its center.
        fun center(old: Float, size: Int, pan: Float, pivot: Float): Float {
            val ratio = shortest / size.coerceAtLeast(1)
            val radius = ratio / (2 * next)
            return (old + ratio * (pivot / zoom - (pivot + pan) / next)).coerceIn(radius, 1f - radius)
        }
        return AvatarCrop(center(x, width, panX, pivotX), center(y, height, panY, pivotY), next)
    }

    companion object { const val MAX_ZOOM = 6f }
}
