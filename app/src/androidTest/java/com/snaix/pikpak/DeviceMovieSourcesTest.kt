package com.snaix.pikpak

import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class DeviceMovieSourcesTest {
    private val args get() = InstrumentationRegistry.getArguments()

    @Test fun siteAddresses() {
        val site = DeviceSource.MissAv
        assertEquals("missav123.com/dm285/ja", siteAddress(site, "https://missav123.com/dm285/ja/"))
        assertEquals("missav.ws", siteAddress(site, "MissAV.ws"))
        listOf("http://example.org", "user@example.org", "127.0.0.1", "example.org:443", "example.org/ja?x", "example.org/../ja").forEach {
            assertNull(siteAddress(site, it))
        }
        assertNull(siteAddress(DeviceSource.JavBus, "example.org/dm285/ja"))
    }

    @Test fun successfulLookupRearmsOnlyItsOwnAddress() {
        WorkspaceFixtureApplication(InstrumentationRegistry.getInstrumentation().targetContext).use { app ->
            val prefs = app.appearancePreferences()
            val site = DeviceSource.MissAv
            val shown = site.key + "_shown"
            val other = DeviceSource.Jav321.key + "_shown"
            val sites = DeviceSites.read(app)
            prefs.edit().putString(shown, "another.example").putString(other, "www.jav321.com")
                .putBoolean(site.key + "_prompt", false).apply()
            sites.lookupSucceeded(site)
            assertEquals("another.example", prefs.getString(shown, null))
            prefs.edit().putString(shown, sites.hosts.getValue(site)).apply()
            sites.lookupSucceeded(site)
            assertFalse(prefs.contains(shown))
            assertTrue(prefs.contains(other))
            assertFalse(prefs.getBoolean(site.key + "_prompt", true))
        }
    }

    @Test fun liveDistributedBatch() {
        val numbers = args.getString("batchNumbers")?.split(',')?.distinct() ?: return
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val clients = checkNotNull(MetaTubeConfigStore(app).readActive()).automaticClients()
        val sites = clients.keys.filterNotNull()
        runBlocking(Dispatchers.Main) {
            val requests = LibraryMetadataRequests(6) { true }
            val active = mutableSetOf<String>()
            val counts = mutableMapOf<DeviceSource?, Int>()
            val peaks = mutableMapOf<DeviceSource?, Int>()
            var peak = 0
            val matches = numbers.map { number ->
                async {
                    requests.firstMatch(LibraryMetadataProvider.MetaTube, sites, distribute = true) { site ->
                        check(active.add(number))
                        counts[site] = counts.getOrDefault(site, 0) + 1
                        peaks[site] = maxOf(peaks.getOrDefault(site, 0), counts.getValue(site))
                        peak = maxOf(peak, active.size)
                        try {
                            val client = clients.getValue(site)
                            client.search(number, number).firstOrNull()?.let { client.details(it) }
                                ?.takeIf { sameMetaTubeNumber(it.movie.number, number) }
                        } finally {
                            counts[site] = counts.getValue(site) - 1
                            active.remove(number)
                        }
                    }.value
                }
            }.map { it.await() }
            Log.i("DeviceLookup", "batch=${numbers.size} matched=${matches.count { it != null }} peak=$peak sites=$peaks")
            assertTrue(peaks.values.all { it <= 6 })
            assertTrue(matches.any { it != null })
        }
    }

    @Test fun liveAutomaticMatch() {
        val number = args.getString("matchNumber") ?: return
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val store = MetaTubeConfigStore(app)
        val clients = checkNotNull(store.readActive()).automaticClients()
        runBlocking(Dispatchers.Main) {
            val requests = LibraryMetadataRequests { true }
            val match = store.lookupMetaTubeMatch(clients, requests, number, null) { true }
            val movie = checkNotNull(match.value).movie
            assertTrue(sameMetaTubeNumber(movie.number, number))
            Log.i("DeviceLookup", "parallel=${store.parallelSites} matched=${movie.provider}")
        }
    }

    @Test fun liveConfiguredSites() {
        val number = args.getString("diagnoseNumber") ?: return
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val connection = checkNotNull(MetaTubeConfigStore(app).readActive())
        runBlocking(Dispatchers.IO) {
            for ((site, client) in connection.automaticClients()) {
                val outcome = try {
                    val candidate = client.search(number, number).firstOrNull()
                    if (candidate == null) "no match"
                    else if (sameMetaTubeNumber(client.details(candidate).movie.number, number)) "matched" else "different"
                } catch (failure: MetaTubeFailure) {
                    "HTTP ${failure.status}, verification=${failure.verification}"
                } catch (failure: Exception) {
                    failure.javaClass.simpleName
                }
                Log.i("DeviceLookup", "site=${site?.name ?: "remote"} result=$outcome")
            }
        }
    }

    @Test fun configuredMissLookup() = runBlocking {
        val address = args.getString("missAddress") ?: return@runBlocking
        val site = DeviceSource.MissAv
        val sites = DeviceSites(DeviceSites().hosts + (site to requireNotNull(siteAddress(site, address))),
            InstrumentationRegistry.getInstrumentation().targetContext)
        Log.i("DeviceLookup", "configured lookup: ${checkDeviceSource(site, sites)}")
    }

    @Test fun distributorNumberKeepsMixedPrefix() {
        assertEquals("t2800557", jav321Sku("T28-557"))
        assertEquals("ssni00776", jav321Sku("SSNI-776"))
        assertNull(jav321Sku("052716-003"))
    }

    @Test fun localModeNeedsNoServerAndKeepsServerSettings() {
        WorkspaceFixtureApplication(InstrumentationRegistry.getInstrumentation().targetContext).use { app ->
            val store = MetaTubeConfigStore(app)
            assertFalse(store.device)
            store.selectDevice(true)
            assertEquals(setOf(DeviceSource.Jav321), store.sources)
            store.setSource(DeviceSource.MissAv, true)
            store.setSource(DeviceSource.Jav321, false)
            assertEquals(setOf(DeviceSource.MissAv), checkNotNull(store.readActive()).sources)
            assertTrue(store.active)
            assertTrue(checkNotNull(store.readActive()).device)
            store.save(MetaTubeConnection(Uri.parse("https://example.invalid"), "private"))
            assertNull(store.readActive()?.token)
            store.setRemote(true)
            assertTrue(checkNotNull(store.readActive()).remote)
            assertTrue(checkNotNull(store.readActive()).device)
            store.selectDevice(false)
            assertEquals("private", store.readActive()?.token)
            store.selectDevice(true)
            assertEquals(setOf(DeviceSource.MissAv), store.readActive()?.sources)
            store.setSource(DeviceSource.MissAv, false)
            assertFalse(store.device)
            assertTrue(checkNotNull(store.readActive()).remote)
            store.setRemote(false)
            assertNull(store.readActive())
            assertEquals("private", store.read()?.token)
            store.selectDevice(true)
            assertEquals(setOf(DeviceSource.Jav321), store.sources)
            store.clear()
        }
    }

    @Test fun existingLocalUsersKeepJav321UntilTheyDisableIt() {
        WorkspaceFixtureApplication(InstrumentationRegistry.getInstrumentation().targetContext).use { app ->
            app.appearancePreferences().edit().putBoolean("metadata_on_device", true)
                .putBoolean("metadata_device_javbus", true).commit()
            val store = MetaTubeConfigStore(app)
            assertEquals(setOf(DeviceSource.Jav321, DeviceSource.JavBus), store.readActive()?.sources)
            store.selectDevice(false)
            store.selectDevice(true)
            assertTrue(DeviceSource.Jav321 in store.sources)
            store.setSource(DeviceSource.Jav321, false)
            assertEquals(setOf(DeviceSource.JavBus), store.readActive()?.sources)
        }
    }

    @Test fun localAccessErrorsNeverAskForServerCredentials() {
        assertEquals(R.string.lookup_denied, metaTubeFailureText(MetaTubeFailure(403, site = true)))
        assertEquals(R.string.lookup_verification, metaTubeFailureText(MetaTubeFailure(403, site = true, verification = true)))
        assertEquals(R.string.metadata_metatube_auth_error, metaTubeFailureText(MetaTubeFailure(401)))
    }

    @Test fun liveRemoteReport() {
        assumeTrue(args.getString("remoteReport") == "yes")
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val client = MetaTubeClient(checkNotNull(MetaTubeConfigStore(app).read()))
        runBlocking {
            val result = client.checkRemoteSources { name, status -> Log.i("DeviceLookup", "$name $status") }
            assertTrue(result.results.values.any { it == LookupStatus.Available })
            assertFalse(result.untested.any { it in result.results })
        }
    }

    @Test fun liveCombinedLookup() {
        assumeTrue(args.getString("combinedLookup") == "yes")
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val server = checkNotNull(MetaTubeConfigStore(app).read())
        val client = MetaTubeClient(server.copy(sources = setOf(DeviceSource.Jav321), remote = true))
        runBlocking(Dispatchers.IO) {
            val code = "T28-557"
            assertTrue(client.search(code, code).first().local)
            val hits = client.search(code)
            for (local in listOf(true, false)) {
                val match = client.details(hits.first { it.local == local && it.number == code })
                assertEquals(local, match.movie.local)
                assertTrue(client.coverBytes(match.movie).isNotEmpty())
                if (!local) assertTrue(client.search(match.title.take(15), code).any { !it.local })
            }
        }
    }

    @Test fun liveDeviceLookup() {
        assumeTrue(args.getString("directLookup") == "yes")
        val bus = args.getString("confirmedJavBus") == "yes"
        val miss = args.getString("missAv") == "yes"
        runBlocking(Dispatchers.IO) {
            val site = if (bus) DeviceSource.JavBus else if (miss) DeviceSource.MissAv else DeviceSource.Jav321
            val client = MetaTubeClient(MetaTubeConnection(Uri.parse("device://metadata"), null, setOf(site)))
            val code = args.getString("sampleCode") ?: "SSNI-776"
            assertEquals(LookupStatus.Available, checkDeviceSource(site))
            val hits = client.search(code, if (miss) null else code)
            Log.i("DeviceLookup", "sources=" + hits.map { it.provider })
            val source = site.label
            assertTrue(hits.all { it.provider == source })
            val hit = hits.firstOrNull { it.provider == source } ?: run {
                // A successful primary lookup can mask an unavailable optional site.
                // Probe the same public detail page to expose its actual failure.
                if (miss) client.details(MetaTubeCandidate(source, code.lowercase(), code, code))
                error("No candidate from $source")
            }
            val match = client.details(hit)
            assertEquals(code, match.number)
            val saved = checkNotNull(MetaTubeMatch.from(match.json()))
            assertEquals(match, saved)
            val bytes = client.coverBytes(saved.movie)
            val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
            Log.i("DeviceLookup", "titleChars=${match.title.length} cast=${match.cast.size} genres=${match.genres.size} " +
                "date=${match.release} runtime=${match.duration} cover=${size.outWidth}x${size.outHeight}")
            assertTrue(size.outWidth > 0 && size.outHeight > 0)
            args.getString("titleLength")?.toInt()?.let { length ->
                assertTrue(client.search(match.title.take(length)).any { it.id == match.movie.id && it.provider == "JavBus" })
            }
        }
    }
}
