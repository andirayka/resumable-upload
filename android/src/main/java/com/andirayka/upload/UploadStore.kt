package com.andirayka.upload

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import org.json.JSONObject

/**
 * One small JSON file per upload. Every write goes to a temporary file, is synced, and then
 * replaces the old file, so a process that dies mid-write leaves the previous record intact.
 */
class UploadStore(
  private val dir: File,
  private val now: () -> Long = System::currentTimeMillis,
  private val onChange: () -> Unit = {},
) {
  private val records = HashMap<String, UploadRecord>()

  init {
    dir.mkdirs()
    dir.listFiles { file -> file.extension == "json" }.orEmpty().forEach { file ->
      val saved = UploadRecord.fromJson(JSONObject(file.readText()))
      when {
        saved.state.isFinished && now() - saved.updatedAt > KEEP_FINISHED_MS -> file.delete()
        // Nothing can be uploading yet: this process has only just started.
        saved.state == UploadState.Uploading -> records[saved.id] = saved.copy(state = UploadState.Queued)
        else -> records[saved.id] = saved
      }
    }
  }

  @Synchronized
  fun get(id: String): UploadRecord? = records[id]

  @Synchronized
  fun list(): List<UploadRecord> = records.values.sortedBy { it.createdAt }

  /** Reads and writes under one lock, so a cancel and a finishing upload cannot overwrite each other. */
  fun upsert(id: String, change: (UploadRecord?) -> UploadRecord): UploadRecord {
    val next = synchronized(this) {
      val current = records[id]
      val changed = change(current)
      if (changed == current) return changed
      changed.copy(updatedAt = now()).also {
        write(it)
        records[id] = it
      }
    }
    onChange()
    return next
  }

  /** Applies [change] only while the upload is still wanted. Returns null if it was canceled or finished. */
  fun updateActive(id: String, change: (UploadRecord) -> UploadRecord): UploadRecord? {
    val next = upsert(id) { current ->
      checkNotNull(current) { "Unknown upload $id" }
      if (current.state.isFinished) current else change(current)
    }
    return next.takeUnless { it.state.isFinished }
  }

  private fun write(record: UploadRecord) {
    val temporary = File(dir, "${record.id}.tmp")
    FileOutputStream(temporary).use {
      it.write(record.toJson().toString().toByteArray())
      it.fd.sync()
    }
    if (!temporary.renameTo(File(dir, "${record.id}.json"))) throw IOException("Could not save upload ${record.id}")
  }

  companion object {
    const val KEEP_FINISHED_MS = 7L * 24 * 60 * 60 * 1000
  }
}
