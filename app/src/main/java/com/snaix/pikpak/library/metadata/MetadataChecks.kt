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

// Fixed public samples keep library filenames out of diagnostics. A missing sample
// is inconclusive. A successful lookup must return matching metadata, not just HTTP 200.
internal enum class LookupStatus(val label: Int) {
    Waiting(R.string.lookup_waiting), Checking(R.string.lookup_checking),
    Available(R.string.lookup_available), Missing(R.string.lookup_missing),
    Absent(R.string.lookup_absent), Verification(R.string.lookup_verification),
    Region(R.string.lookup_region), Denied(R.string.lookup_denied), Limited(R.string.lookup_limited),
    Timeout(R.string.lookup_timeout), Network(R.string.lookup_network),
    Certificate(R.string.metadata_metatube_tls_error), Failed(R.string.lookup_failed)
}

internal fun lookupFailure(error: Exception): LookupStatus = when (error) {
    is SocketTimeoutException -> LookupStatus.Timeout
    is UnknownHostException -> LookupStatus.Network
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

internal suspend fun checkDeviceSource(source: DeviceSource, sites: DeviceSites = DeviceSites()): LookupStatus = probe {
    runInterruptible(Dispatchers.IO) {
        val client = DeviceMovieSources(setOf(source), sites)
        val code = "T28-557"
        val hit = client.search(code, manual = false).firstOrNull { sameMetaTubeNumber(it.number, code) }
        hit != null && client.details(hit).let { sameMetaTubeNumber(it.number, code) && it.title.isNotBlank() }
    }
}

internal data class RemoteChecks(val results: Map<String, LookupStatus>, val untested: Set<String>)

internal suspend fun MetaTubeClient.checkRemoteSources(
    progress: (String, LookupStatus) -> Unit
): RemoteChecks {
    val providers = serverProviders()
    // These providers index this sample. Other registered catalogues can use
    // unrelated numbering schemes and must not be marked down for missing it.
    val sample = "SSNI-776"
    val results = linkedMapOf<String, LookupStatus>()
    fun report(name: String, status: LookupStatus) {
        results[name] = status
        progress(name, status)
    }
    suspend fun verify(name: String, candidates: suspend () -> List<MetaTubeCandidate>) {
        report(name, LookupStatus.Checking)
        report(name, probe {
            val hit = candidates().firstOrNull { it.provider.equals(name, true) && sameMetaTubeNumber(it.number, sample) }
            hit != null && details(hit).title.isNotBlank()
        })
    }
    if (providers == null) {
        // Older reverse proxies only expose combined search.
        val hits = remoteCandidates(sample)
        for (name in hits.map { it.provider }.distinct()) verify(name) { hits }
        return RemoteChecks(results, emptySet())
    }
    val remaining = providers.toMutableSet()
    for (name in DeviceSource.entries.map { it.label } + "FANZA") {
        val actual = providers.firstOrNull { it.equals(name, true) }
        if (actual == null) {
            if (name != "FANZA") report(name, LookupStatus.Absent)
            continue
        }
        remaining.remove(actual)
        verify(actual) { remoteCandidates(sample, actual) }
    }
    return RemoteChecks(results, remaining)
}
