// Proves the failure and recovery behaviour on an emulator with the release APK.
// Every assertion about bytes reads the server's files and event log, not the app's screen.
//
// Needs: a built release APK, and an emulator image with root (`su`), i.e. any image without Google Play.
// DEVICE selects the emulator. Without it, adb must see exactly one device.
//
//   verify-emulator.mjs                            every scenario once
//   verify-emulator.mjs cancel outage              only these
//   verify-emulator.mjs processDeath --repeat 5    adds 5 rows to docs/evidence/process-death-runs.tsv, good or bad
import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { once } from 'node:events';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';
import { parseArgs } from 'node:util';

import { sha256 } from '../server/server.mjs';

const ROOT = path.join(import.meta.dirname, '..');
const APK = path.join(ROOT, 'example/android/app/build/outputs/apk/release/app-release.apk');
const EVIDENCE = path.join(ROOT, 'docs/evidence');
const IMAGES = path.join(ROOT, 'docs/images');
const APP = 'com.andirayka.resumableupload';
const PORT = 4102;
const MIB = 1024 * 1024;
const FILE_BYTES = 64 * MIB;
const CHUNK = 5 * MIB;
const BYTES_PER_SECOND = 4 * MIB;

const device = process.env.DEVICE ? ['-s', process.env.DEVICE] : [];
const adb = (...args) => execFileSync('adb', [...device, ...args], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] });
const shell = (command) => adb('shell', command).trim();
const pid = () => shell(`pidof ${APP} || true`);

const lines = [];
function say(line = '') {
  console.log(line);
  lines.push(line);
}
const pass = (line) => say(`  PASS  ${line}`);
const note = (line) => say(`        ${line}`);
const inMib = (bytes) => `${(bytes / MIB).toFixed(2)} MiB`;

async function waitFor(what, check, timeoutMs = 60_000) {
  const end = Date.now() + timeoutMs;
  while (Date.now() < end) {
    const value = await check();
    if (value) return value;
    await sleep(100);
  }
  throw new Error(`Timed out after ${timeoutMs} ms: ${what}`);
}

// ---------- server
let server;
let dataDir;

async function startServer() {
  server = spawn(process.execPath, [path.join(ROOT, 'server/index.mjs')], {
    env: { ...process.env, PORT: String(PORT), DATA_DIR: dataDir, BYTES_PER_SECOND: String(BYTES_PER_SECOND) },
    stdio: ['ignore', 'pipe', 'inherit'],
  });
  await Promise.race([
    once(server.stdout, 'data'),
    once(server, 'exit').then(() => assert.fail(`The server did not start. Is port ${PORT} in use?`)),
  ]);
}
async function killServer() {
  if (!server || server.exitCode !== null || server.signalCode) return;
  server.kill('SIGKILL');
  await once(server, 'exit');
}
const removeData = () => dataDir && fs.rmSync(dataDir, { recursive: true, force: true });
function events(type) {
  const file = path.join(dataDir, 'events.jsonl');
  if (!fs.existsSync(file)) return [];
  const all = fs.readFileSync(file, 'utf8').split('\n').filter(Boolean).map((line) => JSON.parse(line));
  return type ? all.filter(({ event }) => event === type) : all;
}
const bin = (id) => path.join(dataDir, `${id}.bin`);
const storedBytes = (id) => fs.statSync(bin(id)).size;
const totalReceived = () => events('patch_end').reduce((sum, { received }) => sum + received, 0);

