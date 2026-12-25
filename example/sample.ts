import { File, Paths } from 'expo-file-system';

const MIB = 1024 * 1024;
/** Not a multiple of the 5 MiB chunk, so the last chunk is a short one. */
export const SAMPLE_BYTES = 64 * MIB;

/** Creates a file of random bytes once. Random, so a chunk written at the wrong offset changes the SHA-256. */
export async function prepareSample() {
  const file = new File(Paths.document, 'sample.bin');
  if (!file.exists || file.size !== SAMPLE_BYTES) {
    if (file.exists) file.delete();
    file.create();
    const handle = file.open();
    const words = new Uint32Array(MIB / 4);
    let seed = (Math.random() * 0xffffffff) >>> 0 || 1;
    try {
      for (let written = 0; written < SAMPLE_BYTES; written += MIB) {
        for (let i = 0; i < words.length; i++) {
          seed ^= seed << 13;
          seed ^= seed >>> 17;
          seed ^= seed << 5;
          words[i] = seed;
        }
        await handle.writeBytes(new Uint8Array(words.buffer));
      }
    } finally {
      handle.close();
    }
  }
  return file;
}
