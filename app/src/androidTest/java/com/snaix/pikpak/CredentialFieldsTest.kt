package com.snaix.pikpak

import android.content.Context
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.appcompat.view.ContextThemeWrapper
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.textfield.TextInputEditText
import com.snaix.pikpak.account.hideRevealedPassword
import com.snaix.pikpak.account.signInField
import com.snaix.pikpak.settings.metadataConnectionField
import com.snaix.pikpak.ui.configureSingleLineInput
import org.junit.Assert.*
import org.junit.Test

class CredentialFieldsTest {
    private fun onMain(block: Context.() -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var result: Result<Unit>? = null
        instrumentation.runOnMainSync {
            result = runCatching { ContextThemeWrapper(instrumentation.targetContext, R.style.AppTheme).block() }
        }
        checkNotNull(result).getOrThrow()
    }

    private fun EditText.checkProtected() {
        setText("example")
        assertTrue(transformationMethod is PasswordTransformationMethod)
        assertFalse(transformationMethod.getTransformation(text, this).toString().contains("example"))
        assertFalse(isSaveEnabled)
        assertNotEquals(0, imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
    }

    @Test fun loginMaskAndEyeResetTogether() = onMain {
        val login = signInField(password = true, adding = false)
        val input = checkNotNull(login.editText)
        val eye = checkNotNull(login.findViewById<View>(com.google.android.material.R.id.text_input_end_icon))
        input.checkProtected()
        assertFalse(login.isSaveFromParentEnabled)
        assertEquals(EditorInfo.IME_ACTION_DONE, input.imeOptions and EditorInfo.IME_MASK_ACTION)
        repeat(2) {
            assertTrue(eye.callOnClick())
            assertFalse(input.transformationMethod is PasswordTransformationMethod)
            login.hideRevealedPassword()
            login.hideRevealedPassword()
            assertTrue(input.transformationMethod is PasswordTransformationMethod)
            assertEquals("example", input.text.toString())
        }
        val email = checkNotNull(signInField(password = false, adding = false).editText)
        val added = checkNotNull(signInField(password = false, adding = true).editText)
        assertNotEquals(email.id, added.id)
        assertFalse(email.transformationMethod is PasswordTransformationMethod)
        assertTrue(email.isSaveEnabled)
    }

    @Test fun tokensAndArchivePasswordsAreMasked() = onMain {
        metadataConnectionField(InputType.TYPE_TEXT_VARIATION_PASSWORD, R.string.tmdb_token).checkProtected()
        TextInputEditText(this).apply {
            configureSingleLineInput(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        }.checkProtected()
        val endpoint = metadataConnectionField(InputType.TYPE_TEXT_VARIATION_URI, R.string.metadata_metatube_server)
        assertFalse(endpoint.transformationMethod is PasswordTransformationMethod)
    }
}
