package com.snaix.pikpak.account

import android.content.Context
import android.graphics.Rect
import android.text.InputType
import android.text.TextUtils
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.autofill.AutofillManager
import android.widget.LinearLayout
import android.view.inputmethod.EditorInfo
import androidx.core.widget.NestedScrollView
import androidx.core.widget.doAfterTextChanged
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.snaix.pikpak.MainActivity
import com.snaix.pikpak.R
import com.snaix.pikpak.SettingsSection
import com.snaix.pikpak.settingsIntent
import com.snaix.pikpak.drive.CloudActions
import com.snaix.pikpak.ui.*
import com.snaix.pikpak.workspace.CloudModel
import dev.oneuiproject.oneui.layout.ToolbarLayout
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class LoginView(
    activity: MainActivity,
    private val model: CloudModel,
    private val actions: CloudActions,
    private val adding: Boolean,
) {
    val root = ToolbarLayout(activity).apply {
        setTitle(activity.getString(R.string.app_name))
        if (adding) showBackButton(model::cancelAccountLogin) else showNavigationButton = false
        isExpandable = true
        val config = resources.configuration
        setExpanded(config.fontScale <= 1.3f && config.screenHeightDp >= 765, false)
    }
    private val content = activity.column().apply { setPadding(activity.dp(24), activity.dp(16), activity.dp(24), activity.dp(22)) }
    private val message = activity.label("", 14f).apply {
        setTextColor(activity.themeColor(com.google.android.material.R.attr.colorError))
        maxLines = 3
        minHeight = activity.controlTouchSize
        ellipsize = TextUtils.TruncateAt.END
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = View.GONE
        setOnClickListener {
            AlertDialog.Builder(activity).setMessage(text).setPositiveButton(android.R.string.ok, null).show()
        }
    }
    private val email = activity.signInField(password = false, adding = adding)
    private val password = activity.signInField(password = true, adding = adding)
    private val remember = AppCompatCheckBox(activity).apply {
        id = if (adding) R.id.login_add_remember else R.id.login_remember
        minHeight = activity.controlTouchSize
        text = activity.getString(R.string.ui_remember_sign_in)
    }
    private val signIn = content.primaryAction().apply {
        setText(R.string.ui_sign_in)
        setOnClickListener { submit(activity) }
    }

    private fun submit(activity: MainActivity) {
        if (activity.appLocked || model.busy != null || activity.isFinishing) return
        val emailValue = email.editText?.text?.toString().orEmpty()
        val passwordValue = password.editText?.text?.toString().orEmpty()
        if (emailValue.isNotBlank() && passwordValue.isNotEmpty()) {
            WindowCompat.getInsetsController(activity.window, content).hide(WindowInsetsCompat.Type.ime())
            maskPassword()
            model.login(emailValue, passwordValue, remember.isChecked) {
                runCatching { activity.getSystemService(AutofillManager::class.java)?.commit() }
                password.editText?.text?.clear()
            }
        } else {
            val missing = if (emailValue.isBlank()) email else password
            missing.error = activity.getString(if (missing === email) R.string.ui_missing_email else R.string.ui_missing_password)
            missing.editText?.requestFocus()
            missing.editText?.let { WindowCompat.getInsetsController(activity.window, it).show(WindowInsetsCompat.Type.ime()) }
        }
    }

    private val verification = activity.button(activity.getString(R.string.ui_verify_in_browser)) { model.challenge?.let(actions::openVerification) }
    private val retrySession = activity.button(activity.getString(R.string.ui_retry_session), model::restoreSession)
    private val manualLogin = activity.button(activity.getString(R.string.ui_sign_in_password), model::useLoginForm)
    private val job: Job
    private val cancelBack = object : PreviewBackCallback({ root }) {
        override fun handleOnBackPressed() {
            restorePreview(animate = false)
            if (!activity.appLocked) model.cancelAccountLogin()
        }
    }

    init {
        if (adding) activity.onBackPressedDispatcher.addCallback(activity, cancelBack)
        val heading = activity.label("", 16f).apply {
            setPadding(0, 0, 0, activity.dp(17))
        }
        content.addFullWidth(heading)
        val accounts = activity.button(activity.getString(R.string.account_switch)) { activity.chooseAccount(model) }
        val cancelAccount = activity.button(activity.getString(R.string.ui_cancel), model::cancelAccountLogin)
        listOf(retrySession, manualLogin, accounts, cancelAccount).forEach { it.minimumHeight = activity.controlTouchSize }
        listOf(email, password, remember, message, retrySession, manualLogin, signIn,
            accounts, cancelAccount).forEach { view ->
            content.addView(view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.bottomMargin = activity.dp(10) })
        }
        val utilities = listOf(
            activity.button(activity.getString(R.string.ui_local_gcid)) { actions.chooseHash() },
            activity.button(activity.getString(R.string.ui_appearance)) {
                if (!activity.appLocked) activity.startActivity(settingsIntent(activity, SettingsSection.Display))
            },
        )
        utilities.forEach { it.minimumHeight = activity.controlTouchSize }
        val gap = activity.resources.getDimensionPixelSize(R.dimen.action_button_spacing)
        val spacer = View(activity).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        val utility = object : LinearLayout(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val slot = (MeasureSpec.getSize(widthMeasureSpec) - gap) / 2
                val stack = utilities.any { it.paint.measureText(it.text.toString()) + it.paddingLeft + it.paddingRight > slot }
                orientation = if (stack) VERTICAL else HORIZONTAL
                utilities.forEach { button ->
                    (button.layoutParams as LayoutParams).apply {
                        width = if (stack) MATCH_PARENT else 0
                        weight = if (stack) 0f else 1f
                    }
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
        utilities.forEachIndexed { index, button ->
            if (index > 0) utility.addView(spacer, LinearLayout.LayoutParams(gap, gap))
            utility.addView(button, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        content.addFullWidth(utility)
        // A browser challenge is appended so it does not move the form's existing actions.
        verification.visibility = View.GONE
        content.addView(verification, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = activity.dp(10)
        })
        // Include the submit button in the requested area as the keyboard or a field error
        // changes the viewport. On very short windows the focused field takes priority.
        fun showPasswordAndSubmit() {
            content.post {
                if (!content.isAttachedToWindow || !password.hasFocus() || !signIn.isShown ||
                    ViewCompat.getRootWindowInsets(content)?.isVisible(WindowInsetsCompat.Type.ime()) != true) return@post
                val inset = activity.dp(8)
                content.requestRectangleOnScreen(Rect(0, password.top - inset, content.width, signIn.bottom + inset), true)
            }
        }
        listOf(email, password).forEach { field ->
            field.editText?.doAfterTextChanged { value ->
                if (field.error != null && !value.isNullOrEmpty()) field.error = null
            }
            field.editText?.setOnFocusChangeListener { _, focused ->
                if (focused && root.isExpanded) root.setExpanded(false, true)
                if (focused && field === password) showPasswordAndSubmit()
            }
        }
        signIn.addOnLayoutChangeListener { _, _, _, _, bottom, _, _, _, oldBottom ->
            if (oldBottom != bottom) showPasswordAndSubmit()
        }
        password.editText?.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) false else signIn.performClick()
        }
        val scroll = NestedScrollView(activity).apply {
            addView(content)
            addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                if (bottom - top < oldBottom - oldTop) showPasswordAndSubmit()
                if (right - left != oldRight - oldLeft) content.centerActionColumn(right - left)
            }
        }
        root.addView(scroll, ToolbarLayout.ToolbarLayoutParams(MATCH_PARENT, MATCH_PARENT))
        job = activity.lifecycleScope.launch {
            model.observe { LoginState(model.busy, model.authError, model.challenge, model.canRetrySession,
                model.accountProfiles.isNotEmpty(), model.accountEmail, model.signInRequired) }.collect {
                (busy, error, challenge, canRetrySession, hasAccounts, accountEmail, expired) ->
                accounts.showWhen(hasAccounts && !adding)
                accounts.isEnabled = busy == null
                cancelAccount.showWhen(adding)
                cancelBack.isEnabled = adding && busy == null
                cancelAccount.isEnabled = busy == null
                if (email.editText?.text.isNullOrBlank() && accountEmail != null && !adding) {
                    email.editText?.setText(accountEmail)
                }
                root.setTitle(activity.getString(when {
                    adding -> R.string.account_add
                    expired -> R.string.session_expired_title
                    else -> R.string.app_name
                }))
                heading.setText(when {
                    canRetrySession -> R.string.ui_session_unavailable
                    expired -> R.string.session_expired_description
                    else -> R.string.ui_sign_in_cloud_intro
                })
                listOf(email, password, remember, signIn).forEach { it.showWhen(!canRetrySession) }
                manualLogin.showWhen(canRetrySession)
                manualLogin.isEnabled = busy == null
                signIn.isEnabled = busy == null
                signIn.text = busy ?: activity.getString(if (expired) R.string.session_sign_in_action else R.string.ui_sign_in)
                email.isEnabled = busy == null
                password.isEnabled = busy == null
                remember.isEnabled = busy == null
                showMessage(error.takeUnless { expired && challenge == null })
                verification.showWhen(challenge != null)
                verification.isEnabled = busy == null
                retrySession.showWhen(canRetrySession)
                retrySession.isEnabled = busy == null
            }
        }
    }

    private fun showMessage(value: String?) {
        message.text = value.orEmpty()
        message.showWhen(!value.isNullOrEmpty())
    }

    private data class LoginState(
        val busy: String?, val error: String?, val challenge: String?, val canRetrySession: Boolean,
        val hasAccounts: Boolean, val accountEmail: String?, val expired: Boolean,
    )

    fun maskPassword() = password.hideRevealedPassword()

    fun dispose() {
        cancelBack.remove()
        job.cancel()
    }
}

