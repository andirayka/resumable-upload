package com.andirayka.upload

import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Moves one upload towards the state its record asks for. Has no Android dependency. */
class UploadEngine(
  private val store: UploadStore,
  private val tus: TusClient,
  private val chunkSize: Long = CHUNK_SIZE,
  private val retryDelaysMs: List<Long> = RETRY_DELAYS_MS,
) {
  enum class Outcome { DONE, RETRY_LATER, STOPPED }

  private val stopped = CountDownLatch(1)
  private var failures = 0

  fun stop() {
    stopped.countDown()
    tus.cancel()
  }

  fun run(id: String): Outcome {
    while (true) {
      if (isStopped()) return stoppedOutcome(id)
      val record = store.get(id) ?: return Outcome.DONE
      val problem = try {
        when (record.state) {
          UploadState.Completed, is UploadState.Failed -> return Outcome.DONE
          UploadState.Canceled -> terminate(record)
          else -> transfer(record)
        }
        return if (isStopped()) stoppedOutcome(id) else Outcome.DONE
      } catch (error: TusRejected) {
        store.updateActive(id) { it.copy(state = UploadState.Failed("rejected", error.message!!)) }
        return Outcome.DONE
      } catch (error: TusGone) {
        store.updateActive(id) { it.copy(remoteUrl = null, bytesConfirmed = 0) }
        error
      } catch (error: IOException) {
        error
      }

      if (isStopped()) return stoppedOutcome(id)
      store.updateActive(id) { it.copy(state = UploadState.Waiting(problem.message ?: problem.toString())) }
      // A few quick attempts for a short glitch, then hand over to WorkManager so no thread sits waiting.
      val delay = retryDelaysMs.getOrNull(failures++) ?: return Outcome.RETRY_LATER
      stopped.await(delay, TimeUnit.MILLISECONDS)
    }
  }

  private fun transfer(record: UploadRecord) {
    val id = record.id
    val remoteUrl = record.remoteUrl ?: create(record) ?: return
    var offset = tus.offset(remoteUrl)
    while (true) {
      if (offset > record.bytesTotal) throw TusRejected("The server has more bytes than the file: $offset")
      // Completion comes first: once the server has every byte, the source file no longer matters.
      val next = when (offset) {
        record.bytesTotal -> UploadState.Completed
        else -> record.sourceProblem() ?: UploadState.Uploading
      }
      store.updateActive(id) {
        it.copy(bytesConfirmed = offset, state = next, rescues = if (offset > it.bytesConfirmed) 0 else it.rescues)
      } ?: return
      offset = tus.append(remoteUrl, File(record.path), offset, minOf(chunkSize, record.bytesTotal - offset))
      failures = 0
    }
  }

  private fun create(record: UploadRecord): String? {
    record.sourceProblem()?.let { problem ->
      store.updateActive(record.id) { it.copy(state = problem) }
      return null
    }
    val remoteUrl = tus.create(record.bytesTotal)
    // Saved even if the upload was canceled meanwhile, so that the cancel can delete it.
    store.upsert(record.id) { it!!.copy(remoteUrl = remoteUrl) }
    return remoteUrl
  }

  private fun terminate(record: UploadRecord) {
    val remoteUrl = record.remoteUrl ?: return
    try {
      tus.terminate(remoteUrl)
    } catch (_: TusGone) {
      // Already deleted.
    }
    store.upsert(record.id) { if (it!!.remoteUrl == remoteUrl) it.copy(remoteUrl = null) else it }
  }

  private fun isStopped() = stopped.count == 0L

  private fun stoppedOutcome(id: String): Outcome {
    if (store.get(id) != null) store.updateActive(id) { it.copy(state = UploadState.Queued) }
    return Outcome.STOPPED
  }

  companion object {
    const val CHUNK_SIZE = 5L * 1024 * 1024
    val RETRY_DELAYS_MS = listOf(1_000L, 2_000L, 4_000L, 8_000L)
  }
}
