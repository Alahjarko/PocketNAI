package net.pocketnai.domain.model

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class AvatarCropTest {
    @Test fun edgesNeverExposeEmptySpace() {
        for ((w, h) in listOf(720 to 1440, 2560 to 640, 300 to 300)) {
            for (pan in listOf(-10f, 0f, 10f)) {
                for (scale in listOf(.1f, 1f, 2.5f, 12f)) {
                    val c = AvatarCrop().move(w, h, pan, -pan, scale)
                    assertThat(c.zoom in 1f..AvatarCrop.MAX_ZOOM).isTrue()
                    val radius = minOf(w, h) / (2f * c.zoom)
                    assertThat(minOf(c.x, 1f - c.x) * w + .001f).isAtLeast(radius)
                    assertThat(minOf(c.y, 1f - c.y) * h + .001f).isAtLeast(radius)
                }
            }
        }
    }

    @Test fun pinchKeepsFocusAndPanningUsesViewportUnits() {
        val zoom = AvatarCrop().move(600, 1200, scale = 2f, pivotX = .25f, pivotY = -.25f)
        assertThat(zoom).isEqualTo(AvatarCrop(.625f, .4375f, 2f))
        val moved = zoom.move(600, 1200, panX = .25f, panY = -.25f)
        assertThat(moved).isEqualTo(AvatarCrop(.5f, .5f, 2f))
        assertThat(moved.move(600, 1200, scale = .1f)).isEqualTo(AvatarCrop())
    }
}