// ---------- app
function screen() {
  // Fails while an animation runs. The caller polls.
  try {
    shell('uiautomator dump /sdcard/resumable-upload.xml');
    return adb('exec-out', 'cat', '/sdcard/resumable-upload.xml');
  } catch {
    return '';
  }
}
const seeText = (text, timeoutMs) => waitFor(`"${text}" on the screen`, () => screen().includes(`text="${text}"`), timeoutMs);
async function tap(testId) {
  const [, x1, y1, x2, y2] = await waitFor(`button ${testId}`, () =>
    new RegExp(`resource-id="${testId}"[^>]*bounds="\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]"`).exec(screen()),
  );
  shell(`input tap ${(Number(x1) + Number(x2)) / 2} ${(Number(y1) + Number(y2)) / 2}`);
}
function screenshot(name) {
  const png = execFileSync('adb', [...device, 'exec-out', 'screencap', '-p'], { maxBuffer: 64 * MIB });
  fs.writeFileSync(path.join(IMAGES, `${name}.png`), png);
}
const openApp = () => shell(`am start -W -n ${APP}/.MainActivity`);
const sourceSha = () => shell(`su 0 sha256sum /data/data/${APP}/files/sample.bin`).split(/\s/)[0];
/** What Android started the process for: WorkManager's job service, or the watchdog's broadcast. */
function startedBy(processId) {
  const line = shell('logcat -d -s ActivityManager:I').split('\n').findLast((text) => text.includes(`Start proc ${processId}:${APP}/`));
  if (line?.includes('SystemJobService')) return 'job';
  if (line?.includes('WatchdogReceiver')) return 'watchdog';
  return line ?? 'unknown';
}
/** The line below "Alarm{...}" names the receiver. Only pending alarms are printed in this form. */
const alarmPending = () => /Alarm\{[^\n]*\n\s*tag=\*walarm\*:[^\n]*WatchdogReceiver/.test(shell('dumpsys alarm'));
const fireWatchdog = () => shell(`su 0 am broadcast --user 0 -n ${APP}/com.andirayka.upload.WatchdogReceiver`);
const isStopped = () => /User 0:.*\bstopped=true/.test(shell(`dumpsys package ${APP}`));

/** A clean app, a new random file and an empty server. */
async function reset(name) {
  say(`\n${name}`);
  await killServer();
  removeData();
  shell(`pm clear ${APP}`);
  dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'resumable-upload-'));
  await startServer();
  openApp();
  await seeText('No upload');
}

async function startUpload(untilBytes) {
  await tap('start');
  const { id } = await waitFor('the server to create an upload', () => events('create')[0]);
  await waitFor(`${inMib(untilBytes)} on the server`, () => storedBytes(id) >= untilBytes);
  return id;
}

/** Ends the process the way the system does under memory pressure: no force-stop, no goodbye. */
async function killProcess() {
  const before = pid();
  assert.ok(before, 'the app should be running');
  shell('input keyevent KEYCODE_HOME');
  await sleep(1000);
  shell(`am kill ${APP}`);
  await sleep(500);
  let how = 'am kill';
  if (pid() === before) {
    shell(`su 0 kill -9 ${before}`);
    how = 'SIGKILL (am kill left the process alive)';
  }
  const killedAt = Date.now();
  await waitFor('the process to die', () => pid() !== before, 5000);
  assert.equal(isStopped(), false, 'the app must not be force-stopped');
  return { before, how, killedAt };
}

/** The server has the whole file, in one upload. */
async function assertStored(id) {
  await waitFor('all bytes on the server', () => storedBytes(id) === FILE_BYTES, 180_000);
  const [onDevice, onServer] = [sourceSha(), await sha256(bin(id))];
  assert.equal(onServer, onDevice);
  assert.equal(events('create').length, 1);
  pass(`SHA-256 matches: ${onServer}`);
}

/** Also counts the received bytes. A killed server cannot log its last chunk, so not for those scenarios. */
async function assertComplete(id) {
  await assertStored(id);
  await waitFor('the last request to end', () => totalReceived() === FILE_BYTES, 5000);
  pass(`one upload was created, and the server stored each byte once (${totalReceived()} bytes)`);
}

