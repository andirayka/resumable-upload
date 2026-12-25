# Decisions

## 1. The server's offset is the truth, not the one on the device

Every run starts with a `HEAD` request and continues from the `Upload-Offset` in the answer
(`UploadEngine.transfer`). The device also saves `bytesConfirmed`, but only to show it.

**Why:** a process can die after the server stored bytes and before the app heard about it. In the
process death test the server held almost a whole chunk that the device did not know about.

**Rejected:** resuming from the offset saved on the device. It would send bytes twice, and a tus server
answers that with `409 Conflict`. For the same reason, the request bodies are one-shot. By default
OkHttp quietly repeats a request when a reused connection breaks, and for a chunk that means sending
it with an offset that may already be old. A unit test found this.

## 2. WorkManager without a foreground service

WorkManager saves the scheduled work in its own database and asks Android's JobScheduler to run it, so
Android can start the process again without the user. A worker may run for about ten minutes. Then
Android stops it, and the next run continues at the server's offset.

**Why:** work that can stop and continue anywhere does not need a process that must stay alive. The app
needs no notification and declares no foreground service type.

**Rejected:**
- *Foreground service* (`dataSync`): needs a notification and a Play Console declaration, and apps that
  target Android 15 get six hours per day.
- *User-initiated data transfer job*: the better choice for a transfer of many minutes that the user
  watches. It is exempt from job quotas, but it needs Android 14, a notification, and a second code path
  for older versions. It would be the next step if uploads often take longer than ten minutes.

## 3. A subset of tus 1.0.0 instead of an own protocol

The client uses the core protocol plus the `creation` and `termination` extensions.

**Why:** the hard questions, such as who decides the offset and what a conflict means, already have
written answers, and production servers exist.

**Rejected:** S3 multipart uploads. They resume per part, not per byte, and need signed URLs from a
backend. Also rejected: the tus `checksum` extension. TLS already protects bytes in transit, and the
tests compare the SHA-256 of the whole file.

## 4. Expo Modules API instead of Nitro

**Why:** the API is four calls and one event, and a call happens a few times per upload. The Expo
Modules API gives typed arguments, coded errors and autolinking in about 60 lines of Kotlin, without
code generation. The upload itself never passes through JavaScript.

**Rejected:** Nitro. Its strength is very cheap synchronous calls, which this library does not make, and
it adds a code generation step and a runtime dependency. The cost of this choice: a bare React Native
app must install the `expo` package first.

## 5. One JSON file per upload, and start is idempotent

The upload id is a hash of path, size, modification time and endpoint. A second `startUpload` with the
same file finds the same record, and WorkManager's unique work keeps the running worker. Each record is
written to a temporary file, synced and renamed, so a crash leaves either the old or the new version.

**Why:** an app that crashed cannot know whether its start succeeded. It can now simply call it again.

**Rejected:** Room. It adds a dependency and an annotation processor to every app that installs the
library, to store a handful of small records that are always read together.
