package com.example.ui.game

import android.os.Build
import android.os.Bundle
import android.system.Os
import android.view.SurfaceHolder
import android.view.View
import android.widget.SeekBar
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.example.ErrorCode
import com.example.ErrorDialogManager
import com.example.LauncherApp
import com.example.LauncherModuleException
import com.example.R
import com.example.data.model.AccountModel
import com.example.data.model.AccountType
import com.example.data.model.ExecutionBackend
import com.example.data.model.GcPreset
import com.example.data.model.JvmRuntime
import com.example.data.model.LauncherSettings
import com.example.data.model.RendererBackend
import com.example.data.model.VersionArgItemAdapter
import com.example.data.model.VersionDetail
import com.example.data.prefs.TouchControlPrefs
import com.example.databinding.ActivityGameBinding
import com.example.engine.JavaRuntimeManager
import com.example.engine.JvmBridge
import com.example.engine.LaunchArgumentBuilder
import com.example.engine.NativeLoadResult
import com.example.engine.PotatoModeManager
import com.example.engine.RuntimePreFlightResult
import com.example.engine.VersionInstaller
import com.example.engine.VirtualWinLauncher
import com.squareup.moshi.Moshi
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Isolated OS process `android:process=":game"` hosting the live ANativeWindow/EGL SurfaceView,
 * TouchControlOverlay, and HotSpot JVM lifecycle for Minecraft: Java Edition.
 */
class GameActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var binding: ActivityGameBinding
    private lateinit var settings: LauncherSettings
    private lateinit var account: AccountModel
    private lateinit var runtime: JvmRuntime
    private var versionId: String = "1.21.4"
    private var versionType: String = "release"
    private var mainClass: String = "net.minecraft.client.main.Main"
    private var assetIndexId: String = "19"

    private val logBuffer = StringBuilder()
    private val jvmStarted = AtomicBoolean(false)
    private val jvmProcessActive = AtomicBoolean(false)
    @Volatile
    private var surfaceActive = false
    @Volatile
    private var activeVirtualProcess: Process? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGameBinding.inflate(layoutInflater)
        setContentView(binding.root)

        hideSystemBars()
        readLaunchExtras()
        setupControlsAndToolbar()

        binding.gameSurfaceView.holder.addCallback(this)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (jvmProcessActive.get() && JvmBridge.isNativeBridgeLoaded()) {
                    JvmBridge.sendKeyEvent(GlfwKeys.GLFW_KEY_ESCAPE, true)
                    JvmBridge.sendKeyEvent(GlfwKeys.GLFW_KEY_ESCAPE, false)
                    appendLog("[Input] Sent ESC key to JVM")
                } else {
                    finish()
                }
            }
        })
    }

    @Suppress("DEPRECATION")
    private fun readLaunchExtras() {
        versionId = intent.getStringExtra(EXTRA_VERSION_ID) ?: "1.21.4"
        versionType = intent.getStringExtra(EXTRA_VERSION_TYPE) ?: "release"
        mainClass = intent.getStringExtra(EXTRA_MAIN_CLASS) ?: "net.minecraft.client.main.Main"
        assetIndexId = intent.getStringExtra(EXTRA_ASSET_INDEX_ID) ?: "legacy"
        val runtimeName = intent.getStringExtra(EXTRA_RUNTIME_NAME) ?: JvmRuntime.JAVA_21.name
        runtime = runCatching { JvmRuntime.valueOf(runtimeName) }.getOrDefault(JvmRuntime.JAVA_21)

        settings = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getSerializableExtra(EXTRA_SETTINGS, LauncherSettings::class.java)
            } else {
                intent.getSerializableExtra(EXTRA_SETTINGS) as? LauncherSettings
            }
        }.getOrNull() ?: LauncherSettings(
            allocatedRamMb = 1024,
            gcPreset = GcPreset.LOW_RAM_G1GC,
            renderer = RendererBackend.GL4ES,
            killLauncherOnLaunch = true,
            customJvmArgs = "",
            controlOpacity = 0.72f,
            controlScale = 1.0f
        )

        account = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getSerializableExtra(EXTRA_ACCOUNT, AccountModel::class.java)
            } else {
                intent.getSerializableExtra(EXTRA_ACCOUNT) as? AccountModel
            }
        }.getOrNull() ?: AccountModel(
            id = "offline_default",
            username = "Player",
            uuid = "00000000-0000-0000-0000-000000000000",
            accountType = AccountType.OFFLINE,
            accessToken = "0"
        )
        if (settings.isUltraLowEndModeEnabled) {
            settings = settings.copy(
                allocatedRamMb = PotatoModeManager.ULTRA_LOW_XMX_MB,
                gcPreset = GcPreset.SERIAL_ULTRA_LOW,
                resolutionScale = PotatoModeManager.ULTRA_LOW_RESOLUTION_SCALE
            )
        }
    }

    private fun setupControlsAndToolbar() {
        val modeSuffix = if (settings.isUltraLowEndModeEnabled) " • 1GB Mode (50%)" else ""
        binding.tvGameHudStatus.text =
            if (settings.executionBackend == ExecutionBackend.VIRTUAL_WINDOWS_MOJO) {
                "MC $versionId • ${settings.allocatedRamMb}MB • Wine+Box64 (Mojo Style)$modeSuffix"
            } else {
                "MC $versionId • ${settings.allocatedRamMb}MB • ${settings.renderer.name} • JRE ${runtime.majorVersion}$modeSuffix"
            }

        binding.touchOverlay.inputBridge = object : TouchControlOverlay.InputBridge {
            override fun sendKeyEvent(glfwKeyCode: Int, isPressed: Boolean) {
                JvmBridge.sendKeyEvent(glfwKeyCode, isPressed)
            }

            override fun sendMouseEvent(
                x: Float,
                y: Float,
                button: Int,
                isPressed: Boolean,
                isRelative: Boolean
            ) {
                JvmBridge.sendMouseEvent(x, y, button, isPressed, isRelative)
            }
        }
        val touchPrefs = TouchControlPrefs(this)
        val initialOpacity = if (touchPrefs.hasSavedOpacity()) {
            touchPrefs.getOpacity(settings.controlOpacity)
        } else {
            settings.controlOpacity
        }
        val initialScale = if (touchPrefs.hasSavedScale()) {
            touchPrefs.getScale(settings.controlScale)
        } else {
            settings.controlScale
        }
        binding.touchOverlay.applyConfig(initialOpacity, initialScale, persist = false)
        binding.touchOverlay.onHudMessage = { msg -> appendLog(msg) }
        binding.touchOverlay.onCustomModification = { updateQuickControlMenuPresetUi() }

        setupInlineEditSliders()
        setupQuickControlMenu()

        binding.btnCustomizeHud.setOnClickListener {
            val editing = !binding.touchOverlay.isEditMode
            binding.touchOverlay.isEditMode = editing
            binding.btnCustomizeHud.setText(
                if (editing) R.string.game_done_customizing else R.string.game_customize_controls
            )
            val editVis = if (editing) View.VISIBLE else View.GONE
            binding.btnResetHud.visibility = editVis
            binding.layoutEditHudBar.visibility = editVis
            if (editing) {
                binding.layoutQuickControlMenu.visibility = View.GONE
            }
            updateQuickControlMenuPresetUi()
            appendLog(
                if (editing) "[HUD] Edit Layout: drag to move, pinch 2 fingers to resize."
                else "[HUD] Custom layout saved to SharedPreferences."
            )
        }

        binding.btnResetHud.setOnClickListener {
            binding.touchOverlay.resetToDefaultLayout()
            syncSlidersFromOverlay()
            updateQuickControlMenuPresetUi()
            appendLog("[HUD] Reset controls to Survival (Default).")
        }

        binding.btnToggleLogs.setOnClickListener {
            val visible = binding.scrollGameLogs.visibility == View.VISIBLE
            binding.scrollGameLogs.visibility = if (visible) View.GONE else View.VISIBLE
        }

        binding.btnExitGame.setOnClickListener {
            finish()
        }
    }

    private fun setupQuickControlMenu() {
        updateQuickControlMenuPresetUi()

        binding.btnControlMenu.setOnClickListener {
            val show = binding.layoutQuickControlMenu.visibility != View.VISIBLE
            binding.layoutQuickControlMenu.visibility = if (show) View.VISIBLE else View.GONE
            if (show) {
                updateQuickControlMenuPresetUi()
            }
        }
        binding.btnCloseControlMenu.setOnClickListener {
            binding.layoutQuickControlMenu.visibility = View.GONE
        }

        binding.cardGameTouchPreset.setOnClickListener {
            ControlPresetManager.showPresetSelectorDialog(
                context = this,
                overlay = binding.touchOverlay
            ) { preset ->
                onPresetAppliedInGame(preset)
            }
        }
        binding.btnPresetSurvival.setOnClickListener {
            ControlPresetManager.requestApplyPreset(
                context = this,
                preset = ControlPreset.SURVIVAL,
                overlay = binding.touchOverlay
            ) { preset ->
                onPresetAppliedInGame(preset)
            }
        }
        binding.btnPresetPvpPro.setOnClickListener {
            ControlPresetManager.requestApplyPreset(
                context = this,
                preset = ControlPreset.PVP_PRO,
                overlay = binding.touchOverlay
            ) { preset ->
                onPresetAppliedInGame(preset)
            }
        }
        binding.btnPresetMinimal.setOnClickListener {
            ControlPresetManager.requestApplyPreset(
                context = this,
                preset = ControlPreset.MINIMAL,
                overlay = binding.touchOverlay
            ) { preset ->
                onPresetAppliedInGame(preset)
            }
        }
    }

    private fun onPresetAppliedInGame(preset: ControlPreset) {
        syncSlidersFromOverlay()
        updateQuickControlMenuPresetUi()
        appendLog("[HUD] Applied Touch Control Preset: ${preset.displayName}")
    }

    private fun updateQuickControlMenuPresetUi() {
        val activePreset = ControlPresetManager.getActivePreset(this)
        val hasCustom = ControlPresetManager.hasCustomControlModifications(this)
        binding.tvGameActivePresetValue.text = ControlPresetManager.getActivePresetLabel(this)

        val emerald = ContextCompat.getColor(this, R.color.emerald_primary)
        val primaryText = ContextCompat.getColor(this, R.color.text_primary)
        val pairs = listOf(
            binding.btnPresetSurvival to ControlPreset.SURVIVAL,
            binding.btnPresetPvpPro to ControlPreset.PVP_PRO,
            binding.btnPresetMinimal to ControlPreset.MINIMAL
        )
        pairs.forEach { (btn, preset) ->
            val isSelected = !hasCustom && preset == activePreset
            btn.setTextColor(if (isSelected) emerald else primaryText)
        }
    }

    private fun setupInlineEditSliders() {
        syncSlidersFromOverlay()

        binding.seekHudScale.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val scale = (70 + progress) / 100f
                binding.tvHudScaleValue.text = "HUD Scale: ${(scale * 100).toInt()}%"
                if (fromUser) {
                    binding.touchOverlay.applyConfig(
                        opacity = binding.touchOverlay.getCurrentOpacity(),
                        scale = scale,
                        persist = true
                    )
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekHudOpacity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val opacity = (20 + progress) / 100f
                binding.tvHudOpacityValue.text = "HUD Opacity: ${(opacity * 100).toInt()}%"
                if (fromUser) {
                    binding.touchOverlay.applyConfig(
                        opacity = opacity,
                        scale = binding.touchOverlay.getCurrentScale(),
                        persist = true
                    )
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
    }

    private fun syncSlidersFromOverlay() {
        val scale = binding.touchOverlay.getCurrentScale()
        val opacity = binding.touchOverlay.getCurrentOpacity()
        binding.seekHudScale.progress = ((scale * 100f).toInt() - 70).coerceIn(0, 75)
        binding.tvHudScaleValue.text = "HUD Scale: ${(scale * 100).toInt()}%"
        binding.seekHudOpacity.progress = ((opacity * 100f).toInt() - 20).coerceIn(0, 80)
        binding.tvHudOpacityValue.text = "HUD Opacity: ${(opacity * 100).toInt()}%"
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceActive = true
        val frame = holder.surfaceFrame
        val width = frame.width().coerceAtLeast(1280)
        val height = frame.height().coerceAtLeast(720)

        val resScale = if (settings.isUltraLowEndModeEnabled) {
            PotatoModeManager.ULTRA_LOW_RESOLUTION_SCALE
        } else {
            settings.resolutionScale.coerceIn(0.50f, 1.0f)
        }
        val scaledWidth = (width * resScale).toInt().coerceAtLeast(480)
        val scaledHeight = (height * resScale).toInt().coerceAtLeast(270)
        if (resScale < 0.99f) {
            runCatching { holder.setFixedSize(scaledWidth, scaledHeight) }
        }

        // Bind real ANativeWindow & initialize EGL ES2 surface immediately via JNI
        JvmBridge.safeSetSurface(holder.surface, scaledWidth, scaledHeight)

        if (!jvmStarted.compareAndSet(false, true)) return

        val mcDir = VersionInstaller.resolveMinecraftDir(applicationContext)
        val detail = loadLocalVersionDetail(mcDir) ?: VersionDetail(
            id = versionId,
            type = versionType,
            mainClass = mainClass,
            assets = assetIndexId
        )

        val runtimeManager = JavaRuntimeManager(applicationContext)
        val preflight = runtimeManager.verifyPreLaunchEnvironment(
            runtime = runtime,
            rendererLibName = settings.renderer.libName
        )

        thread(name = "kngoLauncher-JVM-Thread") {
            try {
                JvmBridge.resetLatestLog(applicationContext, "=== kngoLauncher Launch Log (${detail.id}) ===")
                fun logBoth(line: String) {
                    JvmBridge.appendLatestLog(applicationContext, line)
                    appendLog(line)
                }

                logBoth("[Process] Isolated :game PID=${android.os.Process.myPid()}")
                logBoth("[MinecraftDir] ${mcDir.absolutePath}")
                logBoth("[CPU] ABI=${preflight.detectedPrimaryAbi} | 32-bit=${preflight.is32BitDevice} | Supported=${preflight.supportedAbis.joinToString()}")
                logBoth("[NativesDir] ${preflight.expectedNativesDir.absolutePath}")
                logBoth("[Account] ${account.username} (${if (account.isMicrosoft) "MSA" else "Offline"})")
                logBoth("[JVM Args] ${LaunchArgumentBuilder.formatArgsPreview(settings, runtime, preflight.is32BitDevice)}")

                // Verify client JAR & Maven libraries before attempting JVM start
                val missingGameFiles = verifyLocalGameFiles(mcDir, detail)
                if (missingGameFiles.isNotEmpty()) {
                    val msg = buildString {
                        appendLine("Missing or incomplete Minecraft ${detail.id} files in ${mcDir.absolutePath}:")
                        missingGameFiles.forEach { appendLine(" • $it") }
                    }
                    logBoth("[kngoLauncher/MISSING/${ErrorCode.ERR_102.code}] $msg")
                    reportGameErrorCrossProcess(
                        errorCode = ErrorCode.ERR_102,
                        title = "Missing Game Files",
                        throwableOrMessage = msg
                    )
                    return@thread
                }

                if (settings.executionBackend == ExecutionBackend.VIRTUAL_WINDOWS_MOJO) {
                    if (settings.isUltraLowEndModeEnabled) {
                        PotatoModeManager.applyUltraLowEndOptionsTxt(mcDir)
                        logBoth("[PotatoMode] Ultra-Low End Mode active under Virtual Windows Env.")
                    }
                    try {
                        VirtualWinLauncher.launch(
                            context = applicationContext,
                            detail = detail,
                            settings = settings,
                            account = account,
                            runtime = runtime,
                            windowWidth = scaledWidth,
                            windowHeight = scaledHeight,
                            onProcessStarted = { proc ->
                                activeVirtualProcess = proc
                                jvmProcessActive.set(true)
                            },
                            onLog = { line -> appendLog(line) }
                        )
                    } catch (e: LauncherModuleException) {
                        logBoth("[VirtualWinEnv/${e.errorCode.code}] ${e.message}")
                        reportGameErrorCrossProcess(
                            errorCode = e.errorCode,
                            title = e.errorCode.defaultTitle,
                            throwableOrMessage = e
                        )
                    } catch (t: Throwable) {
                        logBoth("[VirtualWinEnv/${ErrorCode.ERR_601.code}] ${t.message}")
                        reportGameErrorCrossProcess(
                            errorCode = ErrorCode.ERR_601,
                            title = ErrorCode.ERR_601.defaultTitle,
                            throwableOrMessage = t
                        )
                    } finally {
                        activeVirtualProcess = null
                        jvmProcessActive.set(false)
                    }
                    return@thread
                }

                var lowEndCompatForced = false
                var nativeLoadResult = loadExtractedNatives(runtimeManager, ::logBoth)

                if (!nativeLoadResult.allSucceeded &&
                    settings.renderer == RendererBackend.GL4ES &&
                    preflight.gl4esLibFile != null
                ) {
                    logBoth("[GPU/Fallback] Renderer dlopen failed under GLES3; forcing LIBGL_ES=2 and retrying...")
                    lowEndCompatForced = true
                    applyLowEndGpuEnvVars()
                    nativeLoadResult = loadExtractedNatives(runtimeManager, ::logBoth)
                }

                if (!preflight.isReady || !nativeLoadResult.allSucceeded) {
                    val diagnosticMessage = buildString {
                        if (!preflight.isReady) {
                            append(preflight.formatReport())
                        }
                        if (!nativeLoadResult.allSucceeded) {
                            appendLine()
                            appendLine("Native Binary / dlopen Verification Failures:")
                            append(nativeLoadResult.formatErrors())
                        }
                    }
                    val errorCode = classifyPreflightOrLoadFailure(preflight, nativeLoadResult)
                    logBoth("[kngoLauncher/HALT/${errorCode.code}] Native preflight failed; reporting error.")
                    reportGameErrorCrossProcess(
                        errorCode = errorCode,
                        title = errorCode.defaultTitle,
                        throwableOrMessage = diagnosticMessage
                    )
                    return@thread
                }

                if (settings.isUltraLowEndModeEnabled) {
                    PotatoModeManager.applyUltraLowEndOptionsTxt(mcDir)
                    logBoth("[PotatoMode] Ultra-Low End Mode active: -Xmx600M -Xms256M -XX:+UseSerialGC, 50% scale, and options.txt applied.")
                }

                val initialSurface = if (surfaceActive && holder.surface?.isValid == true) holder.surface else null
                val (initW, initH) = if (lowEndCompatForced && !settings.isUltraLowEndModeEnabled) {
                    computeLowEndFallbackResolution(width, height)
                } else {
                    scaledWidth to scaledHeight
                }

                jvmProcessActive.set(true)
                var exitCode = try {
                    JvmBridge.launchWithDiagnostics(
                        context = applicationContext,
                        detail = detail,
                        settings = settings,
                        account = account,
                        runtime = runtime,
                        surface = initialSurface,
                        width = initW,
                        height = initH,
                        resetLog = false,
                        libGlEsOverride = if (lowEndCompatForced) "2" else null,
                        lowEndGpuCompatMode = lowEndCompatForced,
                        onLog = { line -> appendLog(line) }
                    )
                } finally {
                    jvmProcessActive.set(false)
                }

                // Low-end GPU fallback: retry with LIBGL_ES=2 and reduced framebuffer scale
                if (exitCode != 0 && settings.renderer == RendererBackend.GL4ES && !lowEndCompatForced) {
                    val (fallbackWidth, fallbackHeight) = if (settings.isUltraLowEndModeEnabled) {
                        scaledWidth to scaledHeight
                    } else {
                        computeLowEndFallbackResolution(width, height)
                    }
                    val fallbackPct = if (settings.isUltraLowEndModeEnabled) 50 else 75
                    logBoth("[GPU/Fallback] GL4ES exited ($exitCode). Retrying with LIBGL_ES=2 and ${fallbackPct}% framebuffer (${fallbackWidth}x${fallbackHeight})...")

                    applyLowEndGpuEnvVars()

                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && surfaceActive) {
                            runCatching { holder.setFixedSize(fallbackWidth, fallbackHeight) }
                            binding.tvGameHudStatus.text =
                                "MC $versionId • ${settings.allocatedRamMb}MB • GLES2 ${fallbackPct}% Fallback (${fallbackWidth}x${fallbackHeight})"
                        }
                    }

                    val retrySurface = if (surfaceActive && holder.surface?.isValid == true) holder.surface else null
                    jvmProcessActive.set(true)
                    exitCode = try {
                        JvmBridge.launchWithDiagnostics(
                            context = applicationContext,
                            detail = detail,
                            settings = settings,
                            account = account,
                            runtime = runtime,
                            surface = retrySurface,
                            width = fallbackWidth,
                            height = fallbackHeight,
                            resetLog = false,
                            libGlEsOverride = "2",
                            lowEndGpuCompatMode = true,
                            onLog = { line -> appendLog(line) }
                        )
                    } finally {
                        jvmProcessActive.set(false)
                    }
                }

                if (exitCode != 0) {
                    val logTail = ErrorDialogManager.readLatestLogTail(applicationContext)
                    val isGlError = exitCode == -10 || exitCode == -19 ||
                        logTail.contains("gl4es", ignoreCase = true) ||
                        logTail.contains("egl", ignoreCase = true) ||
                        logTail.contains("opengl", ignoreCase = true) ||
                        logTail.contains("libgl", ignoreCase = true)
                    val code = when {
                        exitCode == -3 -> ErrorCode.ERR_102
                        isGlError -> ErrorCode.ERR_402
                        else -> ErrorCode.ERR_401
                    }
                    val message = buildString {
                        appendLine("Native JVM exited with code $exitCode (${settings.renderer.label}).")
                        appendLine("Target: Minecraft $versionId (${runtime.displayName}) on ${preflight.detectedPrimaryAbi}")
                        if (lowEndCompatForced || settings.renderer == RendererBackend.GL4ES) {
                            appendLine("Note: Low-end GLES2 fallback was also attempted.")
                        }
                    }
                    reportGameErrorCrossProcess(
                        errorCode = code,
                        title = code.defaultTitle,
                        throwableOrMessage = message
                    )
                }
            } catch (t: Throwable) {
                val code = LauncherApp.classifyThrowable(t)
                JvmBridge.appendLatestLog(applicationContext, "[GameThread/CRASH/${code.code}] ${t.message}")
                reportGameErrorCrossProcess(
                    errorCode = code,
                    title = code.defaultTitle,
                    throwableOrMessage = t
                )
            }
        }
    }

    private fun verifyLocalGameFiles(mcDir: File, detail: VersionDetail): List<String> {
        val missing = mutableListOf<String>()
        val effective = VersionInstaller.resolveMergedVersionDetail(mcDir, detail)
        val clientJar = VersionInstaller.resolveClientJar(mcDir, effective)
        if (!clientJar.exists() || clientJar.length() == 0L) {
            missing.add("versions/${effective.inheritsFrom ?: effective.id}/${effective.inheritsFrom ?: effective.id}.jar")
        }
        val libRoot = File(mcDir, "libraries")
        effective.libraries.forEach { lib ->
            if (!VersionInstaller.isLibraryAllowedOnAndroid(lib)) return@forEach
            val artifact = VersionInstaller.resolveLibraryArtifact(lib) ?: return@forEach
            if (artifact.url.isBlank()) return@forEach
            val relPath = artifact.path ?: return@forEach
            val lower = relPath.lowercase()
            if (lower.contains("natives-windows") || lower.contains("natives-macos") || lower.contains("natives-osx")) {
                return@forEach
            }
            val file = File(libRoot, relPath)
            if (!file.exists() || file.length() == 0L) {
                missing.add("libraries/$relPath")
            }
        }
        return missing
    }

    private fun applyLowEndGpuEnvVars() {
        runCatching { Os.setenv("LIBGL_ES", "2", true) }
        runCatching { Os.setenv("LIBGL_MIPMAP", "0", true) }
        runCatching { Os.setenv("LIBGL_NOERROR", "1", true) }
        runCatching { Os.setenv("LIBGL_SHRINK", "1", true) }
        JvmBridge.safeSetEnv("LIBGL_ES", "2")
        JvmBridge.safeSetEnv("LIBGL_MIPMAP", "0")
        JvmBridge.safeSetEnv("LIBGL_NOERROR", "1")
        JvmBridge.safeSetEnv("LIBGL_SHRINK", "1")
    }

    private fun computeLowEndFallbackResolution(width: Int, height: Int): Pair<Int, Int> {
        val scaledW = (width * 0.75f).toInt().coerceAtLeast(480)
        val scaledH = (height * 0.75f).toInt().coerceAtLeast(270)
        return scaledW to scaledH
    }

    private fun loadExtractedNatives(
        runtimeManager: JavaRuntimeManager,
        logBoth: (String) -> Unit
    ): NativeLoadResult = runtimeManager.loadNativesDynamically(
        rendererLibName = settings.renderer.libName,
        onLog = logBoth
    )

    private fun classifyPreflightOrLoadFailure(
        preflight: RuntimePreFlightResult,
        nativeLoadResult: NativeLoadResult
    ): ErrorCode {
        if (preflight.is32BitDevice && runtime != JvmRuntime.JAVA_8) {
            return ErrorCode.ERR_202
        }
        val glFailed = nativeLoadResult.failedLibraries.keys.any { lib ->
            lib.contains("gl4es", ignoreCase = true) ||
                lib.contains("opengl", ignoreCase = true) ||
                lib.equals(settings.renderer.libName, ignoreCase = true)
        }
        if (glFailed || preflight.gl4esLibFile == null) {
            return ErrorCode.ERR_402
        }
        if (preflight.jvmLibFile == null || preflight.javaBinFile == null) {
            return ErrorCode.ERR_201
        }
        return ErrorCode.ERR_401
    }

    private fun reportGameErrorCrossProcess(
        errorCode: ErrorCode,
        title: String,
        throwableOrMessage: Any?
    ) {
        ErrorDialogManager.saveCrashReport(
            context = applicationContext,
            errorCode = errorCode,
            title = title,
            throwableOrMessage = throwableOrMessage,
            processName = ":game"
        )
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                var inspectLogs = false
                ErrorDialogManager.showError(
                    context = this,
                    errorCode = errorCode,
                    title = title,
                    throwableOrMessage = throwableOrMessage,
                    neutralButtonLabel = "Inspect Logs",
                    onNeutralClick = {
                        inspectLogs = true
                        binding.scrollGameLogs.visibility = View.VISIBLE
                        ErrorDialogManager.clearCrashReport(applicationContext)
                    },
                    onDismiss = {
                        if (!inspectLogs && !isFinishing && !isDestroyed) {
                            finish()
                        }
                    }
                )
            }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (surfaceActive && holder.surface?.isValid == true) {
            JvmBridge.safeSetSurface(holder.surface, width, height)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceActive = false
        JvmBridge.safeDestroySurface()
    }

    override fun onDestroy() {
        runCatching { activeVirtualProcess?.destroy() }
        activeVirtualProcess = null
        super.onDestroy()
    }

    private fun loadLocalVersionDetail(mcDir: File): VersionDetail? {
        val jsonFile = File(mcDir, "versions/$versionId/$versionId.json")
        if (!jsonFile.exists()) return null
        return runCatching {
            val raw = Moshi.Builder()
                .add(VersionArgItemAdapter())
                .build()
                .adapter(VersionDetail::class.java)
                .fromJson(jsonFile.readText()) ?: return@runCatching null
            VersionInstaller.resolveMergedVersionDetail(mcDir, raw)
        }.getOrNull()
    }

    private fun appendLog(line: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (logBuffer.length > 6000) {
                logBuffer.delete(0, 2000)
            }
            logBuffer.append(line).append('\n')
            binding.tvGameLogs.text = logBuffer.toString()
            binding.scrollGameLogs.post {
                if (!isFinishing && !isDestroyed) {
                    binding.scrollGameLogs.fullScroll(View.FOCUS_DOWN)
                }
            }
        }
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowCompat.getInsetsController(window, binding.root)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    companion object {
        const val EXTRA_VERSION_ID = "extra_version_id"
        const val EXTRA_VERSION_TYPE = "extra_version_type"
        const val EXTRA_MAIN_CLASS = "extra_main_class"
        const val EXTRA_ASSET_INDEX_ID = "extra_asset_index_id"
        const val EXTRA_RUNTIME_NAME = "extra_runtime_name"
        const val EXTRA_SETTINGS = "extra_settings"
        const val EXTRA_ACCOUNT = "extra_account"
    }
}
