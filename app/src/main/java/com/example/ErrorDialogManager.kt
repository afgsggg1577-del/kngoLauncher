package com.example

import android.app.Activity
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.example.engine.JvmBridge
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class ErrorCode(val code: String, val defaultTitle: String) {
    ERR_101("ERR-101", "Network / Mojang Manifest Fetch Failure"),
    ERR_102("ERR-102", "File Download / SHA-1 Verification Failure"),
    ERR_201("ERR-201", "PojavLauncher JRE / Native Library Extraction Failure"),
    ERR_202("ERR-202", "CPU Architecture / 32-bit Java Version Mismatch"),
    ERR_301("ERR-301", "Microsoft OAuth / Xbox / Minecraft Token Failure"),
    ERR_401("ERR-401", "Native Library (System.load / dlopen) or JNI JVM Failure"),
    ERR_402("ERR-402", "OpenGL ES / GL4ES Graphics Context Failure"),
    ERR_501("ERR-501", "Modloader / Mod Installation Failure"),
    ERR_601("ERR-601", "Virtual Windows Environment (Wine / Box64) Failure"),
    ERR_999("ERR-999", "Unhandled / General Application Crash")
}

class LauncherModuleException(
    val errorCode: ErrorCode,
    override val message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)

@JsonClass(generateAdapter = true)
data class CrashReportRecord(
    val errorCode: String,
    val title: String,
    val message: String,
    val stackTrace: String,
    val processName: String,
    val timestampMs: Long,
    val latestLogTail: String = ""
)

/**
 * Global Crash & Error Reporting Dialog Manager for kngoLauncher v2.0 with one-tap
 * "Copy Error" (نسخ الخطأ), structured error codes (`ERR-101`..`ERR-999`), full device/RAM
 * diagnostics, `latestlog.txt` tail capture, and cross-process (`:game` -> `:launcher`)
 * `last_crash.json` persistence.
 */
object ErrorDialogManager {

    private const val CRASH_FILE_NAME = "last_crash.json"
    private const val LATEST_LOG_TAIL_LINES = 30
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val moshi: Moshi by lazy { Moshi.Builder().build() }
    private val crashAdapter by lazy { moshi.adapter(CrashReportRecord::class.java) }

    fun crashFile(context: Context): File = File(context.filesDir, CRASH_FILE_NAME)

    fun showError(
        context: Context,
        errorCode: ErrorCode,
        title: String = errorCode.defaultTitle,
        throwableOrMessage: Any?,
        latestLogTail: String? = null,
        neutralButtonLabel: String? = null,
        onNeutralClick: (() -> Unit)? = null,
        onDismiss: (() -> Unit)? = null
    ) {
        showError(
            context = context,
            errorCode = errorCode.code,
            title = title,
            throwableOrMessage = throwableOrMessage,
            latestLogTail = latestLogTail,
            neutralButtonLabel = neutralButtonLabel,
            onNeutralClick = onNeutralClick,
            onDismiss = onDismiss
        )
    }

