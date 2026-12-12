package com.example

import com.example.data.local.AccountRepository
import com.example.data.model.AccountModel
import com.example.data.model.AccountType
import com.example.data.model.GcPreset
import com.example.data.model.JvmRuntime
import com.example.data.model.LauncherSettings
import com.example.data.model.RendererBackend
import com.example.data.model.VersionCategory
import com.example.data.model.VersionDetail
import com.example.data.model.VersionManifestResponse
import com.example.engine.JavaRuntimeManager
import com.example.engine.LaunchArgumentBuilder
import com.example.engine.PojavRuntimeFetcher
import com.example.ui.game.GlfwKeys
import com.example.ui.game.TouchActionType
import com.example.ui.game.TouchButtonModel
import com.squareup.moshi.Moshi
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LauncherCoreUnitTest {

    @Test
    fun `java runtime selection matches version eras`() {
        assertEquals(JvmRuntime.JAVA_8, JavaRuntimeManager.selectRuntimeForVersion("b1.7.3", "old_beta", null))
        assertEquals(JvmRuntime.JAVA_8, JavaRuntimeManager.selectRuntimeForVersion("a1.2.6", "old_alpha", null))
        assertEquals(JvmRuntime.JAVA_8, JavaRuntimeManager.selectRuntimeForVersion("1.16.5", "release", null))
        assertEquals(JvmRuntime.JAVA_8, JavaRuntimeManager.selectRuntimeForVersion("1.12.2", "release", 8))
        assertEquals(JvmRuntime.JAVA_17, JavaRuntimeManager.selectRuntimeForVersion("1.17.1", "release", null))
        assertEquals(JvmRuntime.JAVA_17, JavaRuntimeManager.selectRuntimeForVersion("1.20.4", "release", 17))
        assertEquals(JvmRuntime.JAVA_21, JavaRuntimeManager.selectRuntimeForVersion("1.20.5", "release", null))
        assertEquals(JvmRuntime.JAVA_21, JavaRuntimeManager.selectRuntimeForVersion("1.21.4", "release", 21))
        assertEquals(JvmRuntime.JAVA_21, JavaRuntimeManager.selectRuntimeForVersion("25w09b", "snapshot", null))
    }

    @Test
    fun `launch argument builder enforces ram bounds and gc presets`() {
        val g1Settings = LauncherSettings(
            allocatedRamMb = 1024,
            gcPreset = GcPreset.LOW_RAM_G1GC,
            renderer = RendererBackend.GL4ES,
            killLauncherOnLaunch = true,
            customJvmArgs = "",
            controlOpacity = 0.7f,
            controlScale = 1.0f
        )
        val g1Args = LaunchArgumentBuilder.buildJvmFlags(g1Settings, JvmRuntime.JAVA_21)
        assertTrue(g1Args.contains("-Xmx1024M"))
        assertTrue(g1Args.contains("-Xms512M"))
        assertTrue(g1Args.contains("-XX:+UseG1GC"))
        assertTrue(g1Args.contains("-XX:MaxGCPauseMillis=50"))
        assertTrue(g1Args.contains("-Dorg.lwjgl.opengl.libname=libgl4es_114.so"))

        // Shenandoah must cleanly fall back to G1GC on Java 8
        val shenandoahJ8 = g1Settings.copy(gcPreset = GcPreset.SHENANDOAH_LOW_LATENCY)
        val j8Args = LaunchArgumentBuilder.buildJvmFlags(shenandoahJ8, JvmRuntime.JAVA_8)
        assertTrue(j8Args.contains("-XX:+UseG1GC"))
        assertFalse(j8Args.contains("-XX:+UseShenandoahGC"))

        val env = LaunchArgumentBuilder.buildEnvironmentVariables(
            settings = g1Settings,
            runtimeDirPath = "/data/user/0/app/files/runtimes/jre-21",
            nativesDirPath = "/data/user/0/app/files/natives/arm64-v8a"
        )
        assertTrue(env.getValue("LD_LIBRARY_PATH").startsWith("/data/user/0/app/files/natives/arm64-v8a:"))
    }

    @Test
    fun `launch argument builder resolves modern and legacy game arguments`() {
        val account = AccountModel(
            id = "msa_1234",
            username = "Steve",
            uuid = "1234-uuid",
            accountType = AccountType.MICROSOFT,
            accessToken = "tok-99",
            tokenExpiresAtMs = Long.MAX_VALUE
        )
        val gameDir = File("/tmp/mc/1.21.4")
        val assetsDir = File("/tmp/mc/assets")

        val modern = VersionDetail(
            id = "1.21.4",
            type = "release",
            mainClass = "net.minecraft.client.main.Main",
            assets = "19"
        )
        val modernArgs = LaunchArgumentBuilder.buildGameArguments(gameDir, assetsDir, modern, account)
        assertTrue(modernArgs.contains("--username"))
        assertTrue(modernArgs.contains("Steve"))
        assertTrue(modernArgs.contains("msa"))

        val legacy = VersionDetail(
            id = "1.8.9",
            type = "release",
            mainClass = "net.minecraft.client.main.Main",
            assets = "1.8",
            minecraftArguments = "--username \${auth_player_name} --version \${version_name} --assetIndex \${assets_index_name}"
        )
        val legacyArgs = LaunchArgumentBuilder.buildGameArguments(gameDir, assetsDir, legacy, account)
        assertEquals(listOf("--username", "Steve", "--version", "1.8.9", "--assetIndex", "1.8"), legacyArgs)
    }

    @Test
    fun `mojang version manifest v2 parses all four categories`() {
        val sampleJson = """
            {
              "latest": { "release": "1.21.4", "snapshot": "25w09b" },
              "versions": [
                { "id": "1.21.4", "type": "release", "url": "https://example.com/1.21.4.json", "time": "2024-12-03T00:00:00+00:00", "releaseTime": "2024-12-03T00:00:00+00:00" },
                { "id": "25w09b", "type": "snapshot", "url": "https://example.com/25w09b.json", "time": "2025-02-26T00:00:00+00:00", "releaseTime": "2025-02-26T00:00:00+00:00" },
                { "id": "b1.7.3", "type": "old_beta", "url": "https://example.com/b1.7.3.json", "time": "2011-07-08T00:00:00+00:00", "releaseTime": "2011-07-08T00:00:00+00:00" },
                { "id": "a1.2.6", "type": "old_alpha", "url": "https://example.com/a1.2.6.json", "time": "2010-12-03T00:00:00+00:00", "releaseTime": "2010-12-03T00:00:00+00:00" }
              ]
            }
        """.trimIndent()

        val moshi = Moshi.Builder().build()
        val parsed = requireNotNull(moshi.adapter(VersionManifestResponse::class.java).fromJson(sampleJson))
        assertEquals("1.21.4", parsed.latest.release)
        assertEquals(4, parsed.versions.size)
        assertEquals(VersionCategory.RELEASE, parsed.versions[0].category)
        assertEquals(VersionCategory.SNAPSHOT, parsed.versions[1].category)
        assertEquals(VersionCategory.OLD_BETA, parsed.versions[2].category)
        assertEquals(VersionCategory.OLD_ALPHA, parsed.versions[3].category)
    }

    @Test
    fun `touch overlay default layout maps all essential glfw controls`() {
        val layout = TouchButtonModel.defaultLayout()
        val byId = layout.associateBy { it.id }

        assertEquals(GlfwKeys.GLFW_KEY_W, byId.getValue("key_w").glfwCode)
        assertEquals(GlfwKeys.GLFW_KEY_A, byId.getValue("key_a").glfwCode)
        assertEquals(GlfwKeys.GLFW_KEY_S, byId.getValue("key_s").glfwCode)
        assertEquals(GlfwKeys.GLFW_KEY_D, byId.getValue("key_d").glfwCode)
        assertEquals(GlfwKeys.GLFW_KEY_SPACE, byId.getValue("key_jump").glfwCode)
        assertEquals(GlfwKeys.GLFW_KEY_E, byId.getValue("key_inv").glfwCode)
        assertEquals(GlfwKeys.GLFW_KEY_LEFT_SHIFT, byId.getValue("key_sneak").glfwCode)
        assertEquals(GlfwKeys.GLFW_KEY_Q, byId.getValue("key_drop").glfwCode)
        assertEquals(GlfwKeys.GLFW_MOUSE_BUTTON_LEFT, byId.getValue("mouse_lmb").glfwCode)
        assertEquals(GlfwKeys.GLFW_MOUSE_BUTTON_RIGHT, byId.getValue("mouse_rmb").glfwCode)
        assertEquals(TouchActionType.TOGGLE_CURSOR_MODE, byId.getValue("toggle_cursor").actionType)
        assertTrue(layout.all { it.xFraction in 0f..1f && it.yFraction in 0f..1f })
    }

    @Test
    fun `offline uuid and microsoft token expiry checks behave accurately`() {
        val offline = AccountRepository.buildOfflineAccount("TestUser99")
        assertFalse(offline.isMicrosoft)
        assertEquals("0", offline.accessToken)
        assertFalse(offline.isTokenExpired(nowMs = Long.MAX_VALUE))
        assertEquals(AccountRepository.offlineUuidFor("TestUser99"), offline.uuid)

        val now = 1_700_000_000_000L
        val validMsa = AccountModel(
            id = "msa_1",
            username = "Alex",
            uuid = "uuid-alex",
            accountType = AccountType.MICROSOFT,
            accessToken = "jwt",
            refreshToken = "ref",
            tokenExpiresAtMs = now + 600_000L
        )
        assertFalse(validMsa.isTokenExpired(now))

        val expiringSoonMsa = validMsa.copy(tokenExpiresAtMs = now + 60_000L)
        assertTrue(expiringSoonMsa.isTokenExpired(now))
    }

    @Test
    fun `pojav runtime fetcher resolves all 4 abis and 32-bit fallback notice`() {
        val fetcher = PojavRuntimeFetcher(OkHttpClient())

        // All 4 Android ABIs mapped cleanly
        assertEquals("arm64", fetcher.mapAbiToOpenJdkArch("arm64-v8a"))
        assertEquals("aarch64", fetcher.mapAbiToJreLibSubArch("arm64-v8a"))
        assertEquals("arm64-v8a", fetcher.mapAbiToAndroidFolder("arm64-v8a"))
        assertFalse(fetcher.is32BitAbi("arm64-v8a"))

        assertEquals("arm32", fetcher.mapAbiToOpenJdkArch("armeabi-v7a"))
        assertEquals("arm", fetcher.mapAbiToJreLibSubArch("armeabi-v7a"))
        assertEquals("armeabi-v7a", fetcher.mapAbiToAndroidFolder("armeabi-v7a"))
        assertTrue(fetcher.is32BitAbi("armeabi-v7a"))

        assertEquals("x86_64", fetcher.mapAbiToOpenJdkArch("x86_64"))
        assertEquals("amd64", fetcher.mapAbiToJreLibSubArch("x86_64"))
        assertEquals("x86_64", fetcher.mapAbiToAndroidFolder("x86_64"))
        assertFalse(fetcher.is32BitAbi("x86_64"))

        assertEquals("x86", fetcher.mapAbiToOpenJdkArch("x86"))
        assertEquals("i386", fetcher.mapAbiToJreLibSubArch("x86"))
        assertEquals("x86", fetcher.mapAbiToAndroidFolder("x86"))
        assertTrue(fetcher.is32BitAbi("x86"))

        val releasesJson = """
            [
              {
                "assets": [
                  {
                    "name": "jre8-arm-20240101-release.tar.xz",
                    "browser_download_url": "https://github.com/PojavLauncherTeam/android-openjdk-build-multiarch/releases/download/jre8/jre8-arm-20240101-release.tar.xz",
                    "size": 31000000
                  },
                  {
                    "name": "jre8-x86-20240101-release.tar.xz",
                    "browser_download_url": "https://github.com/PojavLauncherTeam/android-openjdk-build-multiarch/releases/download/jre8/jre8-x86-20240101-release.tar.xz",
                    "size": 32000000
                  },
                  {
                    "name": "jre17-arm64-20240101-release.tar.xz",
                    "browser_download_url": "https://github.com/PojavLauncherTeam/android-openjdk-build-multiarch/releases/download/jre17/jre17-arm64-20240101-release.tar.xz",
                    "size": 38000000
                  },
                  {
                    "name": "jre21-x86_64-20240601-release.tar.xz",
                    "browser_download_url": "https://github.com/PojavLauncherTeam/android-openjdk-build-multiarch/releases/download/jre21/jre21-x86_64-20240601-release.tar.xz",
                    "size": 41000000
                  }
                ]
              }
            ]
        """.trimIndent()

        val jre17Arm64 = requireNotNull(fetcher.parseBestRuntimeAssetFromJson(releasesJson, JvmRuntime.JAVA_17, "arm64", "arm64-v8a"))
        assertEquals("jre17-arm64-20240101-release.tar.xz", jre17Arm64.fileName)

        val jre21X64 = requireNotNull(fetcher.parseBestRuntimeAssetFromJson(releasesJson, JvmRuntime.JAVA_21, "x86_64", "x86_64"))
        assertEquals("jre21-x86_64-20240601-release.tar.xz", jre21X64.fileName)

        val jre8Arm32 = requireNotNull(fetcher.parseBestRuntimeAssetFromJson(releasesJson, JvmRuntime.JAVA_8, "arm32", "armeabi-v7a"))
        assertEquals("jre8-arm-20240101-release.tar.xz", jre8Arm32.fileName)

        val jre8X86 = requireNotNull(fetcher.parseBestRuntimeAssetFromJson(releasesJson, JvmRuntime.JAVA_8, "x86", "x86"))
        assertEquals("jre8-x86-20240101-release.tar.xz", jre8X86.fileName)

        // 32-bit device requesting Java 21 or Java 17 cleanly falls back to Java 8 with user notice
        val j21On32Bit = fetcher.resolveFromJsonWith32BitFallback(releasesJson, JvmRuntime.JAVA_21, "armeabi-v7a")
        assertTrue(j21On32Bit.isUnsupportedOn32Bit)
        assertEquals(JvmRuntime.JAVA_8, j21On32Bit.fallbackRuntime)
        assertTrue(j21On32Bit.compatibilityNotice.orEmpty().contains("1.16.5"))

        val j17OnX86 = fetcher.resolveFromJsonWith32BitFallback(releasesJson, JvmRuntime.JAVA_17, "x86")
        assertTrue(j17OnX86.isUnsupportedOn32Bit)
        assertEquals(JvmRuntime.JAVA_8, j17OnX86.fallbackRuntime)
        assertTrue(j17OnX86.compatibilityNotice.orEmpty().contains("Java 8"))

        // 32-bit JVM heap is safely capped at 1024MB even when 2048MB is configured
        val highRamSettings = LauncherSettings(
            allocatedRamMb = 2048,
            gcPreset = GcPreset.LOW_RAM_G1GC,
            renderer = RendererBackend.GL4ES,
            killLauncherOnLaunch = true,
            customJvmArgs = "",
            controlOpacity = 0.7f,
            controlScale = 1.0f
        )
        val flags32 = LaunchArgumentBuilder.buildJvmFlags(highRamSettings, JvmRuntime.JAVA_8, is32Bit = true)
        assertTrue(flags32.contains("-Xmx1024M"))
        assertTrue(flags32.contains("-Xss512k"))

        val pojavReleaseJson = """
            {
              "assets": [
                {
                  "name": "PojavLauncher-universal.apk",
                  "browser_download_url": "https://github.com/PojavLauncherTeam/PojavLauncher/releases/download/v3/PojavLauncher-universal.apk",
                  "size": 72000000
                }
              ]
            }
        """.trimIndent()
        val nativesDesc = requireNotNull(fetcher.parsePojavReleaseAssetFromJson(pojavReleaseJson, "armeabi-v7a"))
        assertEquals("PojavLauncher-universal.apk", nativesDesc.assetName)

        assertTrue(JavaRuntimeManager.REQUIRED_POJAV_NATIVES.contains("libgl4es_114.so"))
        assertTrue(JavaRuntimeManager.REQUIRED_POJAV_NATIVES.contains("liblwjgl.so"))
        assertTrue(JavaRuntimeManager.REQUIRED_POJAV_NATIVES.contains("liblwjgl_opengl.so"))
        assertTrue(JavaRuntimeManager.REQUIRED_POJAV_NATIVES.contains("libopenal.so"))
        assertTrue(JavaRuntimeManager.REQUIRED_POJAV_NATIVES.contains("libpojavexec.so"))

        // Low-end GPU compat fallback env overrides
        val compatEnv = LaunchArgumentBuilder.buildEnvironmentVariables(
            settings = LauncherSettings(
                allocatedRamMb = 768,
                gcPreset = GcPreset.SERIAL_ULTRA_LOW,
                renderer = RendererBackend.GL4ES,
                killLauncherOnLaunch = true,
                customJvmArgs = "",
                controlOpacity = 0.7f,
                controlScale = 1.0f
            ),
            runtimeDirPath = "/data/user/0/app/files/runtimes/jre-8",
            nativesDirPath = "/data/user/0/app/files/natives/armeabi-v7a",
            libGlEsOverride = "2",
            lowEndGpuCompatMode = true
        )
        assertEquals("2", compatEnv["LIBGL_ES"])
        assertEquals("0", compatEnv["LIBGL_MIPMAP"])
        assertEquals("1", compatEnv["LIBGL_NOERROR"])
    }

    @Test
    fun `asset downloader bounded worker pool verifies existing sha1 files cleanly`() = kotlinx.coroutines.test.runTest {
        val downloader = com.example.engine.AssetDownloader(OkHttpClient(), maxConcurrentDownloads = 4)
        val tempDir = java.nio.file.Files.createTempDirectory("kngolauncher_dl_test").toFile()
        try {
            val sampleFile = File(tempDir, "sample.txt")
            val content = "kngolauncher-sha1-check".toByteArray()
            sampleFile.writeBytes(content)
            val digest = java.security.MessageDigest.getInstance("SHA-1")
                .digest(content)
                .joinToString("") { "%02x".format(it) }

            assertTrue(downloader.verifySha1(sampleFile, digest))
            assertFalse(downloader.verifySha1(sampleFile, "0000000000000000000000000000000000000000"))

            val entry = com.example.engine.DownloadEntry(
                url = "https://invalid.local/sample.txt",
                destination = sampleFile,
                expectedSha1 = digest,
                expectedSize = content.size.toLong()
            )
            // Existing valid SHA-1 skips network entirely via bounded pool
            val res = downloader.downloadAll(listOf(entry), "Verifying test assets")
            assertTrue(res.isSuccess)
            assertFalse(downloader.progress.value.isDownloading)
            assertEquals(1, downloader.progress.value.completedFiles)

            // Empty batch returns immediate success
            val emptyRes = downloader.downloadAll(emptyList(), "Empty phase")
            assertTrue(emptyRes.isSuccess)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `microsoft auth manager formats uuid cleanly`() {
        val dashed = com.example.data.remote.MicrosoftAuthManager.formatDashedUuid(
            "069a79f444e94726a5befca90e38aaf5"
        )
        assertEquals("069a79f4-44e9-4726-a5be-fca90e38aaf5", dashed)
        assertEquals("short", com.example.data.remote.MicrosoftAuthManager.formatDashedUuid("short"))
    }

    @Test
    fun `error dialog manager and global crash classifier cover all structured error codes`() {
        val expectedCodes = listOf(
            "ERR-101", "ERR-102", "ERR-201", "ERR-202",
            "ERR-301", "ERR-401", "ERR-402", "ERR-999"
        )
        assertEquals(expectedCodes, ErrorCode.entries.map { it.code })

        assertEquals(
            ErrorCode.ERR_102,
            LauncherApp.classifyThrowable(LauncherModuleException(ErrorCode.ERR_102, "SHA-1 failed"))
        )
        assertEquals(
            ErrorCode.ERR_401,
            LauncherApp.classifyThrowable(UnsatisfiedLinkError("dlopen libjvm.so failed"))
        )
        assertEquals(
            ErrorCode.ERR_402,
            LauncherApp.classifyThrowable(IllegalStateException("GL4ES OpenGL ES context failure"))
        )
        assertEquals(
            ErrorCode.ERR_301,
            LauncherApp.classifyThrowable(IllegalStateException("Xbox XSTS token rejected"))
        )
        assertEquals(
            ErrorCode.ERR_201,
            LauncherApp.classifyThrowable(IllegalStateException("Pojav .tar.xz extraction failed"))
        )
        assertEquals(
            ErrorCode.ERR_202,
            LauncherApp.classifyThrowable(IllegalStateException("32-bit ABI mismatch"))
        )
        assertEquals(
            ErrorCode.ERR_101,
            LauncherApp.classifyThrowable(java.net.UnknownHostException("launchermeta.mojang.com"))
        )
        assertEquals(
            ErrorCode.ERR_999,
            LauncherApp.classifyThrowable(RuntimeException("Unexpected boom"))
        )

        val record = CrashReportRecord(
            errorCode = ErrorCode.ERR_401.code,
            title = ErrorCode.ERR_401.defaultTitle,
            message = "dlopen libjvm.so failed",
            stackTrace = "java.lang.UnsatisfiedLinkError: dlopen failed",
            processName = ":game",
            timestampMs = 1_700_000_000_000L,
            latestLogTail = "[JNI] Failed to load libjvm.so"
        )
        val json = ErrorDialogManager.serializeCrashReportJson(record)
        val parsed = ErrorDialogManager.parseCrashReportJson(json)
        assertNotNull(parsed)
        assertEquals(record, parsed)
    }

    @Test
    fun `launcher settings supports resolution scale and java override defaults`() {
        val defaults = LauncherSettings(
            allocatedRamMb = 1536,
            gcPreset = GcPreset.LOW_RAM_G1GC,
            renderer = RendererBackend.GL4ES,
            killLauncherOnLaunch = true,
            customJvmArgs = "",
            controlOpacity = 0.72f,
            controlScale = 1.0f
        )
        assertEquals(1.0f, defaults.resolutionScale, 0.001f)
        assertEquals(null, defaults.javaRuntimeOverride)

        val custom = defaults.copy(resolutionScale = 0.75f, javaRuntimeOverride = JvmRuntime.JAVA_17)
        assertEquals(0.75f, custom.resolutionScale, 0.001f)
        assertEquals(JvmRuntime.JAVA_17, custom.javaRuntimeOverride)
    }

    @Test
    fun `update checker compares tags and parses github releases safely`() {
        val checker = com.example.data.remote.UpdateChecker

        assertTrue(checker.isNewerVersion("v2.2-beta", "2.1-beta"))
        assertTrue(checker.isNewerVersion("v2.1", "2.1-beta"))
        assertTrue(checker.isNewerVersion("v2.1-rc1", "2.1-beta"))
        assertFalse(checker.isNewerVersion("v2.1-beta", "2.1-beta"))
        assertFalse(checker.isNewerVersion("v2.0", "2.1-beta"))
        assertFalse(checker.isNewerVersion("v2.1-alpha", "2.1-beta"))

        val newerReleaseJson = """
            [
              {
                "tag_name": "v2.2-beta",
                "draft": false,
                "html_url": "https://github.com/afgsggg1577-del/kngoLauncher/releases/tag/v2.2-beta"
              }
            ]
        """.trimIndent()
        val found = checker.parseUpdateFromReleasesJson(newerReleaseJson, "2.1-beta")
        assertNotNull(found)
        assertEquals("2.2-beta", found?.normalizedVersion)
        assertEquals(
            "https://github.com/afgsggg1577-del/kngoLauncher/releases/tag/v2.2-beta",
            found?.htmlUrl
        )

        val sameReleaseJson = """
            [
              {
                "tag_name": "v2.1-beta",
                "draft": false,
                "html_url": ""
              }
            ]
        """.trimIndent()
        assertEquals(null, checker.parseUpdateFromReleasesJson(sameReleaseJson, "2.1-beta"))
        assertEquals(null, checker.parseUpdateFromReleasesJson("not valid json", "2.1-beta"))
    }
}
