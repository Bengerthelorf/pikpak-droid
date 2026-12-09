package com.snaix.pikpak

import java.io.File

internal enum class TmdbCredentialSource { Custom, Application, Local }

internal fun validTmdbToken(token: String) = token.length in 32..4096 &&
    token.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "._~+-/=" }

internal class TmdbCredentialDefaults(directory: File, packagedToken: String) {
    private val token = packagedToken.takeIf(::validTmdbToken)
    private val optOut = File(directory, "application-token-disabled")

    val available get() = token != null
    val enabled get() = !optOut.exists()

    fun source(hasCustom: Boolean): TmdbCredentialSource = when {
        available -> if (enabled) TmdbCredentialSource.Application else TmdbCredentialSource.Local
        hasCustom -> TmdbCredentialSource.Custom
        else -> TmdbCredentialSource.Local
    }

    fun resolve(hasCustom: Boolean, readCustom: () -> String?): String? = when (source(hasCustom)) {
        TmdbCredentialSource.Custom -> readCustom()
        TmdbCredentialSource.Application -> token
        TmdbCredentialSource.Local -> null
    }

    fun setEnabled(enabled: Boolean): Boolean {
        if (enabled == this.enabled) return false
        if (enabled) check(optOut.delete())
        else {
            optOut.parentFile?.mkdirs()
            check(optOut.createNewFile())
        }
        return true
    }
}
