package com.andirayka.upload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WatchdogTest {
  private fun record(state: UploadState, rescues: Int = 0, remoteUrl: String? = "http://localhost/files/1") = UploadRecord(
    id = "a", path = "/a", endpoint = "http://localhost/files", headers = emptyMap(), bytesTotal = 10,
    sourceModified = 0, createdAt = 0, updatedAt = 0, remoteUrl = remoteUrl, state = state, rescues = rescues,
  )

  @Test fun `every upload with work left is watched`() {
    for (state in listOf(UploadState.Queued, UploadState.Uploading, UploadState.Waiting("HTTP 503"), UploadState.Canceled)) {
      assertEquals(state.toString(), 30_000L, Watchdog.delayMs(listOf(record(state))))
    }
  }

  @Test fun `nothing is watched when no work is left`() {
    assertNull(Watchdog.delayMs(emptyList()))
    val done = listOf(
      record(UploadState.Completed),
      record(UploadState.Failed("rejected", "HTTP 401")),
      record(UploadState.Canceled, remoteUrl = null),
    )
    assertNull(Watchdog.delayMs(done))
  }

  @Test fun `without progress the delay doubles and then the alarms end`() {
    val delays = (0..Watchdog.MAX_RESCUES).map { Watchdog.delayMs(listOf(record(UploadState.Uploading, rescues = it))) }
    assertEquals(listOf<Long?>(30_000, 60_000, 120_000, 240_000, 480_000, 960_000, null), delays)
  }

  @Test fun `a stuck upload does not slow down the rescue of a healthy one`() {
    val records = listOf(record(UploadState.Waiting("HTTP 503"), rescues = 5), record(UploadState.Uploading))
    assertEquals(30_000L, Watchdog.delayMs(records))
  }
}
