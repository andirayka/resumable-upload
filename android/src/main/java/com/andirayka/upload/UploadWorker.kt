package com.andirayka.upload

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters

class UploadWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
  @Volatile private var engine: UploadEngine? = null

  override fun doWork(): Result {
    val uploads = Uploads.get(applicationContext)
    val id = inputData.getString(ID) ?: return Result.failure()
    return uploads.withLock(id) {
      val record = uploads.store.get(id) ?: return@withLock Result.success()
      val current = UploadEngine(uploads.store, TusClient(uploads.http, record.endpoint, record.headers))
      engine = current
      if (isStopped) current.stop()
      when (current.run(id)) {
        UploadEngine.Outcome.DONE -> Result.success()
        UploadEngine.Outcome.RETRY_LATER, UploadEngine.Outcome.STOPPED -> Result.retry()
      }
    }
  }

  override fun onStopped() {
    engine?.stop()
  }

  companion object {
    const val ID = "id"
  }
}
