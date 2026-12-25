package com.andirayka.upload

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkRequest
import androidx.work.workDataOf
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import okhttp3.OkHttpClient

/**
 * One per process. The store says what should happen to each upload; WorkManager makes sure a
 * worker runs to make it happen, also in a new process.
 */
class Uploads private constructor(private val context: Context) {
  val listeners = CopyOnWriteArraySet<(List<UploadRecord>) -> Unit>()

  // Not in a backup: a restored record would point at a file and a token from another install.
  val store: UploadStore = UploadStore(File(context.noBackupFilesDir, "resumable-upload"), onChange = ::onStoreChange)

  /** Two workers can overlap for a moment when WorkManager replaces one. Only one may touch an upload. */
  private val locks = ConcurrentHashMap<String, ReentrantLock>()

  val http: OkHttpClient = OkHttpClient.Builder()
    .followRedirects(false)
    .connectTimeout(15, TimeUnit.SECONDS)
    .writeTimeout(30, TimeUnit.SECONDS)
    .readTimeout(60, TimeUnit.SECONDS)
    .build()

  /** Returns after both the record and the work are saved, so a crash right after is safe. */
  fun start(file: File, endpoint: String, headers: Map<String, String>): UploadRecord {
    val fresh = UploadRecord.forSource(file, endpoint, headers, System.currentTimeMillis())
    var previous: UploadState? = null
    val record = store.upsert(fresh.id) { existing ->
      previous = existing?.state
      restart(existing, fresh)
    }
    when (previous) {
      UploadState.Completed -> Unit
      null, UploadState.Queued, UploadState.Uploading -> enqueue(record.id, ExistingWorkPolicy.KEEP)
      else -> enqueue(record.id, ExistingWorkPolicy.REPLACE)
    }
    return record
  }

  fun cancel(id: String) {
    if (store.get(id) == null) return
    store.updateActive(id) { it.copy(state = UploadState.Canceled) }
    // The replacement worker sees the canceled record and deletes the partial upload on the server.
    if (store.get(id)?.state == UploadState.Canceled) enqueue(id, ExistingWorkPolicy.REPLACE)
  }

  /**
   * Called when the app opens. Covers a crash between saving a record and scheduling its work,
   * and gives a waiting upload a new attempt now instead of after a long backoff.
   */
  fun resumePending() = store.list().forEach { record ->
    when (record.state) {
      UploadState.Queued, UploadState.Uploading -> enqueue(record.id, ExistingWorkPolicy.KEEP)
      is UploadState.Waiting -> enqueue(record.id, ExistingWorkPolicy.REPLACE)
      else -> Unit
    }
  }

  fun <T> withLock(id: String, block: () -> T): T {
    val lock = locks.getOrPut(id) { ReentrantLock() }
    lock.lock()
    try {
      return block()
    } finally {
      lock.unlock()
    }
  }

  /**
   * Called by the watchdog alarm, often in a process that was started for it. An upload with a worker
   * in this process is fine. Any other upload has its work handed to Android again.
   */
  fun rescueInterrupted() {
    store.list().filter { it.hasWorkLeft && it.rescues < Watchdog.MAX_RESCUES }.forEach { record ->
      if (locks[record.id]?.isLocked == true) return@forEach
      // Counted and saved first. If this crashes the process every time, the count still ends it.
      store.upsert(record.id) { it!!.copy(rescues = it.rescues + 1) }
      reschedule(record.id)
    }
    armWatchdog()
  }

  /**
   * Schedules the existing work again under the same work id, so it cannot become a second worker.
   * WorkManager ignores this while the work runs, and otherwise keeps its backoff.
   */
  private fun reschedule(id: String) {
    val manager = WorkManager.getInstance(context)
    val work = manager.getWorkInfosForUniqueWork(workName(id)).get().firstOrNull { !it.state.isFinished }
    if (work == null) enqueue(id, ExistingWorkPolicy.KEEP)
    else manager.updateWork(requestBuilder(id).setId(work.id).build()).get()
  }

  private fun enqueue(id: String, policy: ExistingWorkPolicy) {
    WorkManager.getInstance(context).enqueueUniqueWork(workName(id), policy, requestBuilder(id).build()).result.get()
  }

  private fun workName(id: String) = "resumable-upload:$id"

  private fun requestBuilder(id: String) =
    OneTimeWorkRequestBuilder<UploadWorker>()
      .setInputData(workDataOf(UploadWorker.ID to id))
      .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
      .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, WorkRequest.MIN_BACKOFF_MILLIS, TimeUnit.MILLISECONDS)

  /** One lock around reading and arming, so that an older list cannot cancel a newer alarm. */
  @Synchronized
  private fun armWatchdog() = Watchdog.arm(context, Watchdog.delayMs(store.list()))

  private fun onStoreChange() {
    armWatchdog()
    val snapshot = store.list()
    listeners.forEach { it(snapshot) }
  }

  companion object {
    @Volatile private var instance: Uploads? = null

    fun get(context: Context): Uploads = instance ?: synchronized(this) {
      instance ?: Uploads(context.applicationContext).also { instance = it }
    }

    /** What a repeated start does to an upload we already know. */
    fun restart(existing: UploadRecord?, fresh: UploadRecord): UploadRecord {
      if (existing == null) return fresh
      return when (existing.state) {
        UploadState.Completed -> existing
        UploadState.Queued, UploadState.Uploading, is UploadState.Waiting ->
          existing.copy(headers = fresh.headers, rescues = 0)
        // Keeps the remote URL: if the server still has the partial upload, continue it.
        is UploadState.Failed, UploadState.Canceled ->
          existing.copy(headers = fresh.headers, state = UploadState.Queued, rescues = 0)
      }
    }
  }
}
