package com.simplephotos.ui.screens.securegallery

import org.junit.Assert.assertEquals
import org.junit.Test

class ThumbSamplingTest {

    @Test
    fun a_normal_thumbnail_decodes_at_full_size() {
        assertEquals(1, thumbSampleSize(512, 384))
        assertEquals(1, thumbSampleSize(768, 768))
        assertEquals(1, thumbSampleSize(1535, 800)) // halving would drop below 768
    }

    @Test
    fun a_photo_sized_thumbnail_is_sampled_down_but_never_below_the_tile() {
        // 4000x3000 (12 MP): /4 = 1000 px ≥ 768, /8 = 500 px < 768
        assertEquals(4, thumbSampleSize(4000, 3000))
        assertEquals(4, thumbSampleSize(3000, 4000)) // portrait: longest edge decides
        assertEquals(2, thumbSampleSize(1536, 1000))
    }

    @Test
    fun unknown_bounds_decode_as_is() {
        assertEquals(1, thumbSampleSize(-1, -1))
        assertEquals(1, thumbSampleSize(0, 500))
        assertEquals(1, thumbSampleSize(4000, 3000, maxEdge = 0))
    }
}
