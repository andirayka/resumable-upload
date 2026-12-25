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

## 2. WorkManager, plus a watchdog alarm

WorkManager saves the scheduled work in its own database and asks Android's JobScheduler to run it. A
worker may run for about ten minutes. Then Android stops it, and the next run continues at the server's
offset. The app needs no notification and declares no foreground service type.

**The problem we found.** That was the whole design at first, and it was not enough. In 13 process deaths
on the emulator, 10 uploads resumed in 1.4 to 2.6 s and 3 did not resume. One was still stalled after
615 s, when we opened the app. All that time JobScheduler listed the job as `Ready: true`, with an empty
pending queue. Raw data: [stall-before-fix.txt](evidence/stall-before-fix.txt).

**The cause, as far as the evidence shows.** When the process dies, JobScheduler puts the job back in its
list (`onJobCompletedLocked` in the
[Android 16 source](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android16-release/apex/jobscheduler/service/java/com/android/server/job/JobSchedulerService.java)).
That code does not ask the scheduler to look at the list again. Something else has to, such as a network
callback that happens to arrive just after the death. In one stall the log shows that callback arriving
too early, while JobScheduler still held the old job. For the other two we have no such proof, so the
exact order of events there is an inference.

**The fix** (`Watchdog.kt`): while an upload has work left, one inexact alarm is pending, 30 s ahead. Every
saved change pushes it further away. A dead process pushes nothing, so the alarm fires and Android starts
a new process, where the work is scheduled again.

With it, 25 of 25 process deaths resumed. In 16 JobScheduler restarted the process, and the upload resumed
after 0.7 to 2.8 s. In the other 9 the alarm had to, after 51.6 to 52.4 s. That is 30 s plus the delay
Android may add to an inexact alarm. Raw data: [process-death-runs.tsv](evidence/process-death-runs.tsv).

- *It cannot add a second worker.* It reschedules the existing work under the same work id, and WorkManager
  ignores that while the work runs. The lock per upload is still there as a second barrier.
- *It does not wake the phone forever.* Each rescue without new bytes doubles the delay, from 30 s to
  16 min, and after six there is no alarm. New bytes or a new `startUpload` reset the count. After that,
  only WorkManager's own retries are left, so a stall can last again in that rare case.
- *It needs no permission.* The alarm is inexact, so it can fire late. During Doze it waits, as jobs do.

**Rejected** (from the source and the documentation, not from tests):
- *Expedited work:* a job that starts sooner, but it goes back into the list through the same code after a
  process death. It also has a quota.
- *Foreground service* (`dataSync`): makes a kill less likely but does not cover one. Run through
  WorkManager, it still depends on the same job. It also needs a notification and a Play Console
  declaration, and apps that target Android 15 get six hours per day.
- *User-initiated data transfer job:* also a JobScheduler job, with the same code after a process death.
  It needs Android 14, a notification, and a second code path for older versions. It is still the better
  choice for transfers of many minutes that the user watches, because it is exempt from job quotas. It
  would then need the watchdog too.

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
