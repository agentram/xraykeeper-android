package io.github.agentram.xraykeeper.tunnel

import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

internal const val RELEASES_API = "https://api.github.com/repos/agentram/xraykeeper-android/releases/latest"
private const val RELEASES_PAGE = "https://github.com/agentram/xraykeeper-android/releases"

internal const val APK_GENERAL = "xraykeeper-tunnel-android.apk"
internal const val APK_ARM64 = "xraykeeper-tunnel-android-arm64-v8a.apk"
internal const val APK_X86_64 = "xraykeeper-tunnel-android-x86_64.apk"

/** A version of three numbers, as every release has. */
internal data class Version(val major: Int, val minor: Int, val patch: Int) : Comparable<Version> {
    override fun compareTo(other: Version) = compareValuesBy(this, other, Version::major, Version::minor, Version::patch)
    override fun toString() = "$major.$minor.$patch"

    companion object {
        private val form = Regex("([0-9]{1,6})\\.([0-9]{1,6})\\.([0-9]{1,6})")
        fun of(text: String): Version? = form.matchEntire(text)?.destructured
            ?.let { (major, minor, patch) -> Version(major.toInt(), minor.toInt(), patch.toInt()) }
    }
}

/** The addresses are built here and never taken from an answer. [files] are the APKs that the release really has. */
internal data class Release(val version: Version, val summary: String, val files: Set<String>) {
    val page get() = "$RELEASES_PAGE/tag/$version"

    /** The file of the kind that is installed. The general one also installs over a smaller one of an older release. */
    fun file(installedCode: Long): String? {
        // The version codes of the smaller APKs follow the one of the release, a multiple of 10.
        val same = when (installedCode % 10) {
            1L -> APK_ARM64
            2L -> APK_X86_64
            else -> APK_GENERAL
        }
        return listOf(same, APK_GENERAL).firstOrNull { it in files }?.let { "$RELEASES_PAGE/download/$version/$it" }
    }

    fun encode(): String = JSONObject().put("version", version.toString()).put("summary", summary)
        .put("files", JSONArray(files.toList())).toString()

    companion object {
        fun decode(text: String): Release? = runCatching {
            val saved = JSONObject(text)
            val files = saved.getJSONArray("files")
            Release(Version.of(saved.getString("version"))!!, saved.getString("summary"),
                (0 until files.length()).mapTo(mutableSetOf(), files::getString))
        }.getOrNull()
    }
}

/** Reads the answer of GitHub; null for anything but a published release. */
internal fun parseRelease(answer: String): Release? = runCatching {
    val json = JSONObject(answer)
    if (json.getBoolean("draft") || json.getBoolean("prerelease")) return null
    val version = Version.of(json.getString("tag_name")) ?: return null
    val assets = json.getJSONArray("assets")
    val files = (0 until assets.length()).map(assets::getJSONObject)
        .filter { it.getString("state") == "uploaded" }.map { it.getString("name") }
    Release(version, releaseSummary(json.opt("body") as? String ?: ""),
        files.intersect(setOf(APK_GENERAL, APK_ARM64, APK_X86_64)))
}.getOrNull()

private const val SUMMARY_LENGTH = 300

/** The first paragraph of the release text says what is new; a list or a heading is left to the page of the release. */
internal fun releaseSummary(body: String): String {
    val text = body.trim().lineSequence().takeWhile { it.isNotBlank() }.joinToString(" ") { it.trim() }
    if (text.isEmpty() || text[0] in "#-*>|<`" && !text.startsWith("**")) return ""
    val plain = text.replace(Regex("\\[([^]]*)]\\([^)]*\\)"), "$1").replace("**", "").replace("`", "")
        .filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }
    return if (plain.length <= SUMMARY_LENGTH) plain else plain.take(SUMMARY_LENGTH - 1).substringBeforeLast(' ') + "…"
}

/**
 * Looks for a new version at most once a day while the app is open. A failure has no message: the app works without the answer.
 * [address] is null in a build that no release can update.
 */
