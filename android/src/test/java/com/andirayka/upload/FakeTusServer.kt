package com.andirayka.upload

import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest

/** Stores bytes in memory. [intercept] can break a request, after storing part of it if it wants. */
class FakeTusServer : Dispatcher() {
  class Upload(val length: Long) { val bytes = ByteArrayOutputStream() }

  val web = MockWebServer().also { it.dispatcher = this }
  val uploads = LinkedHashMap<String, Upload>()
  val requests = CopyOnWriteArrayList<RecordedRequest>()
  var intercept: (RecordedRequest) -> MockResponse? = { null }

  val endpoint get() = web.url("/files").toString()
  fun only() = uploads.values.single()
  fun methods() = requests.map { it.method }
  fun patchOffsets() = requests.filter { it.method == "PATCH" }.map { it.getHeader("Upload-Offset")!!.toLong() }

  override fun dispatch(request: RecordedRequest): MockResponse {
    requests += request
    intercept(request)?.let { return it }
    val path = request.path!!
    if (request.method == "POST") {
      val created = "/files/${requests.size}"
      uploads[created] = Upload(request.getHeader("Upload-Length")!!.toLong())
      return MockResponse().setResponseCode(201).setHeader("Location", created)
    }
    val upload = uploads[path] ?: return MockResponse().setResponseCode(404)
    return when (request.method) {
      "HEAD" -> MockResponse().setHeader("Upload-Offset", upload.bytes.size())
      "PATCH" -> {
        if (request.getHeader("Upload-Offset") != upload.bytes.size().toString()) MockResponse().setResponseCode(409)
        else {
          upload.bytes.write(request.body.readByteArray())
          MockResponse().setResponseCode(204).setHeader("Upload-Offset", upload.bytes.size())
        }
      }
      "DELETE" -> {
        uploads.remove(path)
        MockResponse().setResponseCode(204)
      }
      else -> MockResponse().setResponseCode(405)
    }
  }
}