    fun showError(
        context: Context,
        errorCode: String,
        title: String,
        throwableOrMessage: Any?,
        latestLogTail: String? = null,
        neutralButtonLabel: String? = null,
        onNeutralClick: (() -> Unit)? = null,
        onDismiss: (() -> Unit)? = null
    ) {
        val reportText = formatErrorReport(
            context = context,
            errorCode = errorCode,
            title = title,
            throwableOrMessage = throwableOrMessage,
            latestLogTail = latestLogTail
        )

        val displayBlock = Runnable {
            val activity = context as? Activity
            if (activity != null && (activity.isFinishing || activity.isDestroyed)) {
                saveCrashReport(context, errorCode, title, throwableOrMessage)
                return@Runnable
            }
            if (activity == null) {
                saveCrashReport(context, errorCode, title, throwableOrMessage)
                copyToClipboard(context, errorCode, reportText)
                return@Runnable
            }

            val paddingPx = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                14f,
                context.resources.displayMetrics
            ).toInt()

            val textView = TextView(context).apply {
                text = reportText
                typeface = Typeface.MONOSPACE
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextIsSelectable(true)
                setPadding(paddingPx, paddingPx, paddingPx, paddingPx)
                setTextColor(0xFFF1F3F5.toInt())
            }

            val scrollView = ScrollView(context).apply {
                setBackgroundResource(R.drawable.bg_elevated_box)
                addView(textView)
            }

            val wrapper = android.widget.FrameLayout(context).apply {
                setPadding(paddingPx, paddingPx / 2, paddingPx, 0)
                addView(scrollView)
            }

            val builder = MaterialAlertDialogBuilder(context)
                .setTitle("[$errorCode] $title")
                .setView(wrapper)
                .setPositiveButton("Copy Error (نسخ الخطأ)", null)
                .setNegativeButton("Close") { dialog, _ ->
                    dialog.dismiss()
                    onDismiss?.invoke()
                }
                .setOnCancelListener {
                    onDismiss?.invoke()
                }

            if (!neutralButtonLabel.isNullOrBlank() && onNeutralClick != null) {
                builder.setNeutralButton(neutralButtonLabel) { dialog, _ ->
                    onNeutralClick.invoke()
                    dialog.dismiss()
                }
            }

            val dialog = builder.create()
            dialog.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_surface)
            dialog.setOnShowListener {
                val emeraldColor = 0xFF1BD96A.toInt()
                val secondaryColor = 0xFF9BA1A6.toInt()
                dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.apply {
                    setTextColor(emeraldColor)
                    setOnClickListener {
                        copyToClipboard(context, errorCode, reportText)
                    }
                }
                dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)?.setTextColor(secondaryColor)
                dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL)?.setTextColor(0xFFF1F3F5.toInt())
            }
            dialog.show()
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            displayBlock.run()
        } else {
            mainHandler.post(displayBlock)
        }
    }

    fun copyToClipboard(context: Context, errorCode: String, formattedReport: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("kngoLauncher Error [$errorCode]", formattedReport))
            Toast.makeText(context, "Error code and details copied to clipboard", Toast.LENGTH_LONG).show()
        }
    }

    fun formatErrorReport(
        context: Context,
        errorCode: String,
        title: String,
        throwableOrMessage: Any?,
        latestLogTail: String? = null,
        processName: String? = null,
        timestampMs: Long = System.currentTimeMillis()
    ): String {
        val stackAndMsg = extractMessageAndStackTrace(throwableOrMessage)
        val deviceAbi = Build.SUPPORTED_ABIS?.firstOrNull() ?: "unknown"
        val allAbis = Build.SUPPORTED_ABIS?.joinToString().orEmpty().ifBlank { "unknown" }
        val ramSummary = readRamSummary(context)
        val formattedTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(timestampMs))
        val logTail = latestLogTail ?: readLatestLogTail(context, LATEST_LOG_TAIL_LINES)

        return buildString {
            appendLine("=== kngoLauncher Error Report ===")
            appendLine("Error Code: [$errorCode]")
            appendLine("Title: $title")
            appendLine("Timestamp: $formattedTime")
            if (!processName.isNullOrBlank()) {
                appendLine("Process: $processName")
            }
            appendLine("App Version: v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Android OS: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("CPU Architecture: $deviceAbi (All ABIs: $allAbis)")
            appendLine("Memory (RAM): $ramSummary")
            appendLine()
            appendLine("--- Error Details & Stack Trace ---")
            appendLine(stackAndMsg)
            if (logTail.isNotBlank()) {
                appendLine()
                appendLine("--- latestlog.txt (Last $LATEST_LOG_TAIL_LINES lines) ---")
                appendLine(logTail)
            }
        }.trimEnd()
    }

    fun extractMessageAndStackTrace(throwableOrMessage: Any?): String {
        return when (throwableOrMessage) {
            null -> "No additional error details provided."
            is Throwable -> {
                val trace = Log.getStackTraceString(throwableOrMessage).trim()
                if (trace.isNotBlank()) {
                    trace
                } else {
                    "${throwableOrMessage::class.java.name}: ${throwableOrMessage.message ?: "Unknown exception"}"
                }
            }
            else -> throwableOrMessage.toString().trim()
        }
    }

    fun readLatestLogTail(context: Context, maxLines: Int = LATEST_LOG_TAIL_LINES): String {
        val file = JvmBridge.latestLogFile(context)
        if (!file.exists()) return ""
        return runCatching {
            val lines = file.readLines()
            lines.takeLast(maxLines).joinToString("\n").trim()
        }.getOrDefault("")
    }

    fun saveCrashReport(
        context: Context,
        errorCode: ErrorCode,
        title: String,
        throwableOrMessage: Any?,
        processName: String = detectCurrentProcessName(context)
    ) {
        saveCrashReport(context, errorCode.code, title, throwableOrMessage, processName)
    }

    fun saveCrashReport(
        context: Context,
        errorCode: String,
        title: String,
        throwableOrMessage: Any?,
        processName: String = detectCurrentProcessName(context)
    ) {
        runCatching {
            val message = when (throwableOrMessage) {
                is Throwable -> throwableOrMessage.message ?: throwableOrMessage::class.java.simpleName
                null -> title
                else -> throwableOrMessage.toString()
            }
            val stackTrace = extractMessageAndStackTrace(throwableOrMessage)
            val record = CrashReportRecord(
                errorCode = errorCode,
                title = title,
                message = message,
                stackTrace = stackTrace,
                processName = processName,
                timestampMs = System.currentTimeMillis(),
                latestLogTail = readLatestLogTail(context, LATEST_LOG_TAIL_LINES)
            )
            val file = crashFile(context)
            file.parentFile?.mkdirs()
            file.writeText(crashAdapter.toJson(record))
        }
    }

    fun clearCrashReport(context: Context) {
        runCatching {
            val file = crashFile(context)
            if (file.exists()) file.delete()
        }
    }

    fun consumePendingCrashReport(context: Context): CrashReportRecord? {
        val file = crashFile(context)
        if (!file.exists()) return null
        val record = runCatching {
            crashAdapter.fromJson(file.readText())
        }.getOrNull()
        runCatching { file.delete() }
        return record
    }

    fun showPendingCrashIfAny(activity: Activity): Boolean {
        val record = consumePendingCrashReport(activity) ?: return false
        val details = buildString {
            if (record.message.isNotBlank() && !record.stackTrace.startsWith(record.message)) {
                appendLine(record.message)
                appendLine()
            }
            append(record.stackTrace)
            if (record.processName.isNotBlank()) {
                appendLine()
                appendLine()
                append("Origin Process: ${record.processName}")
            }
        }
        showError(
            context = activity,
            errorCode = record.errorCode,
            title = record.title,
            throwableOrMessage = details,
            latestLogTail = record.latestLogTail
        )
        return true
    }

    fun parseCrashReportJson(json: String): CrashReportRecord? =
        runCatching { crashAdapter.fromJson(json) }.getOrNull()

    fun serializeCrashReportJson(record: CrashReportRecord): String =
        crashAdapter.toJson(record)

    private fun readRamSummary(context: Context): String = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        val (freeMb, totalMb) = if (am != null) {
            am.getMemoryInfo(memInfo)
            (memInfo.availMem / (1024L * 1024L)) to (memInfo.totalMem / (1024L * 1024L))
        } else {
            0L to 0L
        }
        val rt = Runtime.getRuntime()
        val javaUsedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val nativeUsedMb = Debug.getNativeHeapAllocatedSize() / (1024L * 1024L)
        "${freeMb}MB free / ${totalMb}MB total (App heap: ${javaUsedMb}MB Java + ${nativeUsedMb}MB Native)"
    }.getOrDefault("Unavailable")

    fun detectCurrentProcessName(context: Context): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val name = android.app.Application.getProcessName()
            if (!name.isNullOrBlank()) return name
        }
        return context.packageName
    }
}
