package com.photosearch.utils

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v1.0.12: App Logs "share". Until v1.0.11 the whole log went into EXTRA_TEXT; a log of a few hundred KB
 * (the file grows to 500 KB before it is trimmed) is over the ~1 MB Binder limit for an Intent (text is UTF-16),
 * so the chooser never opened, and nothing was caught or logged. Now a snapshot file (crash + full log file) is
 * shared as an attachment through FileProvider, and every failure is logged (LOG_SHARE_FAILED) and shown.
 */
object LogShare {
    const val AUTHORITY_SUFFIX = ".logs"
    const val DIR = "shared_logs"

    /** Writes crash log + the complete app log file into cacheDir/shared_logs (older snapshots removed). */
    fun snapshot(context: Context): File {
        val dir = File(context.cacheDir, DIR).apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val out = File(dir, "photo-search-logs-$stamp.txt")
        val pkg = try { context.packageManager.getPackageInfo(context.packageName, 0) } catch (e: Exception) { null }
        out.bufferedWriter().use { w ->
            w.write("Photo Search ${pkg?.versionName ?: "?"} (${pkg?.longVersionCode ?: "?"}) on ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}\n\n")
            w.write("=== LIMITS ===\n"); Limits.lines().forEach { w.write("• $it\n") }
            w.write("\n=== CRASH LOG ===\n"); w.write(AppLogger.getCrashContent())
            w.write("\n\n=== APP LOG (${AppLogger.logFileSize()} bytes, full file) ===\n")
            AppLogger.copyLogTo(w)
        }
        return out
    }

    fun buildIntent(context: Context, file: File): Intent {
        val uri = FileProvider.getUriForFile(context, context.packageName + AUTHORITY_SUFFIX, file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Photo Search Logs (${file.name})")
            putExtra(Intent.EXTRA_TEXT, "Photo Search logs attached: ${file.name} (${file.length()} bytes)")
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "Share Logs").apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /** Never throws: failures are logged as LOG_SHARE_FAILED (with the throwable) and shown as a toast. */
    fun share(context: Context): Boolean = try {
        val file = snapshot(context)
        val chooser = buildIntent(context, file)
        AppLogger.i("LogShare", "LOG_SHARE_STARTED: ${file.name} ${file.length()} bytes via content:// attachment")
        context.startActivity(chooser)
        true
    } catch (t: Throwable) {
        AppLogger.e("LogShare", "LOG_SHARE_FAILED: ${t.javaClass.simpleName}: ${t.message}", t)
        try { Toast.makeText(context, "로그 공유 실패: ${t.javaClass.simpleName}${t.message?.let { " - $it" } ?: ""}", Toast.LENGTH_LONG).show() } catch (_: Throwable) {}
        false
    }
}
