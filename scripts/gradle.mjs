// Runs a Gradle task of the example app. On a shared machine, GRADLE_LOCK names a lock file to wait for.
import { spawnSync } from 'node:child_process';
import path from 'node:path';

const android = path.join(import.meta.dirname, '../example/android');
const command = ['./gradlew', ...process.argv.slice(2), '--console=plain', '--max-workers=4'];
const lock = process.env.GRADLE_LOCK;
const [file, ...args] = lock ? ['lockf', '-k', lock, ...command] : command;
const { status } = spawnSync(file, args, { cwd: android, stdio: 'inherit' });
process.exit(status ?? 1);
