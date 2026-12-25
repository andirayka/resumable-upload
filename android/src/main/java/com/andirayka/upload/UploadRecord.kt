package com.andirayka.upload

import java.io.File
import java.security.MessageDigest
import org.json.JSONObject

/** Mirrors the TypeScript union in src/types.ts. */
sealed interface UploadState {
  /** Accepted, and waiting for WorkManager to run it. */
  data object Queued : UploadState
  data object Uploading : UploadState
  /** The last attempt failed in a way that can heal. Another attempt is scheduled. */
  data class Waiting(val message: String) : UploadState
  data object Completed : UploadState
  data class Failed(val code: String, val message: String) : UploadState
  data object Canceled : UploadState

  val isFinished get() = this is Completed || this is Failed || this is Canceled
}

data class UploadRecord(
  val id: String,
  val path: String,
  val endpoint: String,
  val headers: Map<String, String>,
  val bytesTotal: Long,
  val sourceModified: Long,
  val createdAt: Long,
  val updatedAt: Long,
  /** The upload resource the server created for us. Null until the server answered. */
  val remoteUrl: String? = null,
  /** For display. A new run always asks the server for the offset instead of trusting this. */
  val bytesConfirmed: Long = 0,
  val state: UploadState = UploadState.Queued,
  /** How often the watchdog had to step in since the server last confirmed new bytes. */
  val rescues: Int = 0,
) {
  /** A canceled upload is not done until its partial file is deleted on the server. */
  val hasWorkLeft get() = if (state == UploadState.Canceled) remoteUrl != null else !state.isFinished

  fun sourceProblem(): UploadState.Failed? {
    val file = File(path)
    return when {
      !file.isFile -> UploadState.Failed("source_missing", "The file no longer exists: $path")
      file.length() != bytesTotal || file.lastModified() != sourceModified ->
        UploadState.Failed("source_changed", "The file changed after the upload started: $path")
      else -> null
    }
  }

  fun toJson() = JSONObject()
    .put("id", id)
    .put("path", path)
    .put("endpoint", endpoint)
    .put("headers", JSONObject(headers))
    .put("bytesTotal", bytesTotal)
    .put("sourceModified", sourceModified)
    .put("createdAt", createdAt)
    .put("updatedAt", updatedAt)
    .put("remoteUrl", remoteUrl)
    .put("bytesConfirmed", bytesConfirmed)
    .put("status", status)
    .put("code", (state as? UploadState.Failed)?.code)
    .put("message", message)
    .put("rescues", rescues)

  /** What JavaScript sees. Headers stay native because they usually hold a token. */
  fun toJs(): Map<String, Any?> = buildMap {
    put("id", id)
    put("fileUri", File(path).toURI().toString().replaceFirst("file:/", "file:///"))
    put("endpoint", endpoint)
    put("bytesTotal", bytesTotal.toDouble())
    put("bytesConfirmed", bytesConfirmed.toDouble())
    put("status", status)
    when (state) {
      is UploadState.Waiting -> put("message", state.message)
      is UploadState.Failed -> {
        put("code", state.code)
        put("message", state.message)
      }
      is UploadState.Completed -> put("uploadUrl", remoteUrl)
      else -> Unit
    }
  }

  private val status get() = when (state) {
    UploadState.Queued -> "queued"
    UploadState.Uploading -> "uploading"
    is UploadState.Waiting -> "waiting"
    UploadState.Completed -> "completed"
    is UploadState.Failed -> "failed"
    UploadState.Canceled -> "canceled"
  }

  private val message get() = when (state) {
    is UploadState.Waiting -> state.message
    is UploadState.Failed -> state.message
    else -> null
  }

  companion object {
    fun forSource(file: File, endpoint: String, headers: Map<String, String>, now: Long) = UploadRecord(
      id = idFor(file, endpoint),
      path = file.path,
      endpoint = endpoint,
      headers = headers,
      bytesTotal = file.length(),
      sourceModified = file.lastModified(),
      createdAt = now,
      updatedAt = now,
    )

    /** The same unchanged file and endpoint always give the same id. This is what makes start idempotent. */
    private fun idFor(file: File, endpoint: String): String {
      val key = listOf(file.path, file.length(), file.lastModified(), endpoint).joinToString("\n")
      return MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        .take(16).joinToString("") { "%02x".format(it) }
    }

    fun fromJson(json: JSONObject): UploadRecord {
      val headers = json.getJSONObject("headers")
      return UploadRecord(
        id = json.getString("id"),
        path = json.getString("path"),
        endpoint = json.getString("endpoint"),
        headers = headers.keys().asSequence().associateWith { headers.getString(it) },
        bytesTotal = json.getLong("bytesTotal"),
        sourceModified = json.getLong("sourceModified"),
        createdAt = json.getLong("createdAt"),
        updatedAt = json.getLong("updatedAt"),
        remoteUrl = if (json.has("remoteUrl")) json.getString("remoteUrl") else null,
        bytesConfirmed = json.getLong("bytesConfirmed"),
        state = when (val status = json.getString("status")) {
          "queued" -> UploadState.Queued
          "uploading" -> UploadState.Uploading
          "waiting" -> UploadState.Waiting(json.getString("message"))
          "completed" -> UploadState.Completed
          "failed" -> UploadState.Failed(json.getString("code"), json.getString("message"))
          "canceled" -> UploadState.Canceled
          else -> error("Unknown upload status: $status")
        },
        rescues = json.optInt("rescues"),
      )
    }
  }
}
