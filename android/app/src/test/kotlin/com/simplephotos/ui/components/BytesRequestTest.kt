package com.simplephotos.ui.components

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import coil.request.ImageRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Q (TODO §4f): a secure GIF tile's request must be keyed on the byte array's
 * identity. The old call site wrapped the bytes in a fresh ByteBuffer on every
 * recomposition, so `remember` compared the whole GIF's content on each one —
 * every selection tap, for every visible GIF tile, on the main thread.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class BytesRequestTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `recomposition reuses the request and equal content does not`() {
        val first = ByteArray(1024) { 7 }
        val sameContent = first.copyOf()
        var bytes by mutableStateOf(first)
        var tick by mutableIntStateOf(0)
        val seen = mutableListOf<ImageRequest>()

        compose.setContent {
            // Reading `tick` makes bumping it recompose this content.
            if (tick >= 0) seen += rememberBytesRequest(bytes)
        }
        compose.runOnIdle { tick++ }
        compose.waitForIdle()
        assertSame("a recomposition must reuse the request", seen[0], seen.last())

        // Equal bytes in a different array: content-keyed (the old ByteBuffer
        // key) would reuse; identity-keyed builds a new one without comparing.
        compose.runOnIdle { bytes = sameContent }
        compose.waitForIdle()
        assertNotSame(seen[0], seen.last())
        assertEquals(java.nio.ByteBuffer.wrap(sameContent), seen.last().data)
    }
}
