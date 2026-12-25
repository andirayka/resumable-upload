package com.andirayka.upload

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UploadStoreTest {
  @get:Rule val folder = TemporaryFolder()
  private lateinit var dir: File
  private lateinit var source: File
  private var now = 1_000L

  @Before fun setUp() {
    dir = folder.newFolder("store")
    source = folder.newFile("source.bin").apply { writeText("hello") }
  }

  private fun open() = UploadStore(dir, now = { now })
  private fun record(headers: Map<String, String> = emptyMap(), endpoint: String = "http://localhost/files") =
    UploadRecord.forSource(source, endpoint, headers, now)

  private fun UploadStore.add(record: UploadRecord) = upsert(record.id) { record }

  @Test fun `every state survives a restart, except uploading which becomes queued`() {
    val states = listOf(
      UploadState.Queued to UploadState.Queued,
      UploadState.Uploading to UploadState.Queued,
      UploadState.Waiting("no network") to UploadState.Waiting("no network"),
      UploadState.Completed to UploadState.Completed,
      UploadState.Failed("rejected", "HTTP 401") to UploadState.Failed("rejected", "HTTP 401"),
      UploadState.Canceled to UploadState.Canceled,
    )
    for ((saved, loaded) in states) {
      val written = open().add(
        record(headers = mapOf("Authorization" to "Bearer \"x\"")).copy(remoteUrl = "http://localhost/files/1", bytesConfirmed = 3, state = saved, rescues = 2),
      )
      assertEquals(written.copy(state = loaded), open().get(written.id))
    }
  }

  @Test fun `a crash while writing keeps the previous record`() {
    val saved = open().add(record())
    File(dir, "${saved.id}.tmp").writeText("{\"id\":")
    assertEquals(listOf(saved), open().list())
  }

  @Test fun `finished uploads are forgotten after a week, active ones are not`() {
    val finished = open().add(record().copy(state = UploadState.Completed))
    val active = open().add(record(endpoint = "http://localhost/other"))
    now += UploadStore.KEEP_FINISHED_MS
    assertEquals(2, open().list().size)
    now += 1
    assertEquals(listOf(active.id), open().list().map { it.id })
    assertFalse(File(dir, "${finished.id}.json").exists())
  }

  @Test fun `updateActive never revives a finished upload`() {
    val store = open()
    val id = store.add(record().copy(state = UploadState.Canceled)).id
    assertNull(store.updateActive(id) { it.copy(state = UploadState.Uploading) })
    assertEquals(UploadState.Canceled, store.get(id)!!.state)
  }

  @Test fun `the id depends on the content version and the endpoint`() {
    val original = record()
    assertEquals(original.id, record(headers = mapOf("a" to "b")).id)
    assertNotEquals(original.id, record(endpoint = "http://localhost/other").id)
    source.appendText("!")
    assertNotEquals(original.id, record().id)
  }

  @Test fun `a repeated start keeps progress and takes the new headers`() {
    val fresh = record(headers = mapOf("Authorization" to "new"))
    val old = record(headers = mapOf("Authorization" to "old")).copy(remoteUrl = "http://localhost/files/1", bytesConfirmed = 3, rescues = 6)

    assertEquals(fresh, Uploads.restart(null, fresh))
    val running = old.copy(state = UploadState.Uploading)
    assertEquals(running.copy(headers = fresh.headers, rescues = 0), Uploads.restart(running, fresh))
    val done = old.copy(state = UploadState.Completed)
    assertEquals(done, Uploads.restart(done, fresh))
    for (state in listOf(UploadState.Canceled, UploadState.Failed("rejected", "HTTP 401"))) {
      assertEquals(old.copy(headers = fresh.headers, state = UploadState.Queued, rescues = 0), Uploads.restart(old.copy(state = state), fresh))
    }
  }

  @Test fun `headers are not sent to JavaScript`() {
    val js = record(headers = mapOf("Authorization" to "secret")).toJs()
    assertFalse(js.toString().contains("secret"))
    assertEquals("file://${source.path}", js["fileUri"])
  }
}
