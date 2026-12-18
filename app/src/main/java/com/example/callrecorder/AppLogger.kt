package com.example.callrecorder

import android.content.Context
import android.os.Environment
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Writes plain-text diagnostic lines to a visible log file, since this app
 * is sideloaded (no Android Studio / adb logcat available to the person
 * using it) and errors otherwise only go to a debug stream nobody can see.
 *
 * The log lives right next to the recordings, so it's easy to find:
 * Android/data/com.example.callrecorder/files/Music/CallRecordings/debug_log.txt
 */
object AppLogger {
    private const val MAX_LOG_SIZE_BYTES = 200_000 // trim if it grows past ~200 KB

    fun log(context: Context, message: String) {
        try {
            val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_MUSIC), "CallRecordings")
            if (!dir.exists()) dir.mkdirs()
            val logFile = File(dir, "debug_log.txt")

            if (logFile.exists() && logFile.length() > MAX_LOG_SIZE_BYTES) {
                logFile.delete() // keep it from growing forever
            }

            val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            logFile.appendText("[$timestamp] $message\n")
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}
