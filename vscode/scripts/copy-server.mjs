// Copies the shaded language server jar of the Maven build into server/. With --build, runs Maven first
// (needs JAVA_HOME to point to a JDK 25 or later).
import { spawnSync } from 'node:child_process';
import { copyFileSync, existsSync, mkdirSync, readdirSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..', '..');
const target = join(root, 'javaasync-language-server', 'target');

if (process.argv.includes('--build')) {
  const mvnw = join(root, process.platform === 'win32' ? 'mvnw.cmd' : 'mvnw');
  const result = spawnSync(mvnw, ['-q', '-pl', 'javaasync-language-server', '-am', '-DskipTests', 'package'], {
    cwd: root,
    stdio: 'inherit',
    shell: process.platform === 'win32',
  });
  if (result.status !== 0) {
    process.exit(result.status ?? 1);
  }
}

const jar = existsSync(target) ? readdirSync(target).find((f) => f.endsWith('-all.jar')) : undefined;
if (!jar) {
  console.error('The language server jar is missing. Run "npm run build-server" (needs JDK 25 in JAVA_HOME).');
  process.exit(1);
}
const out = join(root, 'vscode', 'server');
mkdirSync(out, { recursive: true });
copyFileSync(join(target, jar), join(out, 'javaasync-language-server.jar'));
console.log(`Copied ${jar} to vscode/server/javaasync-language-server.jar`);
