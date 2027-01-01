package com.kerneldroid.karchiver.data.isolation

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.presentation.components.ControlledTextInput
import com.kerneldroid.karchiver.presentation.components.FileSearchField
import com.kerneldroid.karchiver.presentation.components.KArchiverPasswordField
import com.kerneldroid.karchiver.ui.theme.KArchiverTheme
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ArchiveInputDeviceTest {
    @get:Rule val compose = createComposeRule()

    // Compose exposes the editable buffer to in-process tests even when
    // masking is active. Check the secure field's obfuscation state directly.
    private fun assertMasked(expected: Boolean) {
        val semantics = compose.onNode(hasSetTextAction()).fetchSemanticsNode().config
        assertEquals(expected, semantics[SemanticsProperties.IsPasswordObfuscated])
    }

    @Test fun delayedOwnerUpdateDoesNotReplaceNewerInput() {
        val input = ControlledTextInput("")
        var model = ""
        input.field.edit { append("one") }
        input.flush { model = it }
        input.field.edit { append(" two") }
        input.accept(model)
        assertEquals("one two", input.field.text.toString())
        input.flush { model = it }
        assertEquals("one two", model)
        input.accept("")
        assertEquals("", input.field.text.toString())
    }

    @Test fun passwordInputKeepsFastEditsAcrossImeVisibilityAndClear() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val password = mutableStateOf("")
        val completed = AtomicReference<String?>(null)
        val secret = "device-Password-123456789"
        compose.setContent {
            KArchiverTheme(dynamicColor = false, microAnimations = false) {
                KArchiverPasswordField(
                    value = password.value,
                    onValueChange = { password.value = it },
                    label = "Archive password",
                    onDone = { completed.set(password.value) }
                )
            }
        }
        compose.onNode(hasSetTextAction()).assertIsDisplayed().performClick()
        listOf("device-", "Password-", "123456789").forEach { chunk ->
            compose.onNode(hasSetTextAction()).performTextInput(chunk)
        }
        compose.onNode(hasSetTextAction()).performImeAction()
        compose.waitUntil(5_000) { completed.get() != null }
        compose.runOnIdle {
            assertEquals(secret, password.value)
            assertEquals(secret, completed.get())
        }
        assertMasked(true)
        compose.onNodeWithContentDescription(context.getString(R.string.browser_show_password)).performClick()
        compose.onNodeWithContentDescription(context.getString(R.string.browser_hide_password)).assertIsDisplayed()
        assertMasked(false)
        compose.onNode(hasSetTextAction()).assertTextContains(secret)
        compose.onNodeWithContentDescription(context.getString(R.string.browser_hide_password)).performClick()
        assertMasked(true)
        compose.onNode(hasSetTextAction()).performTextClearance()
        compose.waitUntil(5_000) { password.value.isEmpty() }
        compose.onNode(hasSetTextAction()).performTextInput("second")
        compose.waitUntil(5_000) { password.value == "second" }
        compose.runOnIdle { password.value = "" }
        compose.onNode(hasSetTextAction()).performTextInput("after-reset")
        compose.waitUntil(5_000) { password.value == "after-reset" }
    }

    @Test fun searchInputKeepsFastEditsAcrossImeAndClear() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val query = mutableStateOf("")
        val searched = AtomicReference<String?>(null)
        val text = "archive:manual entry:notes-123456789"
        compose.setContent {
            KArchiverTheme(dynamicColor = false, microAnimations = false) {
                FileSearchField(
                    query = query.value,
                    onQueryChange = { query.value = it },
                    onClose = {},
                    onSearch = { searched.set(it) },
                    autoFocus = false
                )
            }
        }
        compose.onNode(hasSetTextAction()).assertIsDisplayed().performClick()
        listOf("archive:", "manual entry:", "notes-123456789").forEach { chunk ->
            compose.onNode(hasSetTextAction()).performTextInput(chunk)
        }
        compose.onNode(hasSetTextAction()).performImeAction()
        compose.waitUntil(5_000) { searched.get() != null }
        compose.runOnIdle {
            assertEquals(text, query.value)
            assertEquals(text, searched.get())
        }
        compose.onNodeWithContentDescription(context.getString(R.string.library_desc_clear)).performClick()
        compose.waitUntil(5_000) { query.value.isEmpty() }
        compose.onNode(hasSetTextAction()).performClick().performTextInput("new-query")
        compose.waitUntil(5_000) { query.value == "new-query" }
        compose.onNode(hasSetTextAction()).assertTextContains("new-query")
    }
}
