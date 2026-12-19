package com.snaix.pikpak.account

import android.app.Activity
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.snaix.pikpak.DroidApplication
import com.snaix.pikpak.R
import com.snaix.pikpak.TransferService
import com.snaix.pikpak.WorkspaceWidget
import com.snaix.pikpak.player.InAppPlayback
import com.snaix.pikpak.settings.APPEARANCE_SYSTEM_COLORS
import com.snaix.pikpak.settings.APPEARANCE_THEME
import com.snaix.pikpak.settings.appearancePreferences
import com.snaix.pikpak.settings.appearanceTheme
import com.snaix.pikpak.settings.applySavedTheme
import com.snaix.pikpak.settings.themeMode
import com.snaix.pikpak.ui.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal class AppPrivacy(private val application: DroidApplication) {
    private val prefs = application.getSharedPreferences("app_privacy", Context.MODE_PRIVATE)
    private val session = AppLockSession(prefs.getBoolean("enabled", false))
    private val currentState = MutableStateFlow(session.state)
    val state = currentState.asStateFlow()
    @Volatile var accessEpoch = 0L
        private set
    private val handler = Handler(Looper.getMainLooper())
    private val visible = mutableSetOf<Activity>()
    private val lockWhenHidden = Runnable {
        if (visible.isEmpty() && session.state.challenge == null) lock()
    }

    init {
        ContextCompat.registerReceiver(application, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_SCREEN_OFF) lock()
                TransferService.refreshPausedPrivacy(application, screenOff = intent.action == Intent.ACTION_SCREEN_OFF)
                WorkspaceWidget.refresh(application, screenOff = intent.action == Intent.ACTION_SCREEN_OFF)
            }
        }, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun configure(enabled: Boolean): Boolean {
        if (session.state.locked) return false
        if (enabled && !application.getSystemService(KeyguardManager::class.java).isDeviceSecure) return false
        if (!prefs.edit().putBoolean("enabled", enabled).commit()) return false
        if (enabled && !session.state.enabled) InAppPlayback.closeForPrivacy()
        session.configure(enabled)
        publish()
        return true
    }

    fun started(activity: Activity) {
        // Several activities may overlap during an in-app transition.
        visible.add(activity)
        handler.removeCallbacks(lockWhenHidden)
    }

    fun stopped(activity: Activity) {
        visible.remove(activity)
        if (visible.isEmpty()) handler.post(lockWhenHidden)
    }

    fun lock() {
        val wasLocked = session.state.locked
        session.lock()
        publish()
        if (!wasLocked && session.state.locked) InAppPlayback.closeForPrivacy()
    }

    fun beginChallenge(): Long? = session.beginChallenge().also { publish() }

    fun completeChallenge(challenge: Long, verified: Boolean) {
        session.completeChallenge(challenge, verified, visible.isNotEmpty())
        publish()
    }

    private fun publish() {
        val enabledChanged = currentState.value.enabled != session.state.enabled
        val accessChanged = enabledChanged || currentState.value.locked != session.state.locked
        if (accessChanged) accessEpoch++
        currentState.value = session.state
        if (enabledChanged) TransferService.refreshPausedPrivacy(application)
        if (accessChanged) WorkspaceWidget.refresh(application)
    }
}

internal val Context.appPrivacy: AppPrivacy? get() = (applicationContext as? DroidApplication)?.appPrivacy

internal fun Context.appLockScreen(unlock: () -> Unit) = ScrollView(this).apply {
    val surface = ColorUtils.setAlphaComponent(themeColor(android.R.attr.colorBackground), 255)
    val accent = ColorUtils.setAlphaComponent(accentColor(), 255)
    val onAccent = if (ColorUtils.calculateContrast(Color.WHITE, accent) >= 4.5) Color.WHITE else Color.BLACK
    val badge = ColorUtils.blendARGB(surface, accent, 0.12f)
    val badgeInk = if (ColorUtils.calculateContrast(accent, badge) >= 3.0) accent
        else contentTextColors()?.defaultColor ?: onAccent
    isFillViewport = true
    setBackgroundColor(surface)
    addView(column().apply {
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(24), dp(24), dp(24), dp(32))
        val heading = column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            addView(ImageView(context).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(badge) }
                setPadding(dp(16), dp(16), dp(16), dp(16))
                setImageDrawable(context.icon(Symbol.Lock, badgeInk))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(64), dp(64)))
            addView(label(getString(R.string.privacy_locked), 30f).apply {
                gravity = Gravity.CENTER
                maxWidth = dp(360)
                setTypeface(typeface, Typeface.BOLD)
                ViewCompat.setAccessibilityHeading(this, true)
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(20) })
        }
        addView(FrameLayout(context).apply {
            addView(heading, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
        }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        addView(button(getString(R.string.privacy_unlock_action), unlock).apply {
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(onAccent)
            minWidth = dp(224)
            minimumHeight = dp(56)
            setPadding(dp(24), dp(12), dp(24), dp(12))
            val fill = GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(accent)
            }
            background = RippleDrawable(ColorStateList.valueOf(ColorUtils.setAlphaComponent(onAccent, 35)), fill, null)
            backgroundTintList = null
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(36) })
    })
}

