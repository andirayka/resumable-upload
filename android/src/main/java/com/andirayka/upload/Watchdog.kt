package com.andirayka.upload

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import kotlin.concurrent.thread

/**
 * A dead man's switch. When a process with a running job dies, JobScheduler puts the job back in its
 * list, but does not always look at that list again (see docs/decisions.md). So while an upload has
 * work left, one alarm is pending, and every saved change pushes it further away. If the process
 * dies, nothing pushes any more, the alarm fires, and Android starts a new process for it.
 */
object Watchdog {
  private const val FIRST_DELAY_MS = 30_000L

  /** Without new bytes the delay doubles from 30 s to 16 min. After that, only WorkManager's own retries are left. */
  const val MAX_RESCUES = 6

  /** Null when no upload needs the alarm. */
  fun delayMs(records: List<UploadRecord>): Long? = records
    .filter { it.hasWorkLeft && it.rescues < MAX_RESCUES }
    .minOfOrNull { FIRST_DELAY_MS shl it.rescues }

  fun arm(context: Context, delayMs: Long?) {
    val alarms = context.getSystemService(AlarmManager::class.java)
    val intent = PendingIntent.getBroadcast(
      context,
      0,
      Intent(context, WatchdogReceiver::class.java),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    if (delayMs == null) alarms.cancel(intent)
    // Inexact, so it needs no permission. It waits during Doze, and so do jobs.
    else alarms.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delayMs, intent)
  }
}

class WatchdogReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    val pending = goAsync()
    // Off the main thread, because it waits for WorkManager's database.
    thread {
      try {
        Uploads.get(context).rescueInterrupted()
      } finally {
        pending.finish()
      }
    }
  }
}
