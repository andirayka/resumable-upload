import { createHash, randomUUID } from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import path from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';

const TUS = { 'Tus-Resumable': '1.0.0' };
const EXTENSIONS = 'creation,termination';

/**
 * A small tus 1.0.0 server (core, creation, termination) that stores real bytes on disk.
 * It is a local stand-in for a production tus server: no auth, no expiry, no size limit.
 *
 * The size of <id>.bin is the offset. There is no second copy of that number, so killing the
 * process at any moment cannot make the two disagree.
 */
export function createUploadServer({ dir, bytesPerSecond = Infinity }) {
  fs.mkdirSync(dir, { recursive: true });
  const active = new Map(); // upload id -> the PATCH that is writing to it

  const binPath = (id) => path.join(dir, `${id}.bin`);
  const infoPath = (id) => path.join(dir, `${id}.json`);
  const log = (event) =>
    fs.appendFileSync(path.join(dir, 'events.jsonl'), JSON.stringify({ time: Date.now(), ...event }) + '\n');

  /**
   * After a client dies, its old PATCH can still look open here. The newest request wins:
   * stop the old one and wait until its bytes are on disk before answering.
   */
  async function takeOver(id) {
    while (active.has(id)) {
      const { req, done } = active.get(id);
      req.destroy();
      await done;
    }
  }

  async function writeBody(req, file) {
    const handle = await fs.promises.open(file, 'a');
    let received = 0;
    try {
      for await (const chunk of req) {
        await handle.appendFile(chunk);
        received += chunk.length;
        if (bytesPerSecond !== Infinity) await sleep((chunk.length / bytesPerSecond) * 1000);
      }
      return { received, complete: true };
    } catch (error) {
      if (error.code !== 'ECONNRESET' && error.code !== 'ERR_STREAM_PREMATURE_CLOSE') throw error;
      return { received, complete: false };
    } finally {
      // An offset we confirm must survive a power cut.
      await handle.sync();
      await handle.close();
    }
  }

  async function patch(req, res, id, length) {
    const offset = fs.statSync(binPath(id)).size;
    const claimed = req.headers['upload-offset'];
    if (req.headers['content-type'] !== 'application/offset+octet-stream') return reply(res, 415);
    if (claimed !== String(offset)) {
      log({ event: 'conflict', id, claimed, offset });
      return reply(res, 409);
    }
    const size = Number(req.headers['content-length']);
    if (!Number.isInteger(size) || offset + size > length) return reply(res, 400);

    log({ event: 'patch', id, offset, size });
    const writing = writeBody(req, binPath(id));
    active.set(id, { req, done: writing.catch(() => {}) });
    let result;
    try {
      result = await writing;
    } finally {
      active.delete(id);
    }
    log({ event: 'patch_end', id, offset, ...result });
    if (result.complete) reply(res, 204, { 'Upload-Offset': offset + result.received });
  }

  async function handle(req, res) {
    const { pathname } = new URL(req.url, 'http://localhost');

    // The control for the demo: an ordinary upload that cannot be resumed.
    if (pathname === '/plain' && req.method === 'POST') {
      const id = `plain-${randomUUID()}`;
      log({ event: 'plain', id, size: Number(req.headers['content-length']) || null });
      const result = await writeBody(req, binPath(id));
      log({ event: 'plain_end', id, ...result });
      return result.complete ? reply(res, 200) : undefined;
    }

    if (req.method === 'OPTIONS') return reply(res, 204, { 'Tus-Version': '1.0.0', 'Tus-Extension': EXTENSIONS });
    if (req.headers['tus-resumable'] !== '1.0.0') return reply(res, 412, { 'Tus-Version': '1.0.0' });

    if (pathname === '/files' && req.method === 'POST') {
      const length = req.headers['upload-length'];
      if (!/^\d+$/.test(length ?? '')) return reply(res, 400);
      const id = randomUUID();
      fs.writeFileSync(binPath(id), '');
      fs.writeFileSync(infoPath(id), JSON.stringify({ length: Number(length) }));
      log({ event: 'create', id, length: Number(length) });
      return reply(res, 201, { Location: `/files/${id}` });
    }

    const id = /^\/files\/([0-9a-f-]{36})$/.exec(pathname)?.[1];
    if (!id) return reply(res, 404);
    await takeOver(id);
    if (!fs.existsSync(infoPath(id))) return reply(res, 404);
    const { length } = JSON.parse(fs.readFileSync(infoPath(id), 'utf8'));

    switch (req.method) {
      case 'HEAD': {
        const offset = fs.statSync(binPath(id)).size;
        log({ event: 'head', id, offset });
        return reply(res, 200, { 'Upload-Offset': offset, 'Upload-Length': length, 'Cache-Control': 'no-store' });
      }
      case 'PATCH':
        return patch(req, res, id, length);
      case 'DELETE':
        fs.rmSync(infoPath(id));
        fs.rmSync(binPath(id));
        log({ event: 'delete', id });
        return reply(res, 204);
      default:
        return reply(res, 405);
    }
  }

  return http.createServer({ requestTimeout: 0 }, (req, res) => {
    handle(req, res).catch((error) => {
      console.error(error);
      if (!res.headersSent) reply(res, 500);
    });
  });
}

function reply(res, status, headers = {}) {
  res.writeHead(status, { ...TUS, ...headers });
  res.end();
}

export async function sha256(file) {
  const hash = createHash('sha256');
  for await (const chunk of fs.createReadStream(file)) hash.update(chunk);
  return hash.digest('hex');
}