abstract class PrivacyActivity : AppCompatActivity() {
    internal val privacy get() = (application as DroidApplication).appPrivacy
    protected val privateMode get() = privacy.state.value.enabled
    internal val appLocked get() = privacy.state.value.locked
    private var palette = 0
    private val appearanceChanges = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == APPEARANCE_THEME || key == APPEARANCE_SYSTEM_COLORS) refreshAppearance()
    }

    private fun refreshAppearance() {
        if (isFinishing || isDestroyed) return
        if (appearanceTheme() != palette) recreate() else applySavedTheme()
    }

    private val deferred = ArrayDeque<() -> Unit>()
    private var cover: ComponentDialog? = null
    private var contentVisibility: Int? = null
    private var renderedLocked = false
    private var started = false
    private var challenge: Long? = null
    private var credentialChallenge: Long? = null
    private var promptSignal: CancellationSignal? = null
    private val credential = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val pending = credentialChallenge
        credentialChallenge = null
        if (pending != null && pending == challenge) finishChallenge(result.resultCode == Activity.RESULT_OK)
    }

    override fun attachBaseContext(newBase: Context) {
        // Apply both choices on the first configuration, including when returning from Settings.
        // Applying night mode after a palette-driven recreation would create the activity twice.
        delegate.localNightMode = newBase.appearancePreferences().themeMode().nightMode
        super.attachBaseContext(newBase)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        palette = appearanceTheme()
        setTheme(palette)
        protectSnapshots()
        super.onCreate(savedInstanceState)
        lifecycleScope.launch { privacy.state.collect(::renderPrivacy) }
    }

    override fun onStart() {
        started = true
        privacy.started(this)
        super.onStart()
        renderPrivacy(privacy.state.value)
    }

    override fun onPostResume() {
        super.onPostResume()
        appearancePreferences().registerOnSharedPreferenceChangeListener(appearanceChanges)
        refreshAppearance()
        renderPrivacy(privacy.state.value)
        drainDeferred()
    }

    override fun onPause() {
        appearancePreferences().unregisterOnSharedPreferenceChangeListener(appearanceChanges)
        super.onPause()
    }

    override fun onStop() {
        started = false
        privacy.stopped(this)
        removeCover()
        super.onStop()
    }

    override fun onDestroy() {
        finishChallenge(false)
        removeCover()
        deferred.clear()
        super.onDestroy()
    }

    internal fun afterAppUnlock(action: () -> Unit) {
        if (!appLocked) action()
        else if (deferred.size < 16) deferred.addLast(action)
    }

    protected open fun onAppLocked() {}

    private fun drainDeferred() {
        while (!appLocked && !isFinishing && !isDestroyed &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && deferred.isNotEmpty()
        ) deferred.removeFirst().invoke()
    }

    private fun protectSnapshots() {
        if (privateMode) window.addFlags(FLAG_SECURE) else window.clearFlags(FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(!privateMode)
    }

    private fun renderPrivacy(state: AppLockState) {
        protectSnapshots()
        if (challenge != null && challenge != state.challenge) cancelPrompt()
        if (state.locked && !renderedLocked) {
            renderedLocked = true
            dismissDialogs(supportFragmentManager)
            currentFocus?.clearFocus()
            ViewCompat.getWindowInsetsController(window.decorView)?.hide(WindowInsetsCompat.Type.ime())
            onAppLocked()
        }
        val content = findViewById<View>(android.R.id.content)
        if (state.locked) {
            if (content != null && contentVisibility == null) {
                contentVisibility = content.visibility
                content.visibility = View.INVISIBLE
            }
            if (started && !isFinishing && !isDestroyed && !isInPictureInPictureMode && cover == null) showCover()
        } else {
            renderedLocked = false
            removeCover()
            contentVisibility?.let { content?.visibility = it }
            contentVisibility = null
            drainDeferred()
        }
    }

    private fun dismissDialogs(manager: FragmentManager) {
        for (fragment in manager.fragments) {
            if (fragment is DialogFragment) fragment.dismissAllowingStateLoss()
            else if (fragment.isAdded) dismissDialogs(fragment.childFragmentManager)
        }
    }

    private fun showCover() {
        val dialog = ComponentDialog(this)
        val background = ColorUtils.setAlphaComponent(themeColor(android.R.attr.colorBackground), 255)
        dialog.setCancelable(false)
        dialog.onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { moveTaskToBack(true) }
        })
        dialog.setContentView(appLockScreen(::unlock))
        dialog.window?.apply {
            addFlags(FLAG_SECURE)
            setBackgroundDrawable(ColorDrawable(background))
        }
        dialog.show()
        dialog.window?.setLayout(MATCH_PARENT, MATCH_PARENT)
        cover = dialog
    }

    private fun removeCover() {
        cover?.dismiss()
        cover = null
    }

    private fun unlock() {
        if (credentialChallenge != null || !started) return
        val pending = privacy.beginChallenge() ?: return
        challenge = pending
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (!keyguard.isDeviceSecure) {
            unavailable()
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                val signal = CancellationSignal()
                promptSignal = signal
                BiometricPrompt.Builder(this).setTitle(getString(R.string.privacy_unlock))
                    .setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL).build()
                    .authenticate(signal, mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                            if (challenge == pending) finishChallenge(true)
                        }
                        override fun onAuthenticationError(code: Int, message: CharSequence) {
                            if (challenge == pending) finishChallenge(false)
                        }
                    })
            } else {
                @Suppress("DEPRECATION")
                val confirm = keyguard.createConfirmDeviceCredentialIntent(getString(R.string.privacy_unlock), null)
                if (confirm == null) unavailable() else {
                    credentialChallenge = pending
                    credential.launch(confirm)
                }
            }
        } catch (_: RuntimeException) {
            credentialChallenge = null
            unavailable()
        }
    }

    private fun unavailable() {
        finishChallenge(false)
        Toast.makeText(this, R.string.privacy_credential_required, Toast.LENGTH_LONG).show()
    }

    private fun finishChallenge(verified: Boolean) {
        val pending = challenge ?: return
        cancelPrompt()
        privacy.completeChallenge(pending, verified)
    }

    private fun cancelPrompt() {
        challenge = null
        val signal = promptSignal
        promptSignal = null
        signal?.cancel()
    }
}
