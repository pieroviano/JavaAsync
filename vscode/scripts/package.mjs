// Builds the language server (Maven, needs JDK 25 in JAVA_HOME), bundles the extension and writes the VSIX:
// one platform-independent package with the server jar inside. Does not publish anything.
import { spawnSync } from 'node:child_process';
import { existsSync, mkdirSync, readFileSync, statSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const shell = process.platform === 'win32';

function run(command, args) {
  const result = spawnSync(command, args, { cwd: root, stdio: 'inherit', shell });
  if (result.status !== 0) {
    console.error(`${command} ${args.join(' ')} failed`);
    process.exit(result.status ?? 1);
  }
}

if (!process.argv.includes('--skip-server-build')) {
  run('npm', ['run', 'build-server']);
}
run('npm', ['run', 'build']);

const version = JSON.parse(readFileSync(join(root, 'package.json'), 'utf8')).version;
const out = join(root, 'dist');
mkdirSync(out, { recursive: true });
const vsix = join(out, `javaasync-${version}.vsix`);
// The license is the owner's decision (the repository has none yet); esbuild has bundled the dependencies.
run('npx', ['vsce', 'package', '--no-dependencies', '--skip-license', '--allow-missing-repository', '--out', vsix]);
if (!existsSync(vsix)) {
  console.error('No VSIX was written');
  process.exit(1);
}
console.log(`Wrote ${vsix} (${Math.round(statSync(vsix).size / 1024)} KiB)`);
