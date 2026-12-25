# Interview notes

**1. What happens, step by step, when Android kills the process during a chunk?**
The socket closes and the server keeps the bytes it already read. JobScheduler lives in the system, sees
the job die, and usually starts a new process for it. If it does not, the watchdog alarm does (question 4).
WorkManager runs `UploadWorker`, the engine asks the server
for its offset with `HEAD`, and sends the rest. React Native never has to load.
See `UploadEngine.kt` and the PROCESS DEATH part of `docs/evidence/emulator-run.txt`.

**2. Why not resume from the progress you saved on the device?**
It can be behind the server, because the confirmation got lost with the process. I broke this on purpose
once, and three unit tests failed: `docs/evidence/deliberate-break.txt`.

**3. How do you stop two uploads of the same file?**
Three layers. The id is a hash of the file version and endpoint, so both starts find the same record
(`UploadRecord.idFor`). WorkManager keeps one unique work per id (`Uploads.enqueue`). A lock per id covers
the moment when a replaced worker is still stopping (`UploadWorker.doWork`).

**4. What was the hardest bug?**
My first version passed its process death test and was still not reliable. Repeating the test showed it: of 13
kills, 3 uploads did not resume. One was still stalled after more than 10 minutes, while `dumpsys jobscheduler`
said the job was ready. The Android source explains how that can happen. After a process death, JobScheduler
puts the job back in its list, but nothing in that code makes it look at the list again. It usually works
because some other event, such as a network callback, arrives just after.
I could not change Android, so I added a watchdog: one inexact alarm that a living process keeps pushing away.
Then I repeated the test 25 times. All resumed: 16 through JobScheduler in 0.7 to 2.8 s, and 9 through the alarm,
52.4 s at worst. So the bug still happens, and the library now recovers from it. The lesson: one green run
proves little about a race. What I cannot fully prove is the exact order of events in each stall.
See `Watchdog.kt`, decision 2, and `docs/evidence/stall-before-fix.txt`.

**5. Does it survive a force-stop?**
Not by itself, and that is Android's design: a force-stopped app gets no jobs until someone opens it. Then
the upload continues. In my emulator runs there was one surprise: when the app was still on the screen,
JobScheduler started it again right after `am force-stop`. I do not rely on that.
See `docs/evidence/force-stop-probe.txt`.

**6. `am kill` is the usual way to test process death. Why does your script use `kill -9`?**
`am kill` only ends processes that Android considers safe to kill, and one with a running job is not. On
the emulator it never ended the app during the library's upload, and only sometimes during the plain `fetch`. The script
tries `am kill` first, then sends SIGKILL, and checks that the app is not marked as force-stopped.

**7. What if the user cancels while offline?**
The record says canceled at once, and a new worker replaces the old one. It sees the canceled record and
sends `DELETE` when there is a network, with the same retries. See `UploadEngine.terminate`.

**8. What is not proven here?**
Real phones, real mobile networks, Doze, and other tus servers. Also uploads that pass the ten-minute limit of a
worker: resuming should make them safe but slow, and for several gigabytes I would add user-initiated data
transfer jobs (decision 2). I do not know how often phones have the stall. The server is a small local stand-in
without authentication. iOS has no implementation and throws a clear error (`src/client.ts`).
