package com.photosearch.utils

import android.content.Context
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.*

object AppLogger {
    
    private const val LOG_FILE_NAME = "app_log.txt"
    private const val CRASH_FILE_NAME = "last_crash.txt"
    private const val MAX_LOG_SIZE = 500 * 1024 // 500 KB
    
    private val dateFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    
    private var logFile: File? = null
    private var crashFile: File? = null
    
    fun initialize(context: Context) {
        val logsDir = File(context.filesDir, "logs")
        if (!logsDir.exists()) {
            logsDir.mkdirs()
        }
        
        logFile = File(logsDir, LOG_FILE_NAME)
        crashFile = File(logsDir, CRASH_FILE_NAME)
        
        // Install global exception handler
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            logCrash(throwable, thread)
            defaultHandler?.uncaughtException(thread, throwable)
        }
        
        i("AppLogger", "Logger initialized")
    }
    
    fun d(tag: String, message: String) {
        Log.d(tag, message)
        writeLog("D", tag, message)
    }
    
    fun i(tag: String, message: String) {
        Log.i(tag, message)
        writeLog("I", tag, message)
    }
    
    fun w(tag: String, message: String) {
        Log.w(tag, message)
        writeLog("W", tag, message)
    }
    
    fun e(tag: String, message: String, throwable: Throwable? = null) {
        Log.e(tag, message, throwable)
        writeLog("E", tag, message + if (throwable != null) "\n${getStackTrace(throwable)}" else "")
    }
    
    @Synchronized
    private fun writeLog(level: String, tag: String, message: String) {
        try {
            val file = logFile ?: return
            
            // Check file size and trim if needed
            if (file.exists() && file.length() > MAX_LOG_SIZE) {
                trimLogFile(file)
            }
            
            val timestamp = dateFormat.format(Date())
            val logLine = "$timestamp $level/$tag: $message\n"
            
            file.appendText(logLine)
        } catch (e: Exception) {
            // Can't log to file, just log to logcat
            Log.e("AppLogger", "Failed to write to log file", e)
        }
    }
    
    private fun trimLogFile(file: File) {
        try {
            val lines = file.readLines()
            val keepCount = lines.size / 2
            val droppedCount = lines.size - keepCount
            val droppedLines = lines.take(droppedCount)
            val tsRegex = Regex("""^(\d\d-\d\d \d\d:\d\d:\d\d\.\d{3})""")
            val firstTs = droppedLines.firstNotNullOfOrNull { tsRegex.find(it)?.groupValues?.get(1) } ?: "unknown"
            val lastTs = droppedLines.asReversed().firstNotNullOfOrNull { tsRegex.find(it)?.groupValues?.get(1) } ?: "unknown"
            val keepLines = lines.takeLast(keepCount)
            file.writeText(keepLines.joinToString("\n") + "\n")
            val ts = dateFormat.format(Date())
            val msg = "LOG_TRIMMED: dropped=$droppedCount lines ($firstTs..$lastTs), kept=${keepLines.size} (was ${lines.size})"
            Log.i("AppLogger", msg)
            file.appendText("$ts I/AppLogger: $msg\n")
        } catch (e: Exception) {
            Log.e("AppLogger", "Failed to trim log file", e)
        }
    }
    
    private fun logCrash(throwable: Throwable, thread: Thread) {
        try {
            val file = crashFile ?: return
            
            val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            val crashLog = buildString {
                appendLine("=== CRASH REPORT ===")
                appendLine("Time: $timestamp")
                appendLine("Thread: ${thread.name}")
                appendLine("Exception: ${throwable.javaClass.name}")
                appendLine("Message: ${throwable.message}")
                appendLine()
                appendLine("Stack trace:")
                appendLine(getStackTrace(throwable))
            }
            
            file.writeText(crashLog)
            
            // Also append to main log
            writeLog("FATAL", "Crash", crashLog)
        } catch (e: Exception) {
            Log.e("AppLogger", "Failed to write crash log", e)
        }
    }
    
    private fun getStackTrace(throwable: Throwable): String {
        val sw = StringWriter()
        val pw = PrintWriter(sw)
        throwable.printStackTrace(pw)
        return sw.toString()
    }
    
    fun getLogContent(): String {
        return try {
            logFile?.takeIf { it.exists() }?.readText() ?: "No logs available"
        } catch (e: Exception) {
            "Error reading logs: ${e.message}"
        }
    }
    
    fun getCrashContent(): String {
        return try {
            crashFile?.takeIf { it.exists() }?.readText() ?: "No crash recorded"
        } catch (e: Exception) {
            "Error reading crash log: ${e.message}"
        }
    }
    
    fun logFileSize(): Long = logFile?.takeIf { it.exists() }?.length() ?: 0L

    /** Streams the complete log file (no size cap here) into [w]. */
    @Synchronized
    fun copyLogTo(w: java.io.Writer) {
        val f = logFile
        if (f == null || !f.exists()) { w.write("No logs available\n"); return }
        f.bufferedReader().use { it.copyTo(w) }
    }

    fun getLogsDirectory(context: Context): File {
        return File(context.filesDir, "logs")
    }
}
