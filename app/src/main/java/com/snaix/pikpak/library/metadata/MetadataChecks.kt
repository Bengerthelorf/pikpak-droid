package com.snaix.pikpak.library.metadata

import com.snaix.pikpak.R
import com.snaix.pikpak.library.metatube.*
import com.snaix.pikpak.settings.DeviceSites
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

// Use only explicit test inputs, never library filenames. A missing sample
// is inconclusive. A successful lookup must return matching metadata, not just HTTP 200.
internal enum class LookupStatus(val label: Int) {
    Unconfigured(R.string.test_unset), Connected(R.string.test_connected),
    Waiting(R.string.lookup_waiting), Checking(R.string.lookup_checking),
    Available(R.string.lookup_available), Missing(R.string.lookup_missing),
    Absent(R.string.lookup_absent), Verification(R.string.lookup_verification),
    Region(R.string.lookup_region), Denied(R.string.lookup_denied), Limited(R.string.lookup_limited),
    Timeout(R.string.lookup_timeout), Network(R.string.lookup_network),
    Certificate(R.string.metadata_metatube_tls_error), Parse(R.string.rule_parse), Failed(R.string.lookup_failed)
}

internal fun lookupFailure(error: Exception): LookupStatus = when (error) {
    is SocketTimeoutException -> LookupStatus.Timeout
    is UnknownHostException, is java.net.ConnectException -> LookupStatus.Network
    is org.json.JSONException, is IllegalStateException, is IllegalArgumentException -> LookupStatus.Parse
    is SSLException -> LookupStatus.Certificate
    is MetaTubeFailure -> when {
        error.region -> LookupStatus.Region
        error.verification -> LookupStatus.Verification
        error.status == 404 -> LookupStatus.Missing
        error.status == 401 || error.status == 403 -> LookupStatus.Denied
        error.status == 429 -> LookupStatus.Limited
        else -> LookupStatus.Failed
    }
    else -> LookupStatus.Failed
}

private suspend fun probe(block: suspend () -> Boolean): LookupStatus = try {
    if (block()) LookupStatus.Available else LookupStatus.Missing
} catch (cancel: CancellationException) {
    throw cancel
} catch (error: Exception) {
    lookupFailure(error)
}

internal suspend fun testSamples(sample: SourceTest?, check: suspend (SourceTest) -> Boolean): LookupStatus {
    if (sample == null) return LookupStatus.Unconfigured
    val first = probe { check(sample) }
    return if (first == LookupStatus.Missing && sample.fallback != null) probe { check(sample.fallback) } else first
}

internal suspend fun checkDeviceSource(source: DeviceSource, sites: DeviceSites = DeviceSites()): LookupStatus =
    testSamples(source.test) { sample ->
        runInterruptible(Dispatchers.IO) {
            val client = DeviceMovieSources(setOf(source), sites)
            val expected = requireNotNull(metaTubeNumber(sample.expectedNumber))
            val hit = client.search(sample.query, manual = false).firstOrNull { sameMetaTubeNumber(it.number, expected) }
            hit != null && client.details(hit).let { sameMetaTubeNumber(it.number, expected) && it.title.isNotBlank() }
        }
    }

// The remote server owns its provider set. Without an explicit sample, only check the API.
internal suspend fun MetaTubeClient.checkRemoteSources(test: SourceTest?): LookupStatus {
    serverProviders()
    if (test == null) return LookupStatus.Connected
    return testSamples(test) { sample ->
        val expected = requireNotNull(metaTubeNumber(sample.expectedNumber))
        val matches = remoteCandidates(sample.query).filter { sameMetaTubeNumber(it.number, expected) }
        var failure: Exception? = null
        for (hit in matches) {
            try {
                val match = details(hit)
                if (sameMetaTubeNumber(match.number, expected) && match.title.isNotBlank()) return@testSamples true
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (lookupFailure(error) != LookupStatus.Missing) failure = error
            }
        }
        failure?.let { throw it }
        false
    }
}
