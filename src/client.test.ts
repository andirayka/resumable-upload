import assert from 'node:assert/strict';
import { test } from 'node:test';

import { createClient, type NativeUploads } from './client.ts';
import type { Upload } from './types.ts';

const upload = (bytesConfirmed: number): Upload => ({
  id: 'a',
  fileUri: 'file:///a',
  endpoint: 'http://localhost/files',
  bytesTotal: 10,
  bytesConfirmed,
  status: 'uploading',
});

function fakeNative(list: Promise<Upload[]>) {
  let emit = (_uploads: Upload[]) => {};
  let removed = false;
  const native: NativeUploads = {
    start: async () => upload(0),
    cancel: async () => {},
    list: () => list,
    addListener: (_event, listener) => {
      emit = (uploads) => listener({ uploads });
      return { remove: () => (removed = true) };
    },
  };
  return { native, emit: (uploads: Upload[]) => emit(uploads), isRemoved: () => removed };
}

test('every function fails with a clear error on iOS and never touches native code', async () => {
  const client = createClient('ios', () => assert.fail('loaded the native module'));
  const error = /supports Android only.*"ios"/;
  await assert.rejects(client.startUpload({ fileUri: 'file:///a', endpoint: 'http://localhost' }), error);
  await assert.rejects(client.cancelUpload('a'), error);
  await assert.rejects(client.listUploads(), error);
  assert.throws(() => client.observeUploads(() => {}), error);
});

test('observe delivers the current list first, then changes', async () => {
  const { native, emit, isRemoved } = fakeNative(Promise.resolve([upload(1)]));
  const seen: number[] = [];
  const stop = createClient('android', () => native).observeUploads(([first]) => seen.push(first!.bytesConfirmed));
  await new Promise(setImmediate);
  emit([upload(5)]);
  assert.deepEqual(seen, [1, 5]);
  stop();
  assert.equal(isRemoved(), true);
});

test('observe drops a slow first list when a newer change already arrived', async () => {
  const slow = Promise.withResolvers<Upload[]>();
  const { native, emit } = fakeNative(slow.promise);
  const seen: number[] = [];
  createClient('android', () => native).observeUploads(([first]) => seen.push(first!.bytesConfirmed));
  emit([upload(5)]);
  slow.resolve([upload(1)]);
  await new Promise(setImmediate);
  assert.deepEqual(seen, [5]);
});

test('observe stays silent after unsubscribing', async () => {
  const { native } = fakeNative(Promise.resolve([upload(1)]));
  createClient('android', () => native).observeUploads(() => assert.fail('called'))();
  await new Promise(setImmediate);
});
