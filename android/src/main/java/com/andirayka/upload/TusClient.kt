package com.andirayka.upload

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.ProtocolException
import java.net.UnknownServiceException
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.buffer
import okio.source

/** The server refused, and asking again would not help. */
class TusRejected(message: String) : Exception(message)

/** The server no longer knows this upload, for example because it expired. */
class TusGone : Exception("The server no longer has this upload")

/**
 * The part of tus 1.0.0 this library needs: core, creation and termination.
 * Any plain IOException means "try again later".
 */
class TusClient(
  private val http: OkHttpClient,
  endpoint: String,
  private val headers: Map<String, String>,
) {
  private val endpoint = endpoint.toHttpUrl()
  @Volatile private var canceled = false
  @Volatile private var call: Call? = null

  /** Aborts the running request and every later one. Safe to call from another thread. */
  fun cancel() {
    canceled = true
    call?.cancel()
  }

  fun create(length: Long): String {
    val request = request(endpoint).header("Upload-Length", length.toString()).post(EmptyBody)
    return send(request) { response ->
      expect(response, 201)
      val location = response.header("Location") ?: throw TusRejected("The server sent no Location header")
      endpoint.resolve(location)?.toString() ?: throw TusRejected("Invalid Location header: $location")
    }
  }

  /** How many bytes the server has stored. This is the only offset we trust after a failure. */
  fun offset(remoteUrl: String): Long = send(request(remoteUrl.toHttpUrl()).head()) { response ->
    expectUpload(response, 200, 204)
    uploadOffset(response)
  }

  /** Sends one chunk and returns the offset the server confirmed. */
  fun append(remoteUrl: String, file: File, offset: Long, length: Long): Long {
    val request = request(remoteUrl.toHttpUrl())
      .header("Upload-Offset", offset.toString())
      .patch(FileRange(file, offset, length))
    return send(request) { response ->
      expectUpload(response, 204)
      uploadOffset(response).also {
        if (it <= offset || it > offset + length) throw ProtocolException("Sent $length bytes at $offset, server says $it")
      }
    }
  }

  fun terminate(remoteUrl: String) = send(request(remoteUrl.toHttpUrl()).delete()) { expectUpload(it, 204) }

  private fun request(url: HttpUrl) = Request.Builder().url(url).header("Tus-Resumable", "1.0.0").apply {
    // The server chooses the upload URL. Do not hand the caller's token to another origin.
    val sameOrigin = url.scheme == endpoint.scheme && url.host == endpoint.host && url.port == endpoint.port
    if (sameOrigin) headers.forEach { (name, value) -> header(name, value) }
  }

  private fun <T> send(request: Request.Builder, read: (Response) -> T): T {
    val next = http.newCall(request.build())
    call = next
    if (canceled) next.cancel()
    try {
      return next.execute().use(read)
    } catch (error: UnknownServiceException) {
      // Android blocks plain http unless the app allows it. Waiting does not change that.
      throw TusRejected(error.message ?: "The network security policy blocked the request")
    }
  }

  private fun expectUpload(response: Response, vararg codes: Int) {
    if (response.code == 404 || response.code == 410) throw TusGone()
    expect(response, *codes)
  }

  private fun expect(response: Response, vararg codes: Int) {
    val code = response.code
    if (code in codes) return
    val message = "${response.request.method} answered HTTP $code"
    if (code >= 500 || code in RETRYABLE) throw IOException(message)
    throw TusRejected(message)
  }

  private fun uploadOffset(response: Response) = response.header("Upload-Offset")?.toLongOrNull()
    ?: throw ProtocolException("The server sent no valid Upload-Offset header")

  // OkHttp silently repeats a request when a reused connection breaks. isOneShot turns that off once
  // sending has started: a repeated POST would create a second upload, and a repeated PATCH would use
  // an offset that may be old. The engine asks for the offset and decides.

  private object EmptyBody : RequestBody() {
    override fun contentType() = null
    override fun contentLength() = 0L
    override fun isOneShot() = true
    override fun writeTo(sink: BufferedSink) = Unit
  }

  private class FileRange(val file: File, val offset: Long, val length: Long) : RequestBody() {
    override fun contentType() = "application/offset+octet-stream".toMediaType()
    override fun contentLength() = length
    override fun isOneShot() = true
    override fun writeTo(sink: BufferedSink) {
      FileInputStream(file).use { input ->
        input.channel.position(offset)
        sink.write(input.source().buffer(), length)
      }
    }
  }

  private companion object {
    /** Timeout, offset conflict, locked, too early, too many requests. */
    val RETRYABLE = setOf(408, 409, 423, 425, 429)
  }
}
