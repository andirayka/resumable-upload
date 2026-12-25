import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { once } from 'node:events';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { afterEach, beforeEach, test } from 'node:test';
import { setTimeout as sleep } from 'node:timers/promises';

import { createUploadServer } from './server.mjs';

const body = randomBytes(1000);
let dir, server, base;

beforeEach(async () => {
  dir = fs.mkdtempSync(path.join(os.tmpdir(), 'tus-'));
  await listen();
});
afterEach(async () => {
  await close();
  fs.rmSync(dir, { recursive: true });
});

async function listen(options = {}) {
  server = createUploadServer({ dir, ...options }).listen(0, '127.0.0.1');
  await once(server, 'listening');
  base = `http://127.0.0.1:${server.address().port}`;
}
async function close() {
  server.closeAllConnections();
  server.close();
  await once(server, 'close');
}
const tus = (method, url, headers = {}, data) =>
  fetch(base + url, { method, headers: { 'Tus-Resumable': '1.0.0', ...headers }, body: data });
const create = async (length = body.length) =>
  (await tus('POST', '/files', { 'Upload-Length': String(length) })).headers.get('location');
const patch = (url, offset, data) =>
  tus('PATCH', url, { 'Upload-Offset': String(offset), 'Content-Type': 'application/offset+octet-stream' }, data);
const offsetOf = async (url) => Number((await tus('HEAD', url)).headers.get('upload-offset'));
const stored = (url) => fs.readFileSync(path.join(dir, `${path.basename(url)}.bin`));

test('stores chunks in order', async () => {
  const url = await create();
  assert.equal((await patch(url, 0, body.subarray(0, 600))).headers.get('upload-offset'), '600');
  assert.equal((await patch(url, 600, body.subarray(600))).status, 204);
  assert.deepEqual(stored(url), body);
});

test('refuses a wrong offset and too many bytes without changing the file', async () => {
  const url = await create();
  assert.equal((await patch(url, 1, body)).status, 409);
  assert.equal((await patch(url, 0, Buffer.alloc(1001))).status, 400);
  assert.equal(await offsetOf(url), 0);
});

test('a restarted server reports the bytes it had stored', async () => {
  const url = await create();
  await patch(url, 0, body.subarray(0, 600));
  await close();
  await listen();
  assert.equal(await offsetOf(url), 600);
});

test('a new HEAD takes over from a stalled PATCH and keeps its bytes', async () => {
  const url = await create();
  const stalled = http.request(base + url, {
    method: 'PATCH',
    headers: {
      'Tus-Resumable': '1.0.0',
      'Upload-Offset': 0,
      'Content-Type': 'application/offset+octet-stream',
      'Content-Length': body.length,
    },
  });
  stalled.on('error', () => {});
  stalled.write(body.subarray(0, 300));
  while (stored(url).length < 300) await sleep(5);

  assert.equal(await offsetOf(url), 300);
  assert.equal((await patch(url, 300, body.subarray(300))).status, 204);
  assert.deepEqual(stored(url), body);
});

test('a deleted upload is gone', async () => {
  const url = await create();
  assert.equal((await tus('DELETE', url)).status, 204);
  assert.equal((await tus('HEAD', url)).status, 404);
  assert.deepEqual(fs.readdirSync(dir), ['events.jsonl']);
});

test('refuses another protocol version', async () => {
  assert.equal((await fetch(base + '/files', { method: 'POST' })).status, 412);
});
