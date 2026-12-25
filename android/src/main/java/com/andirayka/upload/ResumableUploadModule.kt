package com.andirayka.upload

import expo.modules.kotlin.exception.CodedException
import expo.modules.kotlin.exception.Exceptions
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import expo.modules.kotlin.records.Field
import expo.modules.kotlin.records.Record
import java.io.File
import java.net.URI
import kotlin.concurrent.thread
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class StartOptions : Record {
  @Field val fileUri: String = ""
  @Field val endpoint: String = ""
  @Field val headers: Map<String, String> = emptyMap()
}

class InvalidSourceException(uri: String) :
  CodedException("ERR_INVALID_SOURCE", "Expected a file:// URI of an existing file, got: $uri", null)

class InvalidEndpointException(endpoint: String) :
  CodedException("ERR_INVALID_ENDPOINT", "Expected an http(s) URL, got: $endpoint", null)

class ResumableUploadModule : Module() {
  private val uploads by lazy {
    Uploads.get(appContext.reactContext ?: throw Exceptions.ReactContextLost())
  }

  private val listener: (List<UploadRecord>) -> Unit = { records ->
    sendEvent("onChange", mapOf("uploads" to records.map { it.toJs() }))
  }

  override fun definition() = ModuleDefinition {
    Name("ResumableUpload")
    Events("onChange")

    // Off the main thread, because it waits for WorkManager's database.
    OnCreate { thread { uploads.resumePending() } }

    AsyncFunction("start") { options: StartOptions ->
      if (options.endpoint.toHttpUrlOrNull() == null) throw InvalidEndpointException(options.endpoint)
      uploads.start(sourceFile(options.fileUri), options.endpoint, options.headers).toJs()
    }
    AsyncFunction("cancel") { id: String -> uploads.cancel(id) }
    AsyncFunction("list") { uploads.store.list().map { it.toJs() } }

    OnStartObserving("onChange") { uploads.listeners.add(listener) }
    OnStopObserving("onChange") { uploads.listeners.remove(listener) }
    OnDestroy { uploads.listeners.remove(listener) }
  }

  private fun sourceFile(uri: String): File {
    val file = runCatching { File(URI(uri)).canonicalFile }.getOrNull()
    if (file == null || !file.isFile) throw InvalidSourceException(uri)
    return file
  }
}
