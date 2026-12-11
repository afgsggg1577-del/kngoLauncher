package com.example.ui.game

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.os.Bundle
import android.system.Os
import android.view.SurfaceHolder
import android.view.View
import android.widget.SeekBar
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.example.ErrorCode
import com.example.ErrorDialogManager
import com.example.LauncherApp
import com.example.R
import com.example.data.model.AccountModel
import com.example.data.model.GcPreset
import com.example.data.model.JvmRuntime
import com.example.data.model.LauncherSettings
import com.example.data.model.RendererBackend
import com.example.data.model.VersionDetail
import com.example.databinding.ActivityGameBinding
import com.example.engine.JavaRuntimeManager
import com.example.engine.JvmBridge
import com.example.engine.LaunchArgumentBuilder
import com.example.engine.NativeLoadResult
import com.squareup.moshi.Moshi
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Runs inside isolated OS process `android:process=":game"` so the launcher UI
 * can terminate immediately upon game start, maximizing free RAM on 2GB–4GB phones.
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
            accountType = com.example.data.model.AccountType.OFFLINE,
            accessToken = "0"
        )
    }

    private fun setupControlsAndToolbar() {
        binding.tvGameHudStatus.text =
            "MC $versionId • ${settings.allocatedRamMb}MB • ${settings.renderer.name} • JRE ${runtime.majorVersion}"

        // Connect Canvas TouchControlOverlay directly to JNI / LWJGL bridge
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
        binding.touchOverlay.applyConfig(settings.controlOpacity, settings.controlScale, persist = false)
        binding.touchOverlay.onHudMessage = { msg -> appendLog(msg) }

        setupInlineEditSliders()

        binding.btnCustomizeHud.setOnClickListener {
            val editing = !binding.touchOverlay.isEditMode
            binding.touchOverlay.isEditMode = editing
            binding.btnCustomizeHud.setText(
                if (editing) R.string.game_done_customizing else R.string.game_customize_controls
            )
            val editVis = if (editing) View.VISIBLE else View.GONE
            binding.btnResetHud.visibility = editVis
            binding.layoutEditHudBar.visibility = editVis
            appendLog(
                if (editing) "[HUD] Edit Layout: drag to move, pinch 2 fingers to resize."
                else "[HUD] Custom layout saved to SharedPreferences."
            )
        }

        binding.btnResetHud.setOnClickListener {
            binding.touchOverlay.resetToDefaultLayout()
            syncSlidersFromOverlay()
            appendLog("[HUD] Reset controls to defaults.")
        }

        binding.btnToggleLogs.setOnClickListener {
            val visible = binding.scrollGameLogs.visibility == View.VISIBLE
            binding.scrollGameLogs.visibility = if (visible) View.GONE else View.VISIBLE
        }

        binding.btnExitGame.setOnClickListener {
            finish()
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
        if (!jvmStarted.compareAndSet(false, true)) return

        val frame = holder.surfaceFrame
        val width = frame.width().coerceAtLeast(1280)
        val height = frame.height().coerceAtLeast(720)

        drawViewportBanner(holder, width, height)

        val detail = loadLocalVersionDetail() ?: VersionDetail(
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
                logBoth("[CPU] ABI=${preflight.detectedPrimaryAbi} | 32-bit=${preflight.is32BitDevice} | Supported=${preflight.supportedAbis.joinToString()}")
                logBoth("[NativesDir] ${preflight.expectedNativesDir.absolutePath}")
                logBoth("[Account] ${account.username} (${if (account.isMicrosoft) "MSA" else "Offline"})")
                logBoth("[JVM Args] ${LaunchArgumentBuilder.formatArgsPreview(settings, runtime, preflight.is32BitDevice)}")

                // Dynamically load extracted GL4ES / LWJGL / OpenAL / PojavExec .so files via System.load()
                var lowEndCompatForced = false
                var nativeLoadResult = loadExtractedNativesWithSystemLoad(runtimeManager, ::logBoth)

                // If GL4ES failed under GLES3, immediately re-try with LIBGL_ES=2 before halting
                if (!nativeLoadResult.allSucceeded &&
                    settings.renderer == RendererBackend.GL4ES &&
                    preflight.gl4esLibFile != null
                ) {
                    logBoth("[GPU/Fallback] Renderer load issue detected; exporting LIBGL_ES=2 and retrying System.load()...")
                    lowEndCompatForced = true
                    applyLowEndGpuEnvVars()
                    nativeLoadResult = loadExtractedNativesWithSystemLoad(runtimeManager, ::logBoth)
                }

                if (!preflight.isReady || !nativeLoadResult.allSucceeded) {
                    val diagnosticMessage = buildString {
                        if (!preflight.isReady) {
                            append(preflight.formatReport())
                        }
                        if (!nativeLoadResult.allSucceeded) {
                            appendLine()
                            appendLine("Dynamic System.load() Failures:")
                            append(nativeLoadResult.formatErrors())
                        }
                    }
                    val errorCode = classifyPreflightOrLoadFailure(preflight, nativeLoadResult)
                    logBoth("[kngoLauncher/HALT/${errorCode.code}] Halting JVM launch safely (keeping HUD active).")
                    reportGameErrorCrossProcess(
                        errorCode = errorCode,
                        title = "JVM Launch Halted (Safe Preview)",
                        throwableOrMessage = diagnosticMessage
                    )
                    return@thread
                }

                val resScale = settings.resolutionScale.coerceIn(0.50f, 1.0f)
                val scaledWidth = (width * resScale).toInt().coerceAtLeast(480)
                val scaledHeight = (height * resScale).toInt().coerceAtLeast(270)
                if (resScale < 0.99f) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && surfaceActive) {
                            runCatching { holder.setFixedSize(scaledWidth, scaledHeight) }
                        }
                    }
                }
                val initialSurface = if (surfaceActive && holder.surface?.isValid == true) holder.surface else null
                val (initW, initH) = if (lowEndCompatForced) {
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

                // Low-end GPU fallback: if GL4ES fails on older GPUs, retry with LIBGL_ES=2 and 75% resolution
                if (exitCode != 0 && settings.renderer == RendererBackend.GL4ES && !lowEndCompatForced) {
                    val (fallbackWidth, fallbackHeight) = computeLowEndFallbackResolution(width, height)
                    logBoth("[GPU/Fallback] GL4ES initialization failed (exit=$exitCode). Retrying with LIBGL_ES=2 and 75% framebuffer resolution (${fallbackWidth}x${fallbackHeight})...")

                    applyLowEndGpuEnvVars()

                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && surfaceActive) {
                            runCatching { holder.setFixedSize(fallbackWidth, fallbackHeight) }
                            binding.tvGameHudStatus.text =
                                "MC $versionId • ${settings.allocatedRamMb}MB • GLES2 75% Fallback (${fallbackWidth}x${fallbackHeight})"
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
                    val isGlError = logTail.contains("gl4es", ignoreCase = true) ||
                        logTail.contains("egl", ignoreCase = true) ||
                        logTail.contains("opengl", ignoreCase = true) ||
                        logTail.contains("libgl", ignoreCase = true)
                    val code = if (isGlError) ErrorCode.ERR_402 else ErrorCode.ERR_401
                    val message = buildString {
                        appendLine("Native JVM launch exited with code $exitCode (${settings.renderer.label}).")
                        appendLine("Target: Minecraft $versionId (${runtime.displayName}) on ${preflight.detectedPrimaryAbi}")
                        if (lowEndCompatForced || settings.renderer == RendererBackend.GL4ES) {
                            appendLine("Note: Low-end GLES2 75% resolution fallback was also attempted.")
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

    private fun loadExtractedNativesWithSystemLoad(
        runtimeManager: JavaRuntimeManager,
        logBoth: (String) -> Unit
    ): NativeLoadResult {
        val loaded = mutableListOf<String>()
        val failed = linkedMapOf<String, String>()
        val libs = LinkedHashSet<String>().apply {
            addAll(JavaRuntimeManager.REQUIRED_POJAV_NATIVES)
            if (settings.renderer.libName.endsWith(".so")) {
                add(settings.renderer.libName)
            }
        }

        libs.forEach { libName ->
            val file = runtimeManager.findNativeLibrary(libName)
            if (file == null || !file.exists()) {
                val err = "Missing library $libName in ${runtimeManager.nativesDir().absolutePath}"
                failed[libName] = err
                logBoth("[System.load/MISSING] $err")
                return@forEach
            }
            try {
                file.setExecutable(true, false)
                System.load(file.absolutePath)
                loaded.add(file.absolutePath)
                logBoth("[System.load/OK] ${file.absolutePath}")
            } catch (t: Throwable) {
                val msg = "${t::class.java.simpleName}: ${t.message ?: "dlopen error"}"
                failed[libName] = msg
                logBoth("[System.load/ERROR] ${file.absolutePath} -> $msg")
            }
        }

        return NativeLoadResult(
            allSucceeded = failed.isEmpty(),
            loadedLibraries = loaded,
            failedLibraries = failed
        )
    }

    private fun classifyPreflightOrLoadFailure(
        preflight: com.example.engine.RuntimePreFlightResult,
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
        // Persist crash report to filesDir/last_crash.json so :launcher catches it if :game exits
        ErrorDialogManager.saveCrashReport(
            context = applicationContext,
            errorCode = errorCode,
            title = title,
            throwableOrMessage = throwableOrMessage,
            processName = ":game"
        )
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                var keptPreview = false
                ErrorDialogManager.showError(
                    context = this,
                    errorCode = errorCode,
                    title = title,
                    throwableOrMessage = throwableOrMessage,
                    neutralButtonLabel = "Stay in HUD Preview",
                    onNeutralClick = {
                        keptPreview = true
                        ErrorDialogManager.clearCrashReport(applicationContext)
                    },
                    onDismiss = {
                        if (!keptPreview && !isFinishing && !isDestroyed) {
                            finish()
                        }
                    }
                )
            }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (surfaceActive && holder.surface?.isValid == true) {
            JvmBridge.safeCreateSurface(holder.surface, width, height)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceActive = false
        JvmBridge.safeDestroySurface()
    }

    private fun loadLocalVersionDetail(): VersionDetail? {
        val jsonFile = File(filesDir, "instances/$versionId/$versionId.json")
        if (!jsonFile.exists()) return null
        return runCatching {
            Moshi.Builder().build().adapter(VersionDetail::class.java).fromJson(jsonFile.readText())
        }.getOrNull()
    }

    private fun drawViewportBanner(holder: SurfaceHolder, width: Int, height: Int) {
        runCatching {
            val canvas: Canvas = holder.lockCanvas() ?: return
            try {
                canvas.drawColor(Color.parseColor("#0A1015"))
                val gridPaint = Paint().apply {
                    color = Color.parseColor("#13202A")
                    strokeWidth = 2f
                }
                val step = 64f
                var x = 0f
                while (x < width) {
                    canvas.drawLine(x, 0f, x, height.toFloat(), gridPaint)
                    x += step
                }
                var y = 0f
                while (y < height) {
                    canvas.drawLine(0f, y, width.toFloat(), y, gridPaint)
                    y += step
                }

                val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor("#22E584")
                    textSize = 36f
                    textAlign = Paint.Align.CENTER
                }
                val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor("#95A4B3")
                    textSize = 20f
                    textAlign = Paint.Align.CENTER
                }
                canvas.drawText(
                    "kngoLauncher :game Surface (${width}x${height})",
                    width / 2f,
                    height / 2f - 16f,
                    titlePaint
                )
                canvas.drawText(
                    "MC $versionId • ${settings.renderer.name} • Multi-touch HUD Active",
                    width / 2f,
                    height / 2f + 22f,
                    subPaint
                )
            } finally {
                holder.unlockCanvasAndPost(canvas)
            }
        }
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
