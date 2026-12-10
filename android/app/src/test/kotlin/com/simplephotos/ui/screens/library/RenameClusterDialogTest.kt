package com.simplephotos.ui.screens.library

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.hasSetTextAction
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** R2 (TODO §4f): the rename dialog shows progress and failures instead of looking dead. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RenameClusterDialogTest {

    @get:Rule
    val compose = createComposeRule()

    private fun show(saving: Boolean, error: String?, onConfirm: (String) -> Unit = {}) {
        compose.setContent {
            MaterialTheme {
                RenameClusterDialog(
                    current = "Dog",
                    title = "Rename pet",
                    saving = saving,
                    error = error,
                    onDismiss = {},
                    onConfirm = onConfirm,
                )
            }
        }
    }

    @Test
    fun `save sends the typed name`() {
        val sent = mutableListOf<String>()
        show(saving = false, error = null) { sent += it }
        compose.onNode(hasSetTextAction()).performTextReplacement("Bubs")
        compose.onNodeWithText("Save").assertIsEnabled().performClick()
        assertEquals(listOf("Bubs"), sent)
    }

    @Test
    fun `while saving the button says so and cannot be pressed again`() {
        show(saving = true, error = null)
        compose.onNodeWithText("Saving…").assertExists()
        compose.onNodeWithText("Save").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).assertIsNotEnabled()
    }

    @Test
    fun `a failure is shown in the dialog`() {
        show(saving = false, error = "Server refused the rename (HTTP 500)")
        compose.onNodeWithText("Couldn't rename: Server refused the rename (HTTP 500)").assertExists()
        compose.onNodeWithText("Save").assertIsEnabled()
    }
}
