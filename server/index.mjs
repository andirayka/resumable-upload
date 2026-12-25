import path from 'node:path';

import { createUploadServer } from './server.mjs';

const port = Number(process.env.PORT ?? 4102);
const dir = process.env.DATA_DIR ?? path.join(import.meta.dirname, 'data');
const bytesPerSecond = Number(process.env.BYTES_PER_SECOND ?? Infinity);

createUploadServer({ dir, bytesPerSecond }).listen(port, '127.0.0.1', () => {
  console.log(`tus server on http://127.0.0.1:${port}/files, data in ${dir}`);
});
