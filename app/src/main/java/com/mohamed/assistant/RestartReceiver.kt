package com.mohamed.assistant

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log

/**
 * Brings the assistant back after a reboot, an app update, or a kill by the phone's
 * battery manager. Works on Samsung only when the app's battery usage is Unrestricted,
 * which the app asks for on first run.
 */
class RestartReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: ""
        val prefs = Prefs(context)
        if (!prefs.enabled) return
        if (action == ACTION_WATCHDOG && AssistantService.isRunning) return
        try {
            AssistantService.start(context)
            Log.i("Restart", "service start requested by $action")
        } catch (t: Throwable) {
            Log.e("Restart", "could not start service", t)
        }
    }

    companion object {
        const val ACTION_WATCHDOG = "com.mohamed.assistant.WATCHDOG"
        private const val REQUEST = 42

        fun scheduleWatchdog(context: Context) {
            try {
                val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val pi = PendingIntent.getBroadcast(
                    context, REQUEST,
                    Intent(context, RestartReceiver::class.java).setAction(ACTION_WATCHDOG),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val interval = 15 * 60 * 1000L
                am.setInexactRepeating(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + interval,
                    interval,
                    pi
                )
            } catch (t: Throwable) {
                Log.e("Restart", "watchdog schedule failed", t)
            }
        }

        fun cancelWatchdog(context: Context) {
            try {
                val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val pi = PendingIntent.getBroadcast(
                    context, REQUEST,
                    Intent(context, RestartReceiver::class.java).setAction(ACTION_WATCHDOG),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                am.cancel(pi)
            } catch (_: Throwable) {}
        }
    }
}
