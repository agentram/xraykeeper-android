package io.github.agentram.xraykeeper.tunnel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleasesTest {
    private val all = setOf(APK_GENERAL, APK_ARM64, APK_X86_64)
    private val files = "https://github.com/agentram/xraykeeper-android/releases/download/0.10.0"

    private fun answer(tag: String = "0.10.0", assets: Set<String> = all, change: JSONObject.() -> Unit = {}) = JSONObject()
        .put("tag_name", tag).put("draft", false).put("prerelease", false)
        .put("body", "Faster and **safer**.\n\n## Install\n\n1. Open the file.")
        .put("html_url", "https://example.test/other")
        .put("assets", JSONArray((assets + "SHA256SUMS.txt").map {
            JSONObject().put("name", it).put("state", "uploaded").put("browser_download_url", "https://example.test/$it")
        })).apply(change).toString()

    @Test
    fun versionsAreComparedAsNumbers() {
        val order = listOf("0.8.0", "0.8.9", "0.8.10", "0.10.0", "1.0.0", "10.0.0").map { Version.of(it)!! }
        assertEquals(order, order.shuffled().sorted())
        listOf("", "1.0", "v1.0.0", "1.0.0-rc1", "1.0.0.0", "1.0.99999999999", "../1.0.0", "1.0.0\n").forEach { assertNull(it, Version.of(it)) }
    }

    @Test
    fun onlyAPublishedReleaseIsRead() {
        val release = parseRelease(answer())!!
        assertEquals(Release(Version(0, 10, 0), "Faster and safer.", all), release)
        assertEquals("the addresses do not come from the answer",
            "https://github.com/agentram/xraykeeper-android/releases/tag/0.10.0", release.page)
        assertEquals(release, Release.decode(release.encode()))
        assertNotNull("no text", parseRelease(answer { put("body", JSONObject.NULL) }))
        val deep = "[".repeat(100_000)
        listOf(answer { put("draft", true) }, answer { put("prerelease", true) }, answer(tag = "0.10.0-rc1"),
            answer { remove("assets") }, answer { remove("draft") }, "[]", "{}", "", "<html>", deep, "{\"assets\":$deep")
            .forEach { assertNull(it.take(80), parseRelease(it)) }
    }

    @Test
    fun theFirstParagraphSaysWhatIsNew() {
        assertEquals("", releaseSummary("## New\n\nText"))
        assertEquals("", releaseSummary("- one\n- two"))
        assertEquals("Bold start, two lines.", releaseSummary("\n**Bold** start,\r\ntwo lines.\n\nMore"))
        assertEquals("See the guide.", releaseSummary("See [the guide](https://example.test/a).\u202E"))
        val long = releaseSummary("word ".repeat(200))
        assertTrue(long, long.length <= 300 && long.endsWith("word…"))
    }

    @Test
    fun theFileIsOfTheInstalledKind() {
        val release = parseRelease(answer())!!
        assertEquals("$files/$APK_GENERAL", release.file(20))
        assertEquals("$files/$APK_ARM64", release.file(21))
        assertEquals("$files/$APK_X86_64", release.file(22))
        assertEquals("the general one replaces an older smaller one", "$files/$APK_GENERAL",
            parseRelease(answer(assets = setOf(APK_GENERAL)))!!.file(21))
        assertNull(parseRelease(answer(assets = setOf(APK_ARM64)))!!.file(20))
        assertNull("still uploading", parseRelease(answer {
            put("assets", JSONArray().put(JSONObject().put("name", APK_GENERAL).put("state", "starter")))
        })!!.file(20))
    }

    @Test
    fun aStoreOrAnUpdaterIsNotAPersonWithAFile() {
        listOf("com.android.packageinstaller", "com.google.android.packageinstaller", "com.miui.packageinstaller", "com.android.shell")
            .forEach { assertTrue(it, installsFiles(it)) }
        listOf("com.example.store", "com.android.vending").forEach { assertFalse(it, installsFiles(it)) }
    }

    @Test
    fun theRequestSaysNothingAboutThePhone() = server { server, url ->
        server.enqueue(MockResponse().setHeader("Set-Cookie", "id=1").setBody(answer()))
        server.enqueue(MockResponse().setBody(answer()))
        repeat(2) {
            assertEquals(Version(0, 10, 0), askRelease(OkHttpClient(), url)?.version)
            val request = server.takeRequest()
            assertEquals("GET /latest HTTP/1.1", request.requestLine)
            assertEquals(setOf("Host", "Connection", "Accept-Encoding", "User-Agent", "Accept"), request.headers.names())
            assertEquals("XrayKeeper-Tunnel", request.getHeader("User-Agent"))
        }
    }

    @Test
    fun aUselessAnswerIsSilence() = server { server, url ->
        val large = answer { put("body", "a".repeat(300 * 1024)) }
        val answers = listOf(
            MockResponse().setResponseCode(302).setHeader("Location", "/other"), MockResponse().setResponseCode(301).setHeader("Location", "/other"),
            MockResponse().setResponseCode(403), MockResponse().setResponseCode(404), MockResponse().setResponseCode(204),
            MockResponse().setBody("not json"), MockResponse().setBody(large), MockResponse().setChunkedBody(large, 4096),
            MockResponse().setBody(answer()).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
        for (it in answers) {
            server.enqueue(it)
            assertNull(it.status, askRelease(OkHttpClient(), url))
        }
        assertEquals("nothing is followed or asked again", answers.size, server.requestCount)
        server.shutdown()
        assertNull("offline", askRelease(OkHttpClient(), url))
    }

    @Test
    fun oneRequestADayAndNoneWhenTurnedOff() = server { server, url ->
        val day = Releases.DAY
        var now = 100 * day
        val settings = FakeSettings()
        suspend fun open(times: Int, why: String) {
            Releases(settings, Version(0, 8, 0), url) { now }.openFor300ms()
            assertEquals(why, times, server.requestCount)
        }
        server.enqueue(MockResponse().setResponseCode(500))
        open(1, "the first time")
        open(1, "a failure is not repeated on the same day")
        now += day - 1
        open(1, "before a day has passed")
        now += 1
        server.enqueue(MockResponse().setBody(answer()))
        open(2, "a day later")
        now -= day / 2
        open(2, "the clock was set back a little")
        now -= 90 * day
        server.enqueue(MockResponse().setBody(answer()))
        open(3, "the clock was set back a lot")
        now += 10 * day
        settings.values["releases_check"] = false
        open(3, "turned off")
    }

    @Test
    fun aClosedNoteStaysClosedForThatVersion() = server { server, url ->
        var now = 100 * Releases.DAY
        val settings = FakeSettings()
        fun start(installed: Version = Version(0, 8, 0)) = Releases(settings, installed, url) { now }
        server.enqueue(MockResponse().setBody(answer()))
        val first = start().apply { openFor300ms() }
        first.close(first.newer.value!!)
        val second = start()
        assertEquals("the version is remembered", Version(0, 10, 0), second.newer.value?.version)
        assertEquals("and closed", second.newer.value?.version, second.closed.value)
        now += Releases.DAY
        server.enqueue(MockResponse().setBody(answer(tag = "0.10.1")))
        second.openFor300ms()
        assertEquals(Version(0, 10, 1), second.newer.value?.version)
        assertTrue(second.closed.value != second.newer.value?.version)
        assertNull("after the update", start(Version(0, 10, 1)).newer.value)
        now += Releases.DAY
        server.enqueue(MockResponse().setBody(answer(tag = "0.7.0")))
        second.openFor300ms()
        assertNull("the release was withdrawn", second.newer.value)
    }

    @Test
    fun turningItOffEndsTheWait() = runBlocking {
        val releases = Releases(FakeSettings(), Version(0, 8, 0), HttpUrl.Builder().scheme("https").host("example.test").build())
        val started = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        val app = launch {
            releases.follow {
                started.complete(Unit)
                try { awaitCancellation() } finally { ended.complete(Unit) }
            }
        }
        withTimeout(5_000) { started.await() }
        releases.enable(false)
        withTimeout(5_000) { ended.await() }
        app.cancel()
    }

    @Test
    fun aVpnThatIsBeingTurnedOnCarriesTheRequest() = runBlocking {
        val state = MutableStateFlow(TunnelState())
        fun CoroutineScope.wait(limit: Long) = launch(start = CoroutineStart.UNDISPATCHED) { awaitRoute(state, limit) }
        val patient = wait(60_000)
        state.value = TunnelState(Phase.Connecting, "one")
        yield()
        assertTrue("not before the VPN works", patient.isActive)
        state.value = TunnelState(Phase.Connected, "one")
        withTimeout(5_000) { patient.join() }
        withTimeout(5_000) { awaitRoute(state) }
        state.value = TunnelState(Phase.Unverified, "one")
        val stuck = wait(1)
        delay(100)
        assertTrue("a VPN that opens no sites is not left aside", stuck.isActive)
        state.value = TunnelState()
        withTimeout(5_000) { stuck.join() }
    }

    private suspend fun Releases.openFor300ms() { withTimeoutOrNull(300) { follow { OkHttpClient() } } }

    private fun server(block: suspend (MockWebServer, HttpUrl) -> Unit) = MockWebServer().use { server ->
        server.start()
        runBlocking { block(server, server.url("/latest")) }
    }
}
