package com.example

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps a local, user-shareable report for fatal Android crashes.
 * Reports are never uploaded automatically and may contain diagnostic details.
 */
class TalimNazoratiApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val writer = StringWriter()
                error.printStackTrace(PrintWriter(writer))
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date())
                val report = buildString {
                    appendLine("TA'LIM NAZORATI — Android crash report")
                    appendLine("Time: $stamp")
                    appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
                    appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
                    appendLine("App: ${BuildConfig.APPLICATION_ID} ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                    appendLine("Thread: ${thread.name}")
                    appendLine()
                    append(writer.toString())
                }
                File(filesDir, CRASH_REPORT_FILE).writeText(report)
                Log.e("TalimCrash", "Fatal crash report saved locally", error)
            } catch (reportError: Exception) {
                Log.e("TalimCrash", "Could not save crash report", reportError)
            } finally {
                previous?.uncaughtException(thread, error)
            }
        }
    }

    companion object {
        private const val CRASH_REPORT_FILE = "last_crash_report.txt"

        fun sharePendingReport(context: Context) {
            val file = File(context.filesDir, CRASH_REPORT_FILE)
            if (!file.exists()) return
            val report = runCatching { file.readText() }.getOrNull().orEmpty()
            if (report.isBlank()) return
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "TA'LIM NAZORATI ilovasi xatolik hisoboti")
                putExtra(Intent.EXTRA_TEXT, report)
            }
            val chooser = Intent.createChooser(intent, "Xatolik hisobotini yuborish")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
            file.delete()
        }
    }
}