internal class Releases(
    private val settings: SharedPreferences,
    private val installed: Version?,
    private val address: HttpUrl?,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val mutableEnabled = MutableStateFlow(settings.getBoolean(ENABLED, true))
    val enabled = mutableEnabled.asStateFlow()
    private val mutableNewer = MutableStateFlow(settings.getString(FOUND, null)?.let(Release::decode)?.takeIf(::isNewer))
    /** The latest release when it is newer than this app. */
    val newer = mutableNewer.asStateFlow()
    private val mutableClosed = MutableStateFlow(settings.getString(CLOSED, null)?.let(Version::of))
    /** The version whose note was closed; the note of a later one appears again. */
    val closed = mutableClosed.asStateFlow()

    fun enable(on: Boolean) {
        settings.edit { putBoolean(ENABLED, on) }
        mutableEnabled.value = on
    }

    fun close(release: Release) {
        settings.edit { putString(CLOSED, release.version.toString()) }
        mutableClosed.value = release.version
    }

    /** Runs while the app is on screen. [connect] waits for the right moment and gives the way to the internet. */
    suspend fun follow(connect: suspend () -> OkHttpClient) = enabled.collectLatest { on ->
        if (!on || address == null || installed == null || !due()) return@collectLatest
        try {
            val http = connect()
            // Saved before the request: without an answer the next try is also tomorrow.
            settings.edit(commit = true) { putLong(ASKED, now()) }
            askRelease(http, address)?.let(::keep)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Offline, or GitHub is blocked.
        }
    }

    private fun keep(release: Release) {
        settings.edit { putString(FOUND, release.encode()) }
        mutableNewer.value = release.takeIf(::isNewer)
    }

    private fun isNewer(release: Release) = installed != null && release.version > installed

    /** A clock that was set back must not stop the checks for longer than a day. */
    private fun due() = now() - settings.getLong(ASKED, Long.MIN_VALUE / 2) !in -DAY until DAY

    companion object {
        const val DAY = 24 * 60 * 60 * 1000L
        const val ENABLED = "releases_check"
        const val ASKED = "releases_asked_at"
        const val FOUND = "releases_found"
        const val CLOSED = "releases_closed"
    }
}

/** Connecting takes up to 25 seconds, and most people open the app to connect. */
private const val CONNECT_WAIT_MS = 30_000L

/** Lets a VPN that people turn on first carry the request; without one, or after the wait, the request goes directly. */
internal suspend fun awaitRoute(tunnel: Flow<TunnelState>, wait: Long = CONNECT_WAIT_MS) {
    withTimeoutOrNull(wait) { tunnel.first { it.phase == Phase.Connected } }
    tunnel.first { it.phase == Phase.Connected || it.profileId == null }
}

private const val ANSWER_LIMIT = 256L * 1024

/** One request without anything about the phone, the app version or the person. */
internal suspend fun askRelease(transport: OkHttpClient, address: HttpUrl): Release? {
    val http = transport.newBuilder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .proxy(Proxy.NO_PROXY).cache(null).connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .callTimeout(15, TimeUnit.SECONDS).build()
    val request = Request.Builder().url(address)
        .header("User-Agent", "XrayKeeper-Tunnel").header("Accept", "application/vnd.github+json").build()
    return suspendCancellableCoroutine { result ->
        val call = http.newCall(request)
        result.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = result.resume(null)

            override fun onResponse(call: Call, response: Response) = result.resume(
                try { response.use(::readAnswer)?.let(::parseRelease) } catch (_: IOException) { null })
        })
    }
}

private fun readAnswer(response: Response): String? {
    if (response.code != 200) return null
    val source = response.body.source()
    return if (source.request(ANSWER_LIMIT + 1)) null else source.readUtf8()
}

/** The app that installed this one, when that was a store or an updater and not a person with a file. */
internal fun PackageManager.updater(own: String): String? {
    val name = runCatching {
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= 30) getInstallSourceInfo(own).installingPackageName else getInstallerPackageName(own)
    }.getOrNull()?.takeUnless(::installsFiles) ?: return null
    return runCatching { getApplicationLabel(getApplicationInfo(name, 0)).toString() }.getOrDefault(name)
}

/** The installer of Android, which each maker names in its own way, and the installation from a computer. */
internal fun installsFiles(name: String) = name.contains("packageinstaller") || name == "com.android.shell"