const scenarios = {
  async control() {
    await reset('CONTROL  A plain fetch upload dies with the process');
    await tap('plain');
    const { id } = await waitFor('the plain upload', () => events('plain')[0]);
    await waitFor('20 MiB', () => storedBytes(id) >= 20 * MIB);
    screenshot('plain-fetch');
    const { how } = await killProcess();
    note(`killed with ${how}`);
    const end = await waitFor('the request to break', () => events('plain_end')[0]);
    assert.equal(end.complete, false);
    pass(`the request broke after ${inMib(end.received)} of ${inMib(FILE_BYTES)}`);
    await sleep(45_000);
    assert.equal(events().length, 2);
    pass('no request reached the server in the next 45 s');
    openApp();
    await seeText('No upload');
    pass('the reopened app knows nothing about it');
  },

  async processDeath() {
    await reset('PROCESS DEATH  The upload resumes in a new process');
    const id = await startUpload(20 * MIB);
    screenshot('uploading');
    const { before, how, killedAt } = await killProcess();
    note(`killed pid ${before} with ${how}`);
    const head = await waitFor('a new offset request', () => events('head').find(({ time }) => time > killedAt), 300_000);
    const after = pid();
    const resumed = await waitFor('a resumed chunk', () => events('patch').find(({ time }) => time >= head.time));
    const last = events('patch_end').findLast(({ time }) => time <= head.time);
    note(`the server had ${head.offset} bytes (${inMib(head.offset)}), ${last.received} of them from the chunk that was running`);
    assert.ok(after && after !== before);
    assert.ok(resumed.offset > 0);
    assert.equal(resumed.offset, last.offset + last.received);
    const seconds = ((resumed.time - killedAt) / 1000).toFixed(1);
    const by = startedBy(after);
    pass(`pid ${after} resumed at byte ${resumed.offset}, ${seconds} s after the kill, started by the ${by}, without opening the app`);
    await assertComplete(id);
    openApp();
    await seeText('Completed');
    screenshot('completed');
    pass('the reopened app shows Completed');
    return { seconds, by, offset: resumed.offset };
  },

  async watchdogLimits() {
    await reset('WATCHDOG  The alarm never adds a second worker, and it gives up');
    const id = await startUpload(6 * MIB);
    assert.equal(alarmPending(), true);
    pass('an alarm is pending while the upload runs');
    fireWatchdog();
    fireWatchdog();
    await sleep(2000);
    assert.ok(storedBytes(id) < FILE_BYTES);
    assert.equal(events('head').length, 1);
    assert.equal(events('conflict').length, 0);
    pass('two alarms during the upload changed nothing (one offset request, no conflict)');

    await killServer();
    await seeText('Waiting to retry');
    await killProcess();
    // Only an alarm that finds no worker running counts as a rescue, so this takes a few of them.
    let alarms = 0;
    await waitFor('the watchdog to give up', async () => {
      if (!alarmPending()) return true;
      fireWatchdog();
      alarms += 1;
      await sleep(5000);
    }, 240_000);
    const { rescues } = JSON.parse(shell(`su 0 sh -c 'cat /data/data/${APP}/no_backup/resumable-upload/*.json'`));
    assert.equal(rescues, 6);
    pass(`with the server down, no alarm was left after ${rescues} rescues without progress (${alarms} alarms sent by this script)`);
    await startServer();
    await assertStored(id);
    await waitFor('the alarm to go away', () => !alarmPending(), 5000);
    pass('WorkManager still finished the upload, and no alarm is left');
  },

  async outage() {
    await reset('OUTAGE  The server dies in the middle of a chunk');
    const id = await startUpload(16 * MIB);
    await killServer();
    const atKill = storedBytes(id);
    assert.notEqual(atKill % CHUNK, 0);
    await assert.rejects(fetch(`http://127.0.0.1:${PORT}/files`), (error) => error.cause.code === 'ECONNREFUSED');
    pass(`the server is down (ECONNREFUSED) with ${atKill} bytes, ${atKill % CHUNK} bytes into a chunk`);
    await seeText('Waiting to retry');
    screenshot('waiting');
    pass('the app shows Waiting to retry');
    await sleep(5000);
    const requestsBefore = events().length;
    await startServer();
    const head = await waitFor('a request after the restart', () => events()[requestsBefore], 120_000);
    const patch = await waitFor('a resumed chunk', () => events().slice(requestsBefore).find(({ event }) => event === 'patch'));
    assert.equal(head.event, 'head');
    assert.equal(patch.offset, atKill);
    pass(`the app asked for the offset and resumed at byte ${patch.offset}`);
    await assertStored(id);
  },

  async duplicate() {
    await reset('DUPLICATE  Starting the same file again');
    const id = await startUpload(6 * MIB);
    await tap('start');
    await tap('start');
    assert.ok(storedBytes(id) < FILE_BYTES, 'the extra taps must land during the upload');
    pass(`two extra starts while uploading, at most ${inMib(storedBytes(id))} in`);
    await assertComplete(id);
    assert.equal(events('head').length, 1);
    pass('the running upload was not restarted (one offset request)');
    await seeText('Completed');
    const requests = events().length;
    await tap('start');
    await sleep(5000);
    assert.equal(events().length, requests);
    pass('a start after completion sent no request');
  },

  async cancel() {
    await reset('CANCEL  The upload stops and the partial file goes away');
    const id = await startUpload(16 * MIB);
    await tap('cancel');
    await waitFor('the delete', () => events('delete')[0]);
    assert.equal(fs.existsSync(bin(id)), false);
    pass(`the server deleted the partial file after ${inMib(totalReceived())}`);
    await waitFor('the alarm to go away', () => !alarmPending(), 5000);
    pass('no alarm is left');
    await seeText('Canceled');
    screenshot('canceled');
    const requests = events().length;
    await sleep(15_000);
    assert.equal(events().length, requests);
    pass('no request reached the server in the next 15 s');
  },

  async forceStop() {
    await reset('LIMIT  Force-stop blocks all work until the app is opened');
    const id = await startUpload(16 * MIB);
    // In the background first, as when a user opens Settings to do this. See docs/evidence/force-stop-probe.txt
    // for what happens when the app is still on the screen.
    shell('input keyevent KEYCODE_HOME');
    await sleep(1000);
    shell(`am force-stop ${APP}`);
    assert.equal(isStopped(), true);
    // The rest of the chunk may already be in a network buffer, so it can still end complete.
    await waitFor('the last chunk to end', () => events().at(-1).event === 'patch_end', 5000);
    const atStop = storedBytes(id);
    const requests = events().length;
    await sleep(60_000);
    assert.equal(events().length, requests);
    pass('after a force-stop, no request reached the server in 60 s');
    openApp();
    const resumed = await waitFor('a request', () => events().slice(requests).find(({ event }) => event === 'patch'), 60_000);
    assert.equal(resumed.offset, atStop);
    pass(`opening the app resumed at byte ${resumed.offset}`);
    await assertComplete(id);
  },
};

