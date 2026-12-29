package com.example.tomato

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

// A plain Application: the app's own (queue, TTS) isn't needed and would keep running after the test.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TomatoEngineInstallerTest {
    private lateinit var context: Context
    private lateinit var installer: TomatoEngineInstaller

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "tomato_engine").deleteRecursively()
        installer = TomatoEngineInstaller(context)
    }

    private fun engineFile(tag: String): InstalledEngine {
        val dir = File(context.filesDir, "tomato_engine/engines/$tag/x86_64").apply { mkdirs() }
        val library = File(dir, "libfanqie_novel_downloader_tauri.so").apply { writeText(tag) }
        return InstalledEngine(tag, "x86_64", library.absolutePath, "sha-$tag", 1L)
    }

    @Test
    fun aFailedUpdateGoesBackToTheEngineThatWorked() {
        val old = engineFile("unsigned-v2026.10.25-1124-r760")
        installer.makeCurrent(old)
        val candidate = engineFile("unsigned-v2026.10.29-1422-r774")

        // While the new engine is tried, the old one stays on the phone.
        installer.makeCurrent(candidate, deletePrevious = false)
        assertEquals(candidate.tag, installer.installed()!!.tag)
        assertTrue(File(old.path).isFile)

        // It didn't start: back to the old engine, the new one is removed.
        installer.makeCurrent(old, deletePrevious = false)
        installer.discard(candidate)
        assertEquals(old.tag, installer.installed()!!.tag)
        assertTrue(File(old.path).isFile)
        assertFalse(File(candidate.path).exists())
    }

    @Test
    fun aSuccessfulUpdateRemovesTheOldEngine() {
        val old = engineFile("unsigned-v2026.10.25-1124-r760")
        installer.makeCurrent(old)
        val candidate = engineFile("unsigned-v2026.10.29-1422-r774")
        installer.makeCurrent(candidate, deletePrevious = false)
        installer.discard(old)
        assertEquals(candidate.tag, installer.installed()!!.tag)
        assertFalse(File(old.path).exists())
        // The engine in use is never discarded.
        installer.discard(candidate)
        assertTrue(File(candidate.path).isFile)
    }

    @Test
    fun anEngineWhoseFileIsGoneIsNotInstalled() {
        val engine = engineFile("unsigned-v2026.10.29-1422-r774")
        installer.makeCurrent(engine)
        File(engine.path).delete()
        assertNull(installer.installed())
    }

    @Test
    fun latestReleaseUsesWebRedirectAndSha256SumsWithoutTouchingRateLimitedApi() = runBlocking {
        val tag = "unsigned-v2026.12.28-1303-r984"
        val arm64Sha = "7f32bb15924c437edce6d7f3cc7ca3fea98d629d617324c2671d556f9b8b5d13"
        val v7Sha = "623e86ea4ffde897e5618a644c3d531060dd814efc9d78ddd244a1c4845537c1"
        val sums = """
            bd73980c5fbe0c92e9c559837742b45b44bb169529922660fdc7c631641003f0  dist/android/ABIS.txt
            $arm64Sha  dist/android/FanqieNovelDownloader-2026.12.28-1303-android-arm64-v8a.apk
            $v7Sha  dist/android/FanqieNovelDownloader-2026.12.28-1303-android-armeabi-v7a.apk
        """.trimIndent()

        var apiCalled = false
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                when {
                    url.endsWith("/releases/latest") && url.contains("api.github.com") -> {
                        apiCalled = true
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(403)
                            .message("Forbidden")
                            .header("X-RateLimit-Remaining", "0")
                            .body("""{"message":"API rate limit exceeded"}""".toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    url.endsWith("/releases/latest") -> {
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(302)
                            .message("Found")
                            .header("Location", "https://github.com/POf-L/Fanqie-novel-Downloader/releases/tag/$tag")
                            .body("".toResponseBody("text/plain".toMediaType()))
                            .build()
                    }
                    url.endsWith("/releases/download/$tag/SHA256SUMS-android.txt") -> {
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(sums.toResponseBody("text/plain".toMediaType()))
                            .build()
                    }
                    else -> error("Unexpected URL: $url")
                }
            }
            .build()

        val webInstaller = TomatoEngineInstaller(context, client)
        val release = webInstaller.latestRelease()

        assertFalse("Should not call api.github.com when web redirect + SHA256SUMS succeeds", apiCalled)
        assertEquals(tag, release.tag)
        assertEquals(arm64Sha, release.assets["arm64-v8a"]?.sha256)
        assertEquals(
            "https://github.com/POf-L/Fanqie-novel-Downloader/releases/download/$tag/FanqieNovelDownloader-2026.12.28-1303-android-arm64-v8a.apk",
            release.assets["arm64-v8a"]?.url
        )
        assertEquals(v7Sha, release.assets["armeabi-v7a"]?.sha256)
    }

    @Test
    fun latestReleaseFallsBackToApiAndExplainsRateLimit403() = runBlocking {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                if (url.contains("api.github.com")) {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(403)
                        .message("Forbidden")
                        .header("X-RateLimit-Remaining", "0")
                        .body("""{"message":"API rate limit exceeded"}""".toResponseBody("application/json".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()
                }
            }
            .build()

        val fallbackInstaller = TomatoEngineInstaller(context, client)
        val error = runCatching { fallbackInstaller.latestRelease() }.exceptionOrNull()
        assertTrue(error is EngineInstallException)
        assertTrue(error!!.message!!.contains("rate limit", ignoreCase = true))
    }

    @Test
    fun tagParsingAndNewerComparisonHandleR984() {
        assertEquals(
            "unsigned-v2026.12.28-1303-r984",
            TomatoEngineInstaller.tagFromReleaseUrl("https://github.com/POf-L/Fanqie-novel-Downloader/releases/tag/unsigned-v2026.12.28-1303-r984")
        )
        assertTrue(
            TomatoEngineInstaller.isNewerTag(
                "unsigned-v2026.12.28-1303-r984",
                "unsigned-v2026.10.29-1422-r774"
            )
        )
        assertFalse(
            TomatoEngineInstaller.isNewerTag(
                "unsigned-v2026.12.28-1303-r984",
                "unsigned-v2026.12.28-1303-r984"
            )
        )
    }
}