internal fun Context.signInField(password: Boolean, adding: Boolean) = TextInputLayout(this).apply {
    hint = context.getString(if (password) R.string.ui_password else R.string.ui_email)
    if (password) {
        // Do not restore the toggle in the revealed state after a configuration change.
        isSaveFromParentEnabled = false
        endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
    }
    addView(TextInputEditText(context).apply {
        id = when {
            password -> R.id.login_password
            adding -> R.id.login_add_email
            else -> R.id.login_email
        }
        imeOptions = if (password) EditorInfo.IME_ACTION_DONE else EditorInfo.IME_ACTION_NEXT
        val variation = if (password) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        configureSingleLineInput(InputType.TYPE_CLASS_TEXT or variation)
        minHeight = context.controlTouchSize
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
        if (password) setAutofillHints(View.AUTOFILL_HINT_PASSWORD)
        else setAutofillHints(View.AUTOFILL_HINT_USERNAME, View.AUTOFILL_HINT_EMAIL_ADDRESS)
    })
}

internal fun TextInputLayout.hideRevealedPassword() {
    val edit = editText ?: return
    if (edit.transformationMethod is PasswordTransformationMethod) return
    // Let the Material delegate also reset the eye icon, without playing a click sound.
    findViewById<View>(com.google.android.material.R.id.text_input_end_icon)?.callOnClick()
    if (edit.transformationMethod !is PasswordTransformationMethod) {
        edit.transformationMethod = PasswordTransformationMethod.getInstance()
    }
}