const { values, positionals: chosen } = parseArgs({ allowPositionals: true, options: { repeat: { type: 'string' } } });
const names = chosen.length ? chosen : Object.keys(scenarios);
const versions = (name) => JSON.parse(fs.readFileSync(path.join(ROOT, `example/node_modules/${name}/package.json`), 'utf8')).version;

/** One row per run, also for a run that fails, so that nothing can be left out by accident. */
async function repeatProcessDeath(times) {
  const file = path.join(EVIDENCE, 'process-death-runs.tsv');
  if (!fs.existsSync(file)) fs.writeFileSync(file, 'date\tapk\tresult\tresume_seconds\tstarted_by\toffset\n');
  const apk = (await sha256(APK)).slice(0, 12);
  let failures = 0;
  for (let i = 0; i < times; i++) {
    let row;
    try {
      const { seconds, by, offset } = await scenarios.processDeath();
      row = ['ok', seconds, by, offset];
    } catch (error) {
      say(`  FAIL  ${error.message}`);
      failures += 1;
      row = ['failed', '', error.message.split('\n')[0], ''];
    }
    fs.appendFileSync(file, [new Date().toISOString(), apk, ...row].join('\t') + '\n');
  }
  const rows = fs.readFileSync(file, 'utf8').trim().split('\n').slice(1).map((line) => line.split('\t')).filter((row) => row[1] === apk);
  for (const by of new Set(rows.map((row) => row[4]))) {
    const times = rows.filter((row) => row[4] === by).map((row) => Number(row[3])).sort((a, b) => a - b);
    say(`${times.length} of ${rows.length} runs of this APK: ${by}, ${times.join(' ')} s`);
  }
  assert.equal(failures, 0, `${failures} runs failed`);
}

let failed = true;
fs.mkdirSync(IMAGES, { recursive: true });
fs.mkdirSync(EVIDENCE, { recursive: true });
try {
  say(`date      ${new Date().toISOString()}`);
  say(`device    ${shell('getprop ro.product.model')} (emulator), API ${shell('getprop ro.build.version.sdk')}, ${shell('getprop ro.build.fingerprint')}`);
  say(`build     release APK, expo ${versions('expo')}, react-native ${versions('react-native')}, work-runtime 2.11.2, okhttp 4.9.2`);
  say(`transfer  ${inMib(FILE_BYTES)} random file, ${inMib(CHUNK)} chunks, server reads ${inMib(BYTES_PER_SECOND)}/s`);
  adb('install', '-r', APK);
  adb('reverse', `tcp:${PORT}`, `tcp:${PORT}`);
  if (values.repeat) {
    assert.deepEqual(names, ['processDeath'], '--repeat works with processDeath only');
    await repeatProcessDeath(Number(values.repeat));
  } else {
    for (const name of names) await scenarios[name]();
    say(`\nALL ${names.length} SCENARIOS PASSED`);
  }
  failed = false;
} catch (error) {
  say(`\nFAILED  ${error.stack}`);
  if (dataDir) say(events().map((event) => JSON.stringify(event)).join('\n'));
} finally {
  await killServer();
  removeData();
  try {
    adb('uninstall', APP);
    adb('reverse', '--remove', `tcp:${PORT}`);
    shell('rm -f /sdcard/resumable-upload.xml');
  } catch {}
  // A partial run must not replace the evidence of a full one.
  if (!chosen.length && !failed) fs.writeFileSync(path.join(EVIDENCE, 'emulator-run.txt'), lines.join('\n') + '\n');
}
process.exit(failed ? 1 : 0);
