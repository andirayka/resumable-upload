// Packs the library, installs the tarball into a new app outside this repository, and checks that
// it typechecks, that Expo finds the native module, and that Metro can bundle it.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

const root = path.join(import.meta.dirname, '..');
const app = fs.mkdtempSync(path.join(os.tmpdir(), 'package-check-'));
const run = (command, args, cwd = app) => execFileSync(command, args, { cwd, encoding: 'utf8', stdio: ['ignore', 'pipe', 'inherit'] });
const example = JSON.parse(fs.readFileSync(path.join(root, 'example/package.json'), 'utf8'));
const { expo, react, 'react-native': reactNative } = example.dependencies;

try {
  const [packed] = JSON.parse(run('npm', ['pack', '--json', '--pack-destination', app], root).replace(/^[^[]*/, ''));
  const files = packed.files.map((file) => file.path);
  console.log(`${packed.filename}: ${files.length} files, ${packed.size} bytes\n  ${files.join('\n  ')}`);
  assert.ok(!files.some((file) => /test|example|server/.test(file)), 'the package should only contain the library');

  fs.writeFileSync(path.join(app, 'package.json'), JSON.stringify({
    name: 'package-check',
    private: true,
    main: 'index.ts',
    dependencies: { expo, react, 'react-native': reactNative, '@andirayka/resumable-upload': `file:${packed.filename}` },
    devDependencies: example.devDependencies,
  }));
  fs.writeFileSync(path.join(app, 'app.json'), JSON.stringify({ expo: { name: 'check', slug: 'check', platforms: ['android', 'ios'] } }));
  fs.writeFileSync(path.join(app, 'tsconfig.json'), JSON.stringify({ extends: 'expo/tsconfig.base', compilerOptions: { strict: true } }));
  fs.writeFileSync(path.join(app, 'index.ts'), `
    import { observeUploads, startUpload, type Upload } from '@andirayka/resumable-upload';
    export function label(upload: Upload): string {
      switch (upload.status) {
        case 'completed': return upload.uploadUrl;
        case 'failed': return upload.code;
        case 'waiting': return upload.message;
        // @ts-expect-error Only a completed upload has a URL.
        case 'queued': return upload.uploadUrl;
        default: return upload.status;
      }
    }
    // @ts-expect-error The endpoint is required.
    void startUpload({ fileUri: 'file:///a' });
    observeUploads((uploads) => console.log(uploads.map(label)));
  `);
  run('npm', ['install', '--no-audit', '--no-fund', '--loglevel=error']);
  run('npx', ['tsc', '--noEmit']);
  console.log('typecheck: ok');
  const resolved = JSON.parse(run('npx', ['expo-modules-autolinking', 'resolve', '--platform', 'android', '--json']));
  assert.ok(resolved.modules.some(({ packageName }) => packageName === '@andirayka/resumable-upload'));
  console.log('autolinking: ok');
  for (const platform of ['android', 'ios']) {
    run('npx', ['expo', 'export', '--platform', platform]);
    console.log(`${platform} bundle: ok`);
  }
} finally {
  fs.rmSync(app, { recursive: true, force: true });
}
