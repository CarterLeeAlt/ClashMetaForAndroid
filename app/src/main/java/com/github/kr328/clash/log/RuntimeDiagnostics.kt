package com.github.kr328.clash.log

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.core.content.getSystemService
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.model.LogMessage
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.store.AppStore
import com.github.kr328.clash.util.logsDir
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Date

object RuntimeDiagnostics {
    suspend fun collect(context: Context) = withContext(Dispatchers.IO) {
        val store = AppStore(context)
        val messages = mutableListOf<LogMessage>()
        val stop = ServiceStore(context).lastServiceStop
        if (stop.isNotEmpty() && stop != store.lastStopReported) {
            messages.add(LogMessage(LogMessage.Level.Info, stop.replace('\n', ' ').replace('\r', ' '), Date()))
        }
        var newestExit = store.lastExitReportedAt
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val exits = context.getSystemService<ActivityManager>()!!
                    .getHistoricalProcessExitReasons(context.packageName, 0, 16)
                exits.filter { it.timestamp > store.lastExitReportedAt }.reversed().forEach { exit ->
                    val reason = when (exit.reason) {
                        ApplicationExitInfo.REASON_CRASH -> "Application crash"
                        ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native crash"
                        ApplicationExitInfo.REASON_ANR -> "Application not responding"
                        ApplicationExitInfo.REASON_LOW_MEMORY -> "Low memory termination"
                        ApplicationExitInfo.REASON_USER_REQUESTED -> "User-requested termination"
                        ApplicationExitInfo.REASON_OTHER -> "System termination"
                        else -> "Process exit"
                    }
                    val detail = exit.description.orEmpty().replace('\n', ' ').replace('\r', ' ')
                    messages.add(LogMessage(LogMessage.Level.Warning,
                        "$reason: process=${exit.processName}, code=${exit.reason}, importance=${exit.importance}, status=${exit.status}, detail=$detail",
                        Date(exit.timestamp)))
                    newestExit = maxOf(newestExit, exit.timestamp)
                }
            } catch (e: SecurityException) {
                Log.w("System denied reading process exit history", e)
            }
        }
        if (messages.isNotEmpty()) {
            try {
                context.logsDir.mkdirs()
                LogcatWriter(context).use { writer -> messages.forEach(writer::appendMessage) }
                store.lastExitReportedAt = newestExit
                store.lastStopReported = stop
            } catch (e: IOException) {
                Log.e("Cannot save runtime diagnostics", e)
            }
        }
    }
}
