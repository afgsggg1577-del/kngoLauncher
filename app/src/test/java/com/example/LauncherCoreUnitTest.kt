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

        val detailAdapter = Moshi.Builder()
            .add(com.example.data.model.VersionArgItemAdapter())
            .build()
            .adapter(VersionDetail::class.java)
        val modernJson = """
            {
              "id": "1.21.4",
              "type": "release",
              "mainClass": "net.minecraft.client.main.Main",
              "assets": "19",
              "arguments": {
                "game": [
                  "--username", "${'$'}{auth_player_name}",
                  "--version", "${'$'}{version_name}",
                  "--gameDir", "${'$'}{game_directory}",
                  "--assetsDir", "${'$'}{assets_root}",
                  "--assetIndex", "${'$'}{assets_index_name}",
                  "--uuid", "${'$'}{auth_uuid}",
                  "--accessToken", "${'$'}{auth_access_token}",
                  "--userType", "${'$'}{user_type}",
                  {
                    "rules": [{ "action": "allow", "features": { "is_demo_user": true } }],
                    "value": "--demo"
                  },
                  {
                    "rules": [{ "action": "allow", "os": { "name": "linux" } }],
                    "value": ["--xuid", "${'$'}{auth_xuid}"]
                  }
                ]
              }
            }
        """.trimIndent()
        val modern = requireNotNull(detailAdapter.fromJson(modernJson))
        val modernArgs = LaunchArgumentBuilder.buildGameArguments(gameDir, assetsDir, modern, account)
        assertTrue(modernArgs.contains("--username"))
        assertTrue(modernArgs.contains("Steve"))
        assertTrue(modernArgs.contains("msa"))
        assertTrue(modernArgs.contains("--xuid"))
        assertFalse(modernArgs.contains("--demo"))

        assertEquals(
            "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json",
            com.example.data.remote.MojangRepository.VERSION_MANIFEST_URL
        )
        assertEquals(
            "net/sf/jopt-simple/jopt-simple/5.0.4/jopt-simple-5.0.4.jar",
            com.example.engine.VersionInstaller.mavenPathFromCoordinate("net.sf.jopt-simple:jopt-simple:5.0.4")
        )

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
        assertTrue(JavaRuntimeManager.REQUIRED_POJAV_NATIVES.contains("liblwjgl_stb.so"))
        assertTrue(JavaRuntimeManager.REQUIRED_POJAV_NATIVES.contains("libopenal.so"))
        assertTrue(JavaRuntimeManager.REQUIRED_POJAV_NATIVES.contains("libawt_xawt.so"))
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
            "ERR-301", "ERR-401", "ERR-402", "ERR-501", "ERR-601", "ERR-999"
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
            ErrorCode.ERR_501,
            LauncherApp.classifyThrowable(IllegalStateException("Fabric install_profile error"))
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
        assertEquals("v2.2-beta", found?.tagName)
        assertEquals("2.2beta", found?.normalizedVersion)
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

        // Strict normalization: "v2.1beta" == "2.1-beta" == "2.1_beta" -> "2.1beta"
        assertEquals("2.1beta", checker.normalizeVersion("v2.1beta"))
        assertEquals("2.1beta", checker.normalizeVersion("2.1-beta"))
        assertEquals("2.1beta", checker.normalizeVersion("v2.1_beta "))
        assertFalse(checker.isNewerVersion("v2.1beta", "2.1-beta"))
        assertFalse(checker.isNewerVersion("v2.2-beta", "2.2beta"))
        assertTrue(checker.isNewerVersion("v2.2", "2.2-beta"))

        val releaseWithBodyJson = """
            [
              {
                "tag_name": "v3.1",
                "name": "kngoLauncher v3.1",
                "body": "- Added right-side updates drawer\n- Improved GL4ES startup",
                "published_at": "2026-12-12T05:00:00Z",
                "draft": false,
                "html_url": "https://github.com/afgsggg1577-del/kngoLauncher/releases/tag/v3.1"
              }
            ]
        """.trimIndent()
        val details = requireNotNull(checker.parseLatestReleaseFromJson(releaseWithBodyJson, "3.0"))
        assertTrue(details.isUpdateAvailable)
        assertEquals("v3.1", details.tagName)
        assertEquals("kngoLauncher v3.1", details.title)
        assertEquals("2026-12-12", details.publishedDate)
        assertTrue(details.changelog.contains("Added right-side updates drawer"))
    }

    @Test
    fun `unified getRequiredJavaVersion handles modern 26x, snapshots, and legacy eras`() {
        assertEquals(21, JavaRuntimeManager.getRequiredJavaVersion("1.20.5", null))
        assertEquals(21, JavaRuntimeManager.getRequiredJavaVersion("1.21.4", null))
        assertEquals(21, JavaRuntimeManager.getRequiredJavaVersion("26.1", null))
        assertEquals(21, JavaRuntimeManager.getRequiredJavaVersion("26.1-snapshot-1", null))
        assertEquals(21, JavaRuntimeManager.getRequiredJavaVersion("25w09b", null))
        assertEquals(21, JavaRuntimeManager.getRequiredJavaVersion("24w14a", null))
        assertEquals(17, JavaRuntimeManager.getRequiredJavaVersion("1.20.4", null))
        assertEquals(17, JavaRuntimeManager.getRequiredJavaVersion("1.17", null))
        assertEquals(17, JavaRuntimeManager.getRequiredJavaVersion("23w40a", null))
        assertEquals(17, JavaRuntimeManager.getRequiredJavaVersion("1.17.1", 16))
        assertEquals(8, JavaRuntimeManager.getRequiredJavaVersion("1.16.5", null))
        assertEquals(8, JavaRuntimeManager.getRequiredJavaVersion("b1.7.3", null))
        assertEquals(8, JavaRuntimeManager.getRequiredJavaVersion("a1.2.6", null))
        assertEquals(21, JavaRuntimeManager.getRequiredJavaVersion("custom", 21))
    }

    @Test
    fun `runtime fetcher supports FCL zip fallback and skips desktop Adoptium binaries`() {
        val fetcher = PojavRuntimeFetcher(OkHttpClient())
        val fclAndDesktopJson = """
            [
              {
                "tag_name": "jre21",
                "draft": false,
                "assets": [
                  {
                    "name": "OpenJDK21U-jre_aarch64_linux_hotspot_21.tar.gz",
                    "browser_download_url": "https://example.com/desktop-linux.tar.gz",
                    "size": 45000000
                  },
                  {
                    "name": "jre21-temurin-linux-aarch64.tar.xz",
                    "browser_download_url": "https://example.com/temurin-desktop.tar.xz",
                    "size": 44000000
                  },
                  {
                    "name": "jre21-arm64.zip",
                    "browser_download_url": "https://github.com/FoldCraftLauncher/FCL-Runtime/releases/download/jre21/jre21-arm64.zip",
                    "size": 39000000
                  }
                ]
              }
            ]
        """.trimIndent()

        val resolved = fetcher.parseBestRuntimeAssetFromJson(
            fclAndDesktopJson,
            JvmRuntime.JAVA_21,
            "arm64",
            "arm64-v8a"
        )
        assertNotNull(resolved)
        assertEquals("jre21-arm64.zip", resolved?.fileName)
    }

    @Test
    fun `potato mode manager updates and restores options txt without wiping keybinds`() {
        val tempDir = java.nio.file.Files.createTempDirectory("kngolauncher_potato_test").toFile()
        try {
            val mcDir = File(tempDir, "instances/1.21.4")
            // 1. Missing directory & options.txt -> creates cleanly with all 9 ultra-low keys
            val createdFile = com.example.engine.PotatoModeManager.applyUltraLowEndOptionsTxt(mcDir)
            assertTrue(createdFile.exists())
            val createdLines = createdFile.readLines()
            assertTrue(createdLines.contains("renderDistance:2"))
            assertTrue(createdLines.contains("simulationDistance:5"))
            assertTrue(createdLines.contains("graphicsMode:0"))
            assertTrue(createdLines.contains("clouds:false"))
            assertTrue(createdLines.contains("particles:2"))
            assertTrue(createdLines.contains("entityShadows:false"))
            assertTrue(createdLines.contains("mipmapLevels:0"))
            assertTrue(createdLines.contains("enableVsync:false"))
            assertTrue(createdLines.contains("biomeBlendRadius:0"))

            // 2. Existing custom keybinds & audio settings remain intact during enable and disable
            createdFile.writeText(
                listOf(
                    "renderDistance:12",
                    "key_key.attack:key.mouse.left",
                    "soundCategory_master:0.85",
                    "fov:0.5"
                ).joinToString("\n")
            )
            com.example.engine.PotatoModeManager.applyUltraLowEndOptionsTxt(mcDir)
            val enabledMap = createdFile.readLines().associate {
                val idx = it.indexOf(':')
                it.substring(0, idx) to it.substring(idx + 1)
            }
            assertEquals("2", enabledMap["renderDistance"])
            assertEquals("key.mouse.left", enabledMap["key_key.attack"])
            assertEquals("0.85", enabledMap["soundCategory_master"])
            assertEquals("0.5", enabledMap["fov"])

            // 3. Toggle OFF restores balanced defaults without touching keybinds/audio
            com.example.engine.PotatoModeManager.restoreBalancedOptionsTxt(mcDir)
            val restoredMap = createdFile.readLines().associate {
                val idx = it.indexOf(':')
                it.substring(0, idx) to it.substring(idx + 1)
            }
            assertEquals("6", restoredMap["renderDistance"])
            assertEquals("1", restoredMap["graphicsMode"])
            assertEquals("0", restoredMap["particles"])
            assertEquals("2", restoredMap["mipmapLevels"])
            assertEquals("key.mouse.left", restoredMap["key_key.attack"])
            assertEquals("0.85", restoredMap["soundCategory_master"])
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `launch argument builder enforces ultra low end jvm flags and env when enabled`() {
        val ultraLowSettings = LauncherSettings(
            allocatedRamMb = 2048,
            gcPreset = GcPreset.LOW_RAM_G1GC,
            renderer = RendererBackend.GL4ES,
            killLauncherOnLaunch = true,
            customJvmArgs = "",
            controlOpacity = 0.72f,
            controlScale = 1.0f,
            resolutionScale = 1.0f,
            isUltraLowEndModeEnabled = true
        )
        val flags = LaunchArgumentBuilder.buildJvmFlags(ultraLowSettings, JvmRuntime.JAVA_21)
        assertTrue(flags.contains("-Xmx600M"))
        assertTrue(flags.contains("-Xms256M"))
        assertTrue(flags.contains("-XX:+UseSerialGC"))
        assertFalse(flags.contains("-Xmx2048M"))
        assertFalse(flags.contains("-XX:+UseG1GC"))

        val env = LaunchArgumentBuilder.buildEnvironmentVariables(
            settings = ultraLowSettings,
            runtimeDirPath = "/data/user/0/app/files/runtimes/jre-21"
        )
        assertEquals("0", env["LIBGL_MIPMAP"])
        assertEquals("1", env["LIBGL_NOERROR"])
        assertEquals("1", env["LIBGL_SHRINK"])
    }

    @Test
    fun `manual java installer auto-detects versions, extracts zip stream, and cleans staging`() {
        val installer = com.example.engine.ManualJavaInstaller
        assertEquals(8, installer.parseMajorFromReleaseText("""JAVA_VERSION="1.8.0_412""""))
        assertEquals(17, installer.parseMajorFromReleaseText("""JAVA_VERSION="17.0.11""""))
        assertEquals(21, installer.parseMajorFromReleaseText("""JAVA_VERSION="21.0.3""""))
        assertEquals(8, installer.parseMajorFromArchiveName("jre8-arm64-20240101-release.tar.xz"))
        assertEquals(17, installer.parseMajorFromArchiveName("jre17-x86_64-release.zip"))
        assertEquals(21, installer.parseMajorFromArchiveName("OpenJDK-21.0.2-arm64.tar.xz"))

        val tempDir = java.nio.file.Files.createTempDirectory("kngolauncher_manual_jre_test").toFile()
        try {
            // Create valid mock JRE 17 zip archive with top-level wrapper folder
            val zipBytes = java.io.ByteArrayOutputStream()
            java.util.zip.ZipOutputStream(zipBytes).use { zos ->
                fun putFile(path: String, text: String) {
                    zos.putNextEntry(java.util.zip.ZipEntry(path))
                    zos.write(text.toByteArray())
                    zos.closeEntry()
                }
                putFile("jre17-arm64/release", """JAVA_VERSION="17.0.10"""")
                putFile("jre17-arm64/bin/java", "#!/system/bin/sh\n")
                putFile("jre17-arm64/lib/server/libjvm.so", "ELF")
            }

            val installed = installer.extractAndInstallFromStream(
                filesDir = tempDir,
                inputStream = java.io.ByteArrayInputStream(zipBytes.toByteArray()),
                fileName = "custom-runtime.zip",
                totalBytes = zipBytes.size().toLong()
            )
            assertEquals(JvmRuntime.JAVA_17, installed)

            val jre17Dir = File(tempDir, "runtimes/jre-17")
            assertTrue(File(jre17Dir, "bin/java").exists())
            assertTrue(File(jre17Dir, "lib/server/libjvm.so").exists())
            assertFalse(File(tempDir, "runtimes/staging").exists())

            // Corrupt/incomplete archive missing libjvm.so throws and cleans up staging + target
            val brokenZipBytes = java.io.ByteArrayOutputStream()
            java.util.zip.ZipOutputStream(brokenZipBytes).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry("release"))
                zos.write("""JAVA_VERSION="21.0.3"""".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(java.util.zip.ZipEntry("bin/java"))
                zos.write("bin".toByteArray())
                zos.closeEntry()
            }

            var failedCleanly = false
            try {
                installer.extractAndInstallFromStream(
                    filesDir = tempDir,
                    inputStream = java.io.ByteArrayInputStream(brokenZipBytes.toByteArray()),
                    fileName = "broken-jre21.zip"
                )
            } catch (_: java.io.IOException) {
                failedCleanly = true
            }
            assertTrue(failedCleanly)
            assertFalse(File(tempDir, "runtimes/staging").exists())
            assertFalse(File(tempDir, "runtimes/jre-21").exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `hotspot jni libs bypass ART System load and library paths are exported`() {
        assertTrue(JavaRuntimeManager.HOTSPOT_JNI_LIBS.contains("libpojavexec.so"))
        assertTrue(JavaRuntimeManager.HOTSPOT_JNI_LIBS.contains("liblwjgl.so"))
        assertTrue(JavaRuntimeManager.HOTSPOT_JNI_LIBS.contains("liblwjgl_opengl.so"))
        assertFalse(JavaRuntimeManager.HOTSPOT_JNI_LIBS.contains("libgl4es_114.so"))

        val flags = LaunchArgumentBuilder.buildJvmFlags(
            settings = LauncherSettings(
                allocatedRamMb = 1024,
                gcPreset = GcPreset.LOW_RAM_G1GC,
                renderer = RendererBackend.GL4ES,
                killLauncherOnLaunch = true,
                customJvmArgs = "",
                controlOpacity = 0.72f,
                controlScale = 1.0f
            ),
            runtime = JvmRuntime.JAVA_21,
            nativesDirPath = "/data/user/0/app/files/natives/arm64-v8a"
        )
        assertTrue(flags.contains("-Djava.library.path=/data/user/0/app/files/natives/arm64-v8a"))
        assertTrue(flags.contains("-Dorg.lwjgl.librarypath=/data/user/0/app/files/natives/arm64-v8a"))
    }

    @Test
    fun `offline skin manager generates universal skin zip and safely updates options txt`() {
        val skinManager = com.example.engine.OfflineSkinManager
        assertTrue(skinManager.isValidMinecraftUsername("Steve_01"))
        assertFalse(skinManager.isValidMinecraftUsername("ab"))
        assertFalse(skinManager.isValidMinecraftUsername("bad name!"))

        val tempDir = java.nio.file.Files.createTempDirectory("kngolauncher_skin_test").toFile()
        try {
            val mcDir = File(tempDir, "instances/1.21.4").apply { mkdirs() }
            val skinFile = File(tempDir, "custom_offline_skin.png")
            skinFile.writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4))

            val zipFile = skinManager.generateSkinResourcePack(mcDir, skinFile)
            assertTrue(zipFile.exists())

            val entries = mutableSetOf<String>()
            java.util.zip.ZipInputStream(zipFile.inputStream()).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entries.add(entry.name)
                    zis.closeEntry()
                }
            }
            assertTrue(entries.contains("pack.mcmeta"))
            assertTrue(entries.contains("assets/minecraft/textures/entity/steve.png"))
            assertTrue(entries.contains("assets/minecraft/textures/entity/alex.png"))
            assertTrue(entries.contains("assets/minecraft/textures/entity/player/wide/steve.png"))
            assertTrue(entries.contains("assets/minecraft/textures/entity/player/slim/alex.png"))

            // Existing options.txt with potato pack & custom keybind
            val optionsFile = File(mcDir, "options.txt")
            optionsFile.writeText(
                listOf(
                    "renderDistance:2",
                    "key_key.attack:key.mouse.left",
                    """resourcePacks:["vanilla","file/kngo-potato-pack.zip"]"""
                ).joinToString("\n")
            )

            skinManager.syncResourcePackInOptionsTxt(mcDir, enableSkinPack = true)
            val enabledText = optionsFile.readText()
            assertTrue(enabledText.contains("""resourcePacks:["vanilla","file/kngo-potato-pack.zip","file/kngo_skin_pack.zip"]"""))
            assertTrue(enabledText.contains("key_key.attack:key.mouse.left"))

            // Reset cleanly removes kngo_skin_pack.zip while keeping vanilla & potato pack
            skinManager.removeSkinResourcePackAndOptions(mcDir)
            assertFalse(zipFile.exists())
            val resetText = optionsFile.readText()
            assertTrue(resetText.contains("""resourcePacks:["vanilla","file/kngo-potato-pack.zip"]"""))
            assertFalse(resetText.contains("kngo_skin_pack.zip"))
            assertTrue(resetText.contains("key_key.attack:key.mouse.left"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `control preset manager defines all three presets, serializes cleanly, and avoids overlaps across resolutions`() {
        val manager = com.example.ui.game.ControlPresetManager
        val survival = manager.presetButtons(com.example.ui.game.ControlPreset.SURVIVAL)
        val pvpPro = manager.presetButtons(com.example.ui.game.ControlPreset.PVP_PRO)
        val minimal = manager.presetButtons(com.example.ui.game.ControlPreset.MINIMAL)

        // 1. Survival includes WASD, Jump, Sneak, Attack, Use, Inventory, Chat, and Hotbar 1-9
        val survivalById = survival.associateBy { it.id }
        assertEquals(GlfwKeys.GLFW_KEY_T, survivalById.getValue("key_chat").glfwCode)
        for (slot in 1..9) {
            assertEquals(GlfwKeys.GLFW_KEY_1 + (slot - 1), survivalById.getValue("key_hotbar_$slot").glfwCode)
        }

        // 2. PvP Pro includes Toggle Sprint (GLFW_KEY_LEFT_CONTROL), F5, and oversized claw Attack/Use
        val pvpById = pvpPro.associateBy { it.id }
        val sprintBtn = pvpById.getValue("key_sprint")
        assertEquals(GlfwKeys.GLFW_KEY_LEFT_CONTROL, sprintBtn.glfwCode)
        assertEquals(TouchActionType.TOGGLE_KEY, sprintBtn.actionType)
        assertEquals(GlfwKeys.GLFW_KEY_F5, pvpById.getValue("key_f5").glfwCode)
        assertTrue(pvpById.getValue("mouse_lmb").relWidth > survivalById.getValue("mouse_lmb").relWidth)
        assertTrue(pvpById.getValue("mouse_rmb").relWidth > survivalById.getValue("mouse_rmb").relWidth)

        // 3. Minimal includes ONLY essential 8 controls and 0.8f scale / 0.45f opacity
        assertEquals(setOf("key_w", "key_a", "key_s", "key_d", "key_jump", "mouse_lmb", "mouse_rmb", "key_inv"), minimal.map { it.id }.toSet())
        assertEquals(0.8f, com.example.ui.game.ControlPreset.MINIMAL.defaultScale, 0.001f)
        assertEquals(0.45f, com.example.ui.game.ControlPreset.MINIMAL.defaultOpacity, 0.001f)

        // 4. Serialization round-trip preserves normalized coordinates & action types
        val json = manager.serializeButtons(pvpPro)
        val restored = manager.deserializeButtons(json)
        assertEquals(pvpPro.size, restored.size)
        assertEquals(pvpPro.map { it.id }, restored.map { it.id })
        assertEquals(pvpPro.first().xFraction, restored.first().xFraction, 0.0001f)

        // 5. Screen-independent bounds never go off-screen or overlap across 4:3, 16:9, and 20:9
        val viewports = listOf(
            Triple(1024, 768, 2.0f),
            Triple(1280, 720, 2.0f),
            Triple(2400, 1080, 3.0f)
        )
        for (preset in com.example.ui.game.ControlPreset.entries) {
            val buttons = manager.presetButtons(preset)
            for ((w, h, density) in viewports) {
                val rects = buttons.map { it.id to it.computePixelRect(w, h, density, preset.defaultScale) }
                for ((id, r) in rects) {
                    assertTrue("$preset $id left >= 0 on ${w}x${h}", r[0] >= 0f)
                    assertTrue("$preset $id top >= 0 on ${w}x${h}", r[1] >= 0f)
                    assertTrue("$preset $id right <= $w on ${w}x${h}", r[2] <= w + 0.5f)
                    assertTrue("$preset $id bottom <= $h on ${w}x${h}", r[3] <= h + 0.5f)
                }
                for (i in rects.indices) {
                    for (j in i + 1 until rects.size) {
                        val (idA, a) = rects[i]
                        val (idB, b) = rects[j]
                        val overlapX = a[0] < b[2] - 1f && a[2] > b[0] + 1f
                        val overlapY = a[1] < b[3] - 1f && a[3] > b[1] + 1f
                        assertFalse(
                            "$preset overlap between $idA and $idB on ${w}x${h}",
                            overlapX && overlapY
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `pojav component fetcher extracts native libraries, lwjgl wrapper jar, and exports v3 launch env`() {
        assertEquals("kngoLauncher-v3", com.example.engine.PojavComponentFetcher.USER_AGENT)
        assertTrue(
            com.example.engine.PojavComponentFetcher.REQUIRED_SO_LIBS.containsAll(
                listOf(
                    "libgl4es_114.so",
                    "liblwjgl.so",
                    "liblwjgl_opengl.so",
                    "liblwjgl_stb.so",
                    "libopenal.so",
                    "libawt_xawt.so"
                )
            )
        )

        val env = LaunchArgumentBuilder.buildEnvironmentVariables(
            settings = LauncherSettings(
                allocatedRamMb = 1024,
                gcPreset = GcPreset.LOW_RAM_G1GC,
                renderer = RendererBackend.GL4ES,
                killLauncherOnLaunch = true,
                customJvmArgs = "",
                controlOpacity = 0.72f,
                controlScale = 1.0f
            ),
            runtimeDirPath = "/data/user/0/app/files/runtimes/jre-21",
            nativesDirPath = "/data/user/0/app/files/natives/arm64-v8a",
            jreSubArch = "aarch64"
        )
        assertEquals("2", env["LIBGL_ES"])
        assertEquals("3", env["LIBGL_MIPMAP"])
        assertEquals("1", env["LIBGL_NORMALIZE"])
        assertEquals("libgl4es_114.so", env["ORG_LWJGL_OPENGL_LIBNAME"])
        assertTrue(env.getValue("LD_LIBRARY_PATH").contains("/data/user/0/app/files/runtimes/jre-21/lib/aarch64"))

        // Verify PojavComponentFetcher ZIP extraction for arm64-v8a .so libs and lwjgl-glfw-classes.jar -> lwjgl.jar
        val tempDir = java.nio.file.Files.createTempDirectory("kngolauncher_v3_comp_test").toFile()
        try {
            val bundleZip = File(tempDir, "pojav-bundle.zip")
            val nativesOut = File(tempDir, "natives/arm64-v8a")
            java.util.zip.ZipOutputStream(bundleZip.outputStream()).use { zos ->
                val entries = listOf(
                    "lib/arm64-v8a/libgl4es_114.so",
                    "lib/arm64-v8a/liblwjgl.so",
                    "lib/arm64-v8a/liblwjgl_opengl.so",
                    "lib/arm64-v8a/liblwjgl_stb.so",
                    "lib/arm64-v8a/libopenal.so",
                    "lib/arm64-v8a/libawt_xawt.so",
                    "assets/components/lwjgl3/lwjgl-glfw-classes.jar"
                )
                entries.forEach { path ->
                    zos.putNextEntry(java.util.zip.ZipEntry(path))
                    zos.write(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
                    zos.closeEntry()
                }
            }

            val extracted = com.example.engine.PojavComponentFetcher.extractNativeComponentsFromBundle(
                bundleArchive = bundleZip,
                targetNativesDir = nativesOut,
                primaryAbi = "arm64-v8a"
            )
            assertEquals(7, extracted.size)
            assertTrue(File(nativesOut, "libgl4es_114.so").exists())
            assertTrue(File(nativesOut, "liblwjgl_stb.so").exists())
            assertTrue(File(nativesOut, "libawt_xawt.so").exists())
            assertTrue(File(nativesOut, "lwjgl.jar").exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `v31 virtual windows env backend models, urls, headless env, and err601 classification`() {
        // 1. ExecutionBackend persistence value mapping
        assertEquals(
            com.example.data.model.ExecutionBackend.NATIVE_ANDROID,
            com.example.data.model.ExecutionBackend.fromPrefValue(null)
        )
        assertEquals(
            com.example.data.model.ExecutionBackend.VIRTUAL_WINDOWS_MOJO,
            com.example.data.model.ExecutionBackend.fromPrefValue("virtual_windows_mojo")
        )
        assertEquals(
            com.example.data.model.ExecutionBackend.VIRTUAL_WINDOWS_MOJO,
            com.example.data.model.ExecutionBackend.fromPrefValue("VIRTUAL_WINDOWS_MOJO")
        )

        // 2. RuntimeUrls ABI routing
        assertTrue(com.example.engine.RuntimeUrls.isVirtualWinSupportedAbi("arm64-v8a"))
        assertTrue(com.example.engine.RuntimeUrls.isVirtualWinSupportedAbi("x86_64"))
        assertFalse(com.example.engine.RuntimeUrls.isVirtualWinSupportedAbi("armeabi-v7a"))
        assertFalse(com.example.engine.RuntimeUrls.isVirtualWinSupportedAbi("x86"))

        val arm64Pkg = requireNotNull(com.example.engine.RuntimeUrls.resolvePackageForAbi("arm64-v8a"))
        assertTrue(arm64Pkg.requiresBox64)
        assertTrue(arm64Pkg.downloadUrl.startsWith("https://"))

        val x64Pkg = requireNotNull(com.example.engine.RuntimeUrls.resolvePackageForAbi("x86_64"))
        assertFalse(x64Pkg.requiresBox64)
        assertTrue(x64Pkg.downloadUrl.startsWith("https://"))

        // 3. Wine Z: path mapping & headless environment variables
        assertEquals(
            "Z:\\storage\\emulated\\0\\.minecraft\\versions\\1.21.4\\1.21.4.jar",
            com.example.engine.VirtualWinLauncher.toWinePath("/storage/emulated/0/.minecraft/versions/1.21.4/1.21.4.jar")
        )
        val fakeRoot = File("/tmp/virtual_win_env")
        val fakePrefix = File(fakeRoot, "prefix")
        val fakeStatus = com.example.engine.VirtualWinEnvStatus(
            isReady = true,
            abiFolder = "arm64-v8a",
            isSupportedAbi = true,
            requiresBox64 = true,
            rootDir = fakeRoot,
            wineBinary = File(fakeRoot, "bin/wine64"),
            box64Binary = File(fakeRoot, "bin/box64"),
            windowsJavaExe = File(fakeRoot, "jre/bin/javaw.exe"),
            winePrefixDir = fakePrefix,
            missingComponents = emptyList(),
            summaryLabel = "Ready"
        )
        val settings = LauncherSettings(
            allocatedRamMb = 1024,
            gcPreset = GcPreset.LOW_RAM_G1GC,
            renderer = RendererBackend.ZINK,
            killLauncherOnLaunch = true,
            customJvmArgs = "",
            controlOpacity = 0.72f,
            controlScale = 1.0f,
            executionBackend = com.example.data.model.ExecutionBackend.VIRTUAL_WINDOWS_MOJO
        )
        val winEnv = com.example.engine.VirtualWinLauncher.buildHeadlessEnvironment(
            envStatus = fakeStatus,
            settings = settings,
            nativesDir = File("/tmp/natives/arm64-v8a")
        )
        assertEquals(fakePrefix.absolutePath, winEnv["WINEPREFIX"])
        assertEquals("-all", winEnv["WINEDEBUG"])
        assertEquals("1", winEnv["BOX64_DYNAREC"])
        assertEquals("3", winEnv["LIBGL_ES"])
        assertEquals("zink", winEnv["GALLIUM_DRIVER"])

        val lowEndWinEnv = com.example.engine.VirtualWinLauncher.buildHeadlessEnvironment(
            envStatus = fakeStatus,
            settings = settings.copy(isUltraLowEndModeEnabled = true),
            nativesDir = File("/tmp/natives/arm64-v8a")
        )
        assertEquals("2", lowEndWinEnv["LIBGL_ES"])
        assertEquals("1", lowEndWinEnv["LIBGL_SHRINK"])

        // 4. Structured ERR-601 classification
        assertEquals("ERR-601", ErrorCode.ERR_601.code)
        assertEquals(
            ErrorCode.ERR_601,
            LauncherApp.classifyThrowable(IllegalStateException("Box64 wine javaw.exe failed"))
        )
    }

    @Test
    fun `fabric and forge metadata parsers resolve versions, builds, and inheritsFrom chains cleanly`() {
        // 1. Fabric Meta API parsers
        val gameJson = """
            [
              {"version":"1.21.4","stable":true},
              {"version":"25w09b","stable":false},
              {"version":"1.20.1","stable":true}
            ]
        """.trimIndent()
        val stableGames = com.example.engine.FabricInstaller.parseGameVersionsJson(gameJson, stableOnly = true)
        assertEquals(listOf("1.21.4", "1.20.1"), stableGames.map { it.version })

        val loaderJson = """
            [
              {"loader":{"version":"0.16.9","stable":true},"intermediary":{"version":"1.21.4"}},
              {"loader":{"version":"0.16.8","stable":false},"intermediary":{"version":"1.21.4"}}
            ]
        """.trimIndent()
        val loaders = com.example.engine.FabricInstaller.parseLoaderBuildsJson(loaderJson)
        assertEquals(2, loaders.size)
        assertEquals("0.16.9", loaders[0].loaderVersion)
        assertTrue(loaders[0].stable)
        assertEquals(
            "https://meta.fabricmc.net/v2/versions/loader/1.21.4/0.16.9/profile/json",
            com.example.engine.FabricInstaller.profileJsonUrl("1.21.4", "0.16.9")
        )

        // 2. Forge promotions_slim.json parser
        val promosJson = """
            {
              "homepage": "https://files.minecraftforge.net/net/minecraftforge/forge/",
              "promos": {
                "1.8.9-latest": "11.15.1.2318",
                "1.12.2-recommended": "14.23.5.2859",
                "1.20.1-recommended": "47.3.0",
                "1.20.1-latest": "47.3.11"
              }
            }
        """.trimIndent()
        val forgeBuilds = com.example.engine.ForgeInstaller.parsePromotionsSlimJson(promosJson)
        assertEquals(4, forgeBuilds.size)
        assertEquals("1.20.1", forgeBuilds[0].mcVersion)
        assertEquals("recommended", forgeBuilds[0].channel)
        assertEquals("47.3.0", forgeBuilds[0].forgeVersion)
        val urls = com.example.engine.ForgeInstaller.resolveInstallerCandidateUrls("1.20.1", "47.3.0")
        assertTrue(urls[0].contains("maven.minecraftforge.net/net/minecraftforge/forge/1.20.1-47.3.0/forge-1.20.1-47.3.0-installer.jar"))

        // 3. VersionEntry modloader badges
        val fabricEntry = com.example.data.model.VersionEntry(
            id = "fabric-loader-0.16.9-1.21.4",
            type = "release",
            url = "file:///tmp/fabric.json",
            time = "",
            releaseTime = "2025-01-01",
            modloader = "fabric"
        )
        val forgeEntry = com.example.data.model.VersionEntry(
            id = "1.20.1-forge-47.3.0",
            type = "release",
            url = "file:///tmp/forge.json",
            time = "",
            releaseTime = "2025-01-01",
            modloader = "forge"
        )
        assertEquals("FABRIC", fabricEntry.modloaderTag)
        assertEquals("FORGE", forgeEntry.modloaderTag)
    }

    @Test
    fun `inheritsFrom merges vanilla parent libraries, client jar, and jvm args with modloader profile`() {
        val tempMcDir = java.nio.file.Files.createTempDirectory("kngolauncher_inherit_test").toFile()
        try {
            val vanillaDir = File(tempMcDir, "versions/1.21.4").apply { mkdirs() }
            File(vanillaDir, "1.21.4.jar").writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04))
            File(vanillaDir, "1.21.4.json").writeText(
                """
                {
                  "id": "1.21.4",
                  "type": "release",
                  "mainClass": "net.minecraft.client.main.Main",
                  "assets": "19",
                  "javaVersion": { "majorVersion": 21 },
                  "downloads": {
                    "client": { "sha1": "abc", "size": 123, "url": "https://example.com/client.jar" }
                  },
                  "libraries": [
                    { "name": "org.ow2.asm:asm:9.6" },
                    { "name": "com.google.guava:guava:32.1.2-jre" }
                  ],
                  "arguments": {
                    "game": ["--username", "${'$'}{auth_player_name}", "--version", "${'$'}{version_name}"]
                  }
                }
                """.trimIndent()
            )

            val fabricDir = File(tempMcDir, "versions/fabric-loader-0.16.9-1.21.4").apply { mkdirs() }
            val fabricJsonText = """
                {
                  "id": "fabric-loader-0.16.9-1.21.4",
                  "inheritsFrom": "1.21.4",
                  "type": "release",
                  "mainClass": "net.fabricmc.loader.impl.launch.knot.KnotClient",
                  "libraries": [
                    { "name": "net.fabricmc:fabric-loader:0.16.9", "url": "https://maven.fabricmc.net/" },
                    { "name": "org.ow2.asm:asm:9.7.1", "url": "https://maven.fabricmc.net/" }
                  ],
                  "arguments": {
                    "jvm": ["-DFabricMcEmu=net.minecraft.client.main.Main"]
                  }
                }
            """.trimIndent()
            File(fabricDir, "fabric-loader-0.16.9-1.21.4.json").writeText(fabricJsonText)

            val moshi = Moshi.Builder()
                .add(com.example.data.model.VersionArgItemAdapter())
                .build()
            val detailAdapter = moshi.adapter(VersionDetail::class.java)
            val rawChild = requireNotNull(detailAdapter.fromJson(fabricJsonText))

            assertTrue(com.example.engine.VersionInstaller.isVersionInstalled(tempMcDir, "fabric-loader-0.16.9-1.21.4"))
            val merged = com.example.engine.VersionInstaller.resolveMergedVersionDetail(tempMcDir, rawChild)
            assertEquals("net.fabricmc.loader.impl.launch.knot.KnotClient", merged.mainClass)
            assertEquals(21, merged.javaVersion?.majorVersion)
            assertEquals("19", merged.assets)
            // Child asm 9.7.1 overrides parent asm 9.6, while parent guava is preserved
            val coords = merged.libraries.map { it.name }
            assertTrue(coords.contains("org.ow2.asm:asm:9.7.1"))
            assertFalse(coords.contains("org.ow2.asm:asm:9.6"))
            assertTrue(coords.contains("com.google.guava:guava:32.1.2-jre"))
            assertTrue(coords.contains("net.fabricmc:fabric-loader:0.16.9"))

            // Resolve client JAR walks back to vanilla 1.21.4.jar
            val clientJar = com.example.engine.VersionInstaller.resolveClientJar(tempMcDir, merged)
            assertEquals("1.21.4.jar", clientJar.name)

            val detailJvmFlags = LaunchArgumentBuilder.buildDetailJvmFlags(
                detail = merged,
                libraryDirPath = File(tempMcDir, "libraries").absolutePath
            )
            assertTrue(detailJvmFlags.contains("-DFabricMcEmu=net.minecraft.client.main.Main"))

            val profiles = com.example.data.remote.MojangRepository.scanInstalledModloaderProfiles(tempMcDir)
            assertEquals(1, profiles.size)
            assertEquals("FABRIC", profiles[0].modloaderTag)
        } finally {
            tempMcDir.deleteRecursively()
        }
    }

    @Test
    fun `mod manager lists, imports, toggles disabled suffix, counts, and deletes jars`() {
        val tempDir = java.nio.file.Files.createTempDirectory("kngolauncher_mods_test").toFile()
        try {
            val modsDir = File(tempDir, "mods")
            val validZipBytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 1, 2, 3, 4)

            val imported = com.example.ui.ModManagerDialog.importModStream(
                modsDir = modsDir,
                rawFileName = "sodium-fabric-0.5.8.jar",
                input = java.io.ByteArrayInputStream(validZipBytes)
            ).getOrThrow()
            assertTrue(imported.exists())
            assertEquals(1, com.example.ui.ModManagerDialog.countActiveMods(modsDir))

            // Reject non-JAR invalid stream cleanly with ERR-501
            val invalidRes = com.example.ui.ModManagerDialog.importModStream(
                modsDir = modsDir,
                rawFileName = "not-a-jar.jar",
                input = java.io.ByteArrayInputStream("plain text".toByteArray())
            )
            assertTrue(invalidRes.isFailure)

            // Instant toggle -> .jar.disabled
            val itemsBefore = com.example.ui.ModManagerDialog.listMods(modsDir)
            assertEquals(1, itemsBefore.size)
            assertTrue(itemsBefore[0].isEnabled)

            val disabled = com.example.ui.ModManagerDialog.toggleModEnabled(itemsBefore[0]).getOrThrow()
            assertFalse(disabled.isEnabled)
            assertEquals("sodium-fabric-0.5.8.jar.disabled", disabled.file.name)
            assertEquals(0, com.example.ui.ModManagerDialog.countActiveMods(modsDir))

            // Toggle back -> .jar
            val reenabled = com.example.ui.ModManagerDialog.toggleModEnabled(disabled).getOrThrow()
            assertTrue(reenabled.isEnabled)
            assertEquals("sodium-fabric-0.5.8.jar", reenabled.file.name)
            assertEquals(1, com.example.ui.ModManagerDialog.countActiveMods(modsDir))

            // Delete mod cleanly
            assertTrue(com.example.ui.ModManagerDialog.deleteMod(reenabled))
            assertEquals(0, com.example.ui.ModManagerDialog.listMods(modsDir).size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `modrinth browser builds loader facets, parses search pages, selects jar versions, and formats paths`() {
        // 1. Dynamic facets for Fabric, Forge, and Vanilla
        assertEquals(
            "[[\"project_type:mod\"],[\"categories:fabric\"],[\"versions:1.20.1\"]]",
            com.example.engine.ModrinthBrowser.buildSearchFacetsJson("1.20.1", "Fabric")
        )
        assertEquals(
            "[[\"project_type:mod\"],[\"categories:forge\"],[\"versions:1.20.1\"]]",
            com.example.engine.ModrinthBrowser.buildSearchFacetsJson("1.20.1", "FORGE")
        )
        assertEquals(
            "[[\"project_type:mod\"]]",
            com.example.engine.ModrinthBrowser.buildSearchFacetsJson("1.21.4", null)
        )

        val versionsUrl = com.example.engine.ModrinthBrowser.buildProjectVersionsUrl("AANobbMI", "1.20.1", "fabric")
        assertTrue(versionsUrl.startsWith("https://api.modrinth.com/v2/project/AANobbMI/version?"))
        assertTrue(versionsUrl.contains("loaders="))
        assertTrue(versionsUrl.contains("game_versions="))

        // 2. Search JSON response & pagination
        val searchJson = """
            {
              "hits": [
                {
                  "project_id": "AANobbMI",
                  "slug": "sodium",
                  "author": "jellysquid3",
                  "title": "Sodium",
                  "description": "Modern rendering engine for Minecraft",
                  "downloads": 25400000
                }
              ],
              "offset": 0,
              "limit": 20,
              "total_hits": 1450
            }
        """.trimIndent()
        val page = com.example.engine.ModrinthBrowser.parseSearchResponse(searchJson)
        assertEquals(1, page.items.size)
        assertEquals("Sodium", page.items[0].title)
        assertEquals("jellysquid3", page.items[0].author)
        assertTrue(page.hasMore)
        assertEquals(1, page.nextOffset)
        assertEquals("25.4M downloads", com.example.engine.ModrinthBrowser.formatDownloadCount(25_400_000L))

        // 3. Version & primary .jar selection prefers release + matching loader/version
        val versionsJson = """
            [
              {
                "id": "v-beta",
                "version_number": "0.6.0-beta.1",
                "version_type": "beta",
                "game_versions": ["1.20.1"],
                "loaders": ["fabric"],
                "files": [
                  { "url": "https://cdn.modrinth.com/beta.jar", "filename": "sodium-beta.jar", "primary": true, "size": 100, "hashes": { "sha1": "aaa" } }
                ]
              },
              {
                "id": "v-rel",
                "version_number": "mc1.20.1-0.5.11",
                "version_type": "release",
                "game_versions": ["1.20.1"],
                "loaders": ["fabric"],
                "files": [
                  { "url": "https://cdn.modrinth.com/sources.jar", "filename": "sodium-sources.jar", "primary": false, "size": 50, "hashes": { "sha1": "bbb" } },
                  { "url": "https://cdn.modrinth.com/release.jar", "filename": "sodium-fabric-0.5.11.jar", "primary": true, "size": 200, "hashes": { "sha1": "ccc" } }
                ]
              }
            ]
        """.trimIndent()
        val chosen = com.example.engine.ModrinthBrowser.selectCompatibleVersionAndJar(
            versionsJson = versionsJson,
            mcVersion = "1.20.1",
            loader = "fabric"
        )
        assertNotNull(chosen)
        assertEquals("mc1.20.1-0.5.11", chosen!!.first.version_number)
        assertEquals("sodium-fabric-0.5.11.jar", chosen.second.filename)
        assertEquals("ccc", chosen.second.hashes?.sha1)

        // 4. Accessible Android/data path banner formatting
        val sampleDir = File("/storage/emulated/0/Android/data/com.aistudio.litecraft.qvmxkp/files/.minecraft/mods")
        assertEquals(
            "Android/data/com.aistudio.litecraft.qvmxkp/files/.minecraft/mods/",
            com.example.ui.ModManagerDialog.formatAccessibleModsPath(sampleDir)
        )
    }
}
