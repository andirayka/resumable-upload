# resumable-upload

A large upload in React Native usually lives in the app's process, so when Android ends that process the
upload is lost and starts again from zero. This Android library uploads in chunks from native code,
survives the process, and continues from the last byte the server confirmed.

| Uploading | Server is down | After the process was killed |
| --- | --- | --- |
| ![Uploading, 31 percent](docs/images/uploading.png) | ![Waiting to retry](docs/images/waiting.png) | ![Completed](docs/images/completed.png) |

Android only. On iOS every function throws `@andirayka/resumable-upload supports Android only`.

## Install

The package is not on npm. Install it from GitHub in an app that uses Expo SDK 58 or later:

```bash
npm install github:andirayka/resumable-upload
npx expo prebuild --platform android
```

It contains native code, so it needs a development build and does not run in Expo Go. A bare React Native
app must [install the `expo` package](https://docs.expo.dev/bare/installing-expo-modules/) first.

## Use

```ts
import { cancelUpload, listUploads, observeUploads, startUpload } from '@andirayka/resumable-upload';

const upload = await startUpload({
  fileUri: 'file:///data/user/0/com.example/files/video.mp4',
  endpoint: 'https://example.com/files',        // a tus 1.0.0 creation URL
  headers: { Authorization: 'Bearer …' },       // optional
});

const stop = observeUploads((uploads) => {
  for (const item of uploads) {
    if (item.status === 'completed') console.log(item.uploadUrl);
    if (item.status === 'failed') console.log(item.code, item.message);
  }
});

await cancelUpload(upload.id);
```

| Function | What it does |
| --- | --- |
| `startUpload(options)` | Resolves with the upload once it is saved on the device. Calling it again with the same unchanged file and endpoint returns the existing upload and takes the new headers. A failed or canceled one starts again. |
| `cancelUpload(id)` | Stops the upload and deletes the partial file on the server, later if there is no network now. |
| `listUploads()` | Unfinished uploads, plus those that finished in the last seven days. |
| `observeUploads(listener)` | Calls the listener with the current list and after every change. Returns an unsubscribe function. |

An `Upload` has `id`, `fileUri`, `endpoint`, `bytesTotal`, `bytesConfirmed` and a `status`:

| `status` | Extra fields | Meaning |
| --- | --- | --- |
| `queued` | | Saved. Android has not run it yet, for example because there is no network. |
| `uploading` | | Bytes are moving. |
| `waiting` | `message` | The last attempt failed. It retries by itself. |
| `completed` | `uploadUrl` | The server confirmed every byte. |
| `failed` | `code`, `message` | Retrying would not help. `source_missing`, `source_changed`, or `rejected` by the server. |
| `canceled` | | |

`startUpload` rejects with `ERR_INVALID_SOURCE` or `ERR_INVALID_ENDPOINT` for wrong input. It takes `file://`
URIs only: access to a `content://` URI can end with the process, so copy a picked file into the app first.

## How it works

```
JavaScript          Native (any process)                          Server

startUpload ──▶ save record (JSON file)
                enqueue unique work ──▶ WorkManager
                                            │ runs, also in a new process
                                            ▼
                                       UploadEngine
                                            │  POST    create (once)     ──▶ new upload
                                            │  HEAD    where are you?    ──▶ its offset
                                            │  PATCH   next 5 MiB        ──▶ store, confirm offset
                                            │  ... until offset = file size
observeUploads ◀── record changed ◀─────────┘

on a network error or 5xx:  wait 1, 2, 4, 8 s, then hand back to WorkManager (10 s backoff, doubling)
on process death:           Android runs the work again, and it starts with HEAD
```

The code is in [`android/src/main/java/com/andirayka/upload`](android/src/main/java/com/andirayka/upload):
`UploadEngine` holds the logic and has no Android dependency, `TusClient` speaks HTTP, `UploadStore` saves
records, and `Uploads` connects them to WorkManager. The reasons behind the design are in
[docs/decisions.md](docs/decisions.md).

The server must support [tus 1.0.0](https://tus.io/protocols/resumable-upload) with the `creation` and
`termination` extensions. [`server/server.mjs`](server/server.mjs) is a small one for this demo. It stores
real bytes on disk, but it is a local stand-in: no authentication, no expiry, no size limit.

## Run and verify

Needs Node 24 or later, JDK 17 and the Android SDK.

```bash
npm install && npm install --prefix example
npm run check             # types, the JavaScript API and the server
npm run verify:package    # packs, installs into a new app, typechecks, autolinks, bundles

cd example && npx expo prebuild --platform android --no-install && cd ..
npm run test:kotlin       # JVM unit tests of the upload logic

(cd example/android && ./gradlew :app:assembleRelease -PreactNativeArchitectures=arm64-v8a)
npm run verify:emulator   # the full failure and recovery run, about 5 minutes
```

`verify:emulator` needs one running emulator with an image that has root (any image without Google Play).
With several, set `DEVICE=emulator-5554`. It clears and uninstalls only the example app.

To try it by hand, run `BYTES_PER_SECOND=4194304 npm run server` and `adb reverse tcp:4102 tcp:4102`, then
open the app.

## Measured results

Raw output: [docs/evidence/emulator-run.txt](docs/evidence/emulator-run.txt). 25 December 2026, Android
emulator (sdk_gphone64_arm64), API 36, release APK, Expo 58.1.5, React Native 0.88.2, WorkManager 2.11.2,
OkHttp 4.9.2. A 64 MiB random file, 5 MiB chunks, a new file for every row. The server read at most
4 MiB/s, so the times say nothing about real transfer speed.

| Scenario | Result on the server |
| --- | --- |
| **Control:** plain `fetch`, process killed | The request broke at 30.56 MiB. Nothing followed in 45 s, and the reopened app knew nothing about it. |
| **Process killed** during an upload | A new process resumed at byte 31,391,744, 1.5 s after the kill, without opening the app. SHA-256 matches. |
| **Server killed** 1.12 MiB into a chunk | Resumed at byte 16,908,012 after the server came back. SHA-256 matches. |
| **Same file started** three times during the upload, and once after | One upload, each byte stored once. The last start sent no request. |
| **Cancel** | The partial file was deleted. Nothing followed in 15 s. |
| **Force-stop** in the background | Nothing for 60 s. Opening the app resumed at byte 22,683,440. SHA-256 matches. |

The SHA-256 of the source is computed on the device, and the other one from the file on the server.
`adb shell am kill` ends the app during the plain `fetch`, but not while the library uploads, because
Android protects a process with a running job. There the script sends SIGKILL to the process instead, and
checks that the app is not marked as force-stopped.

These are emulator results. They do not prove how a phone behaves.

## Known limits

- **Force-stop.** After a force-stop from Settings, Android runs nothing for the app until someone opens
  it. The upload then continues.
- **Long uploads.** Android stops a worker after about ten minutes and limits background jobs. The upload
  continues in later runs, but not without breaks. This was not tested here.
- **The file must stay unchanged.** If its size or modification time changes, the upload fails with
  `source_changed` instead of mixing two versions.
- **Tokens.** Headers are saved as plain text in the app's private storage, outside backups. If a token
  expires, the upload fails with `rejected`. Call `startUpload` again with a new one, and it continues.
- **Leftovers on the server.** If the process dies after the server created an upload and before the app
  saved its URL, an empty upload stays on the server. Production servers should expire unfinished uploads.
- **Plain HTTP** is blocked by Android in release builds unless the app allows it. The example does, to
  reach the local server.

### Not yet checked on a phone

On a phone there is no root, so the script cannot run there. By hand, with the server and `adb reverse` from above:

```bash
adb install example/android/app/build/outputs/apk/release/app-release.apk
# Start the upload, press Home, then swipe the app away from the recent apps.
tail -f server/data/events.jsonl    # look for a "head" and then a "patch" with an offset above 0
shasum -a 256 server/data/*.bin     # the hash of the stored file
```

Phone makers handle swiping differently, and some treat it like a force-stop. That is the point of this check.

## License

MIT
