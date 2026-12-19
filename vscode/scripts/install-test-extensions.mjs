// Installs the extensions that the integration tests need (redhat.java, the Java debugger and the Java test runner)
// into ~/.vscode/extensions, with the VS Code that the tests use (an installed one, or the download of
// @vscode/test-electron, which the tests reuse). For CI; locally, install them in VS Code yourself.
import { spawnSync } from 'node:child_process';
import { existsSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { downloadAndUnzipVSCode, resolveCliPathFromVSCodeExecutablePath } from '@vscode/test-electron';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const EXTENSIONS = ['redhat.java', 'vscjava.vscode-java-debug', 'vscjava.vscode-java-test'];

const executable = await downloadAndUnzipVSCode({ cachePath: resolve(root, '.vscode-test') });
const cli = resolveCliPathFromVSCodeExecutablePath(executable);
if (!existsSync(cli)) {
  console.error(`The VS Code command line was not found: ${cli}`);
  process.exit(1);
}
for (const id of EXTENSIONS) {
  console.log(`Installing ${id} with ${cli}`);
  // The Marketplace sometimes answers 503: try a few times.
  let result;
  for (let attempt = 1; attempt <= 4; attempt++) {
    result = spawnSync(cli, ['--install-extension', id], { stdio: 'inherit', shell: process.platform === 'win32' });
    if (result.status === 0) {
      break;
    }
    console.log(`Installing ${id} failed (attempt ${attempt})`);
    await new Promise((r) => setTimeout(r, attempt * 10000));
  }
  if (result.status !== 0) {
    console.error(`Could not install ${id}`);
    process.exit(result.status ?? 1);
  }
}
console.log('Test extensions installed.');
