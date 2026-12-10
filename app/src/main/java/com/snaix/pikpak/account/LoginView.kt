package com.snaix.pikpak.account

import android.text.InputType
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.autofill.AutofillManager
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.snaix.pikpak.MainActivity
import com.snaix.pikpak.R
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
) {
    val root = ToolbarLayout(activity).apply {
        setTitle(activity.getString(R.string.app_name))
        showNavigationButton = false
        isExpandable = true
        setExpanded(true, false)
    }
    private val content = activity.column().apply { setPadding(activity.dp(24), activity.dp(16), activity.dp(24), activity.dp(22)) }
    private val message = activity.label("", 14f).apply {
        setTextColor(activity.themeColor(com.google.android.material.R.attr.colorError))
        setLines(2)
        ellipsize = TextUtils.TruncateAt.END
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = View.INVISIBLE
        setOnClickListener {
            AlertDialog.Builder(activity).setMessage(text).setPositiveButton(android.R.string.ok, null).show()
        }
    }
    private val email = field(activity, activity.getString(R.string.ui_email), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
    private val password = field(activity, activity.getString(R.string.ui_password), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, password = true)
    private val remember = AppCompatCheckBox(activity).apply {
        text = activity.getString(R.string.ui_remember_sign_in)
    }
    private val signIn = activity.button(activity.getString(R.string.ui_sign_in)) {
        val emailValue = email.editText?.text?.toString().orEmpty()
        val passwordValue = password.editText?.text?.toString().orEmpty()
        if (emailValue.isNotBlank() && passwordValue.isNotEmpty()) {
            WindowCompat.getInsetsController(activity.window, content).hide(androidx.core.view.WindowInsetsCompat.Type.ime())
            model.login(emailValue, passwordValue, remember.isChecked) {
                runCatching { activity.getSystemService(AutofillManager::class.java)?.commit() }
                password.editText?.text?.clear()
            }
        } else {
            showMessage(activity.getString(R.string.ui_missing_credentials))
        }
    }.apply {
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
    }
    private val verification = activity.button(activity.getString(R.string.ui_verify_in_browser)) { model.challenge?.let(actions::openVerification) }
    private val retrySession = activity.button(activity.getString(R.string.ui_retry_session), model::restoreSession)
    private val manualLogin = activity.button(activity.getString(R.string.ui_sign_in_password), model::useLoginForm)
    private val job: Job

    init {
        val heading = activity.label("", 16f).apply {
            setPadding(0, 0, 0, activity.dp(17))
        }
        content.addFullWidth(heading)
        val accounts = activity.button(activity.getString(R.string.account_switch)) { activity.chooseAccount(model) }
        val cancelAccount = activity.button(activity.getString(R.string.ui_cancel), model::cancelAccountLogin)
        listOf(email, password, remember, message, retrySession, manualLogin, signIn,
            accounts, cancelAccount).forEach { view ->
            content.addView(view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.bottomMargin = activity.dp(10) })
        }
        val utility = activity.row()
        utility.addView(activity.button(activity.getString(R.string.ui_local_gcid)) { actions.chooseHash() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        utility.addView(activity.button(activity.getString(R.string.ui_appearance), actions::theme),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginStart = activity.resources.getDimensionPixelSize(R.dimen.action_button_spacing)
            })
        content.addFullWidth(utility)
        // A browser challenge is appended so it does not move the form's existing actions.
        verification.visibility = View.GONE
        content.addView(verification, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = activity.dp(10)
        })
        root.addView(ScrollView(activity).apply { addView(content) }, ToolbarLayout.ToolbarLayoutParams(MATCH_PARENT, MATCH_PARENT))
        job = activity.lifecycleScope.launch {
            model.observe { LoginState(model.busy, model.authError, model.challenge, model.canRetrySession,
                model.accountProfiles.isNotEmpty(), model.accountEmail, model.addingAccount, model.signedIn) }.collect {
                (busy, error, challenge, canRetrySession, hasAccounts, accountEmail, adding, signedIn) ->
                accounts.showWhen(hasAccounts)
                accounts.isEnabled = busy == null
                cancelAccount.showWhen(adding && signedIn)
                cancelAccount.isEnabled = busy == null
                if (email.editText?.text.isNullOrBlank() && accountEmail != null && !adding) {
                    email.editText?.setText(accountEmail)
                }
                heading.text = if (canRetrySession) activity.getString(R.string.ui_session_unavailable) else activity.getString(R.string.ui_sign_in_cloud_intro)
                listOf(email, password, remember, signIn).forEach { it.showWhen(!canRetrySession) }
                manualLogin.showWhen(canRetrySession)
                manualLogin.isEnabled = busy == null
                signIn.isEnabled = busy == null
                signIn.text = busy ?: activity.getString(R.string.ui_sign_in)
                email.isEnabled = busy == null
                password.isEnabled = busy == null
                remember.isEnabled = busy == null
                showMessage(error)
                verification.showWhen(challenge != null)
                verification.isEnabled = busy == null
                retrySession.showWhen(canRetrySession)
                retrySession.isEnabled = busy == null
            }
        }
    }

    private fun showMessage(value: String?) {
        message.text = value.orEmpty()
        message.visibility = if (value.isNullOrEmpty()) View.INVISIBLE else View.VISIBLE
    }

    private data class LoginState(
        val busy: String?, val error: String?, val challenge: String?, val canRetrySession: Boolean,
        val hasAccounts: Boolean, val accountEmail: String?, val adding: Boolean, val signedIn: Boolean,
    )

    private fun field(activity: MainActivity, title: String, kind: Int, password: Boolean = false) =
        TextInputLayout(activity).apply {
            hint = title
            if (password) endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
            addView(TextInputEditText(context).apply {
                id = if (password) R.id.login_password else R.id.login_email
                inputType = kind
                isSingleLine = true
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
                if (password) setAutofillHints(View.AUTOFILL_HINT_PASSWORD)
                else setAutofillHints(View.AUTOFILL_HINT_USERNAME, View.AUTOFILL_HINT_EMAIL_ADDRESS)
                isSaveEnabled = !password
            })
        }

    fun dispose() { job.cancel() }
}
