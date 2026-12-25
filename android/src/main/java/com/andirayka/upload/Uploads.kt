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
  val store: UploadStore = UploadStore(File(context.noBackupFilesDir, "resumable-upload"), onChange = ::notifyListeners)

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

  private fun enqueue(id: String, policy: ExistingWorkPolicy) {
    val request = OneTimeWorkRequestBuilder<UploadWorker>()
      .setInputData(workDataOf(UploadWorker.ID to id))
      .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
      .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, WorkRequest.MIN_BACKOFF_MILLIS, TimeUnit.MILLISECONDS)
      .build()
    WorkManager.getInstance(context).enqueueUniqueWork("resumable-upload:$id", policy, request).result.get()
  }

  private fun notifyListeners() {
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
        UploadState.Queued, UploadState.Uploading, is UploadState.Waiting -> existing.copy(headers = fresh.headers)
        // Keeps the remote URL: if the server still has the partial upload, continue it.
        is UploadState.Failed, UploadState.Canceled ->
          existing.copy(headers = fresh.headers, state = UploadState.Queued)
      }
    }
  }
}
