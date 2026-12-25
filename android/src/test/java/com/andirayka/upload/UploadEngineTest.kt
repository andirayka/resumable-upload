package com.andirayka.upload

import com.andirayka.upload.UploadEngine.Outcome
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UploadEngineTest {
  @get:Rule val folder = TemporaryFolder()
  private val server = FakeTusServer()
  private val http = OkHttpClient()
  private lateinit var store: UploadStore
  private lateinit var source: File

  @Before fun setUp() {
    server.web.start()
    store = UploadStore(folder.newFolder("store"))
    source = folder.newFile("source.bin").apply { writeBytes(Random(1).nextBytes(25)) }
  }

  @After fun tearDown() = server.web.shutdown()

  private fun add(headers: Map<String, String> = emptyMap()): String {
    val record = UploadRecord.forSource(source, server.endpoint, headers, now = 1)
    store.upsert(record.id) { record }
    return record.id
  }

  private fun engine(id: String, retries: Int = 0) = store.get(id)!!.let {
    UploadEngine(store, TusClient(http, it.endpoint, it.headers), chunkSize = 10, retryDelaysMs = List(retries) { 1L })
  }

  private fun state(id: String) = store.get(id)!!.state

  private fun assertUploaded(id: String) {
    assertEquals(UploadState.Completed, state(id))
    assertEquals(source.length(), store.get(id)!!.bytesConfirmed)
    assertArrayEquals(source.readBytes(), server.only().bytes.toByteArray())
  }

  @Test fun `uploads in chunks and sends a short last chunk`() {
    val id = add()
    assertEquals(Outcome.DONE, engine(id).run(id))
    assertUploaded(id)
    assertEquals(listOf(0L, 10L, 20L), server.patchOffsets())
  }

  @Test fun `a file of exactly two chunks needs two requests`() {
    source.writeBytes(ByteArray(20) { it.toByte() })
    val id = add()
    engine(id).run(id)
    assertUploaded(id)
    assertEquals(listOf(0L, 10L), server.patchOffsets())
  }

  @Test fun `an empty file completes without sending a chunk`() {
    source.writeBytes(ByteArray(0))
    val id = add()
    engine(id).run(id)
    assertUploaded(id)
    assertEquals(emptyList<Long>(), server.patchOffsets())
  }

  @Test fun `a new process continues from the server offset, not from the saved one`() {
    val id = add()
    failPatchAt(10, storing = 4)
    assertEquals(Outcome.RETRY_LATER, engine(id).run(id))
    assertEquals(10L, store.get(id)!!.bytesConfirmed)
    assertEquals(14, server.only().bytes.size())

    server.intercept = { null }
    server.requests.clear()
    store = UploadStore(folder.root.resolve("store"))
    engine(id).run(id)

    assertUploaded(id)
    assertEquals(listOf(14L, 24L), server.patchOffsets())
    assertEquals("HEAD", server.methods().first())
  }

  @Test fun `a lost response to the last chunk still completes`() {
    val id = add()
    failPatchAt(20, storing = 5)
    engine(id, retries = 1).run(id)
    assertUploaded(id)
    assertEquals(listOf(0L, 10L, 20L), server.patchOffsets())
  }

  @Test fun `an outage leaves the upload waiting, then it recovers`() {
    val id = add()
    server.intercept = { MockResponse().setResponseCode(503) }
    assertEquals(Outcome.RETRY_LATER, engine(id, retries = 2).run(id))
    assertEquals(UploadState.Waiting("POST answered HTTP 503"), state(id))
    assertEquals(3, server.requests.size)

    server.intercept = { null }
    engine(id).run(id)
    assertUploaded(id)
  }

  @Test fun `progress resets the retry budget`() {
    val id = add()
    val failed = mutableSetOf<Long>()
    // Every chunk fails once. With one retry in total this could not finish.
    server.intercept = { request ->
      val offset = request.getHeader("Upload-Offset")?.toLong()
      if (offset != null && failed.add(offset)) MockResponse().setResponseCode(500) else null
    }
    assertEquals(Outcome.DONE, engine(id, retries = 1).run(id))
    assertUploaded(id)
  }

  @Test fun `only new bytes reset the rescue count`() {
    val id = add()
    store.upsert(id) { it!!.copy(rescues = 3) }
    server.intercept = { if (it.method == "PATCH") MockResponse().setResponseCode(503) else null }
    engine(id, retries = 1).run(id)
    assertEquals(3, store.get(id)!!.rescues)

    server.intercept = { null }
    engine(id).run(id)
    assertUploaded(id)
    assertEquals(0, store.get(id)!!.rescues)
  }

  @Test fun `an expired upload starts again from zero`() {
    val id = add()
    failPatchAt(10, storing = 0)
    engine(id).run(id)
    server.uploads.clear()
    server.intercept = { null }

    engine(id, retries = 1).run(id)
    assertUploaded(id)
  }

  @Test fun `a refused upload fails without a retry`() {
    val id = add()
    server.intercept = { MockResponse().setResponseCode(401) }
    assertEquals(Outcome.DONE, engine(id, retries = 3).run(id))
    assertEquals(UploadState.Failed("rejected", "POST answered HTTP 401"), state(id))
    assertEquals(1, server.requests.size)
  }

  @Test fun `a changed source fails instead of mixing two files`() {
    val id = add()
    failPatchAt(10, storing = 0)
    engine(id).run(id)
    source.appendBytes(byteArrayOf(1))
    server.intercept = { null }

    engine(id).run(id)
    assertEquals("source_changed", (state(id) as UploadState.Failed).code)
    assertEquals(10, server.only().bytes.size())
  }

  @Test fun `a missing source fails before anything is created`() {
    val id = add()
    source.delete()
    engine(id).run(id)
    assertEquals("source_missing", (state(id) as UploadState.Failed).code)
    assertEquals(emptyList<String>(), server.methods())
  }

  @Test fun `a server offset beyond the file fails`() {
    val id = add()
    server.intercept = { if (it.method == "HEAD") MockResponse().setHeader("Upload-Offset", 26) else null }
    engine(id).run(id)
    assertEquals("rejected", (state(id) as UploadState.Failed).code)
  }

  @Test fun `a canceled upload deletes the partial file on the server`() {
    val id = add()
    failPatchAt(10, storing = 3)
    engine(id).run(id)
    store.updateActive(id) { it.copy(state = UploadState.Canceled) }
    server.intercept = { null }

    assertEquals(Outcome.DONE, engine(id).run(id))
    assertEquals(0, server.uploads.size)
    assertEquals(UploadState.Canceled, state(id))
    assertNull(store.get(id)!!.remoteUrl)
  }

  @Test fun `a cancel during an outage deletes the partial file later`() {
    val id = add()
    failPatchAt(10, storing = 3)
    engine(id).run(id)
    store.updateActive(id) { it.copy(state = UploadState.Canceled) }
    server.intercept = { MockResponse().setResponseCode(503) }
    assertEquals(Outcome.RETRY_LATER, engine(id).run(id))
    assertEquals(UploadState.Canceled, state(id))

    server.intercept = { null }
    engine(id).run(id)
    assertEquals(0, server.uploads.size)
  }

  @Test fun `stop aborts a hanging request at once and leaves the upload queued`() {
    val id = add()
    val hanging = CountDownLatch(1)
    server.intercept = {
      if (it.method == "PATCH") {
        hanging.countDown()
        MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
      } else null
    }
    val engine = engine(id, retries = 3)
    var outcome: Outcome? = null
    val worker = thread { outcome = engine.run(id) }
    assertTrue(hanging.await(5, TimeUnit.SECONDS))
    engine.stop()
    worker.join(5_000)
    assertEquals(Outcome.STOPPED, outcome)
    assertEquals(UploadState.Queued, state(id))
  }

  @Test fun `headers go to the endpoint origin only`() {
    val id = add(headers = mapOf("Authorization" to "Bearer test"))
    engine(id).run(id)
    assertTrue(server.requests.all { it.getHeader("Authorization") == "Bearer test" })

    server.requests.clear()
    // Same server, but another host name is another origin.
    val elsewhere = "http://127.0.0.1:${server.web.port}/files/1"
    runCatching { TusClient(http, server.endpoint, mapOf("Authorization" to "Bearer test")).offset(elsewhere) }
    assertNull(server.requests.single().getHeader("Authorization"))
  }

  private fun failPatchAt(offset: Long, storing: Int) {
    server.intercept = { request ->
      if (request.method == "PATCH" && request.getHeader("Upload-Offset") == "$offset") {
        server.only().bytes.write(request.body.readByteArray(storing.toLong()))
        MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
      } else null
    }
  }
}
