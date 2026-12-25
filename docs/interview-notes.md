# Interview notes

**1. What happens, step by step, when Android kills the process during a chunk?**
The socket closes and the server keeps the bytes it already read. JobScheduler lives in the system, sees
the job die, and starts a new process for it. WorkManager runs `UploadWorker`, the engine asks the server
for its offset with `HEAD`, and sends the rest. React Native never has to load.
See `UploadEngine.kt` and the PROCESS DEATH part of `docs/evidence/emulator-run.txt`.

**2. Why not resume from the progress you saved on the device?**
It can be behind the server, because the confirmation got lost with the process. I broke this on purpose
once, and three unit tests failed: `docs/evidence/deliberate-break.txt`.

**3. How do you stop two uploads of the same file?**
Three layers. The id is a hash of the file version and endpoint, so both starts find the same record
(`UploadRecord.idFor`). WorkManager keeps one unique work per id (`Uploads.enqueue`). A lock per id covers
the moment when a replaced worker is still stopping (`UploadWorker.doWork`).

**4. What if the user cancels while offline?**
The record says canceled at once, and a new worker replaces the old one. It sees the canceled record and
sends `DELETE` when there is a network, with the same retries. See `UploadEngine.terminate`.

**5. Does it survive a force-stop?**
Not by itself, and that is Android's design: a force-stopped app gets no jobs until someone opens it. Then
the upload continues. In my emulator runs there was one surprise: when the app was still on the screen,
JobScheduler started it again right after `am force-stop`. I do not rely on that.
See `docs/evidence/force-stop-probe.txt`.

**6. `am kill` is the usual way to test process death. Why does your script use `kill -9`?**
`am kill` only ends processes that Android considers safe to kill, and one with a running job is not. In
the emulator run it ended the app during the plain `fetch`, but not during the library's upload. The script
tries `am kill` first, then sends SIGKILL, and checks that the app is not marked as force-stopped.

**7. What would you change for uploads of several gigabytes?**
A worker is stopped after about ten minutes, and Android limits background jobs. Resuming makes that safe
but slow. I would add user-initiated data transfer jobs on Android 14 and later. See decision 2.

**8. What is not proven here?**
Real phones, real mobile networks, long uploads that pass the ten-minute limit, and other tus servers. The
server is a small local stand-in without authentication. iOS has no implementation and throws a clear error
(`src/client.ts`).
