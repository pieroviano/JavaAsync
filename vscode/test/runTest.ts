// Starts VS Code with the extension and the Java extension, on a copy of the sample project, and runs test/suite.
import { downloadAndUnzipVSCode, runTests } from '@vscode/test-electron';
import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import { findVSCodeExecutable, macExecutable } from './vscodeLocator';

const root = path.resolve(__dirname, '..', '..');

/** A folder of extensions that holds redhat.java (linked from the user's installation, or copied) and nothing else. */
function prepareExtensionsDir(dir: string): void {
  fs.mkdirSync(dir, { recursive: true });
  const installed = path.join(os.homedir(), '.vscode', 'extensions');
  const find = (prefix: string) => (fs.existsSync(installed) ? fs.readdirSync(installed).filter((n) => n.startsWith(prefix)).sort().pop() : undefined);
  const redhat = find('redhat.java-');
  if (!redhat) {
    throw new Error('redhat.java is not installed in ' + installed + ': install it first (code --install-extension redhat.java).');
  }
  // The Java debugger and the Java test runner are needed only by their tests, which skips itself without it.
  for (const name of [redhat, find('vscjava.vscode-java-debug-'), find('vscjava.vscode-java-test-')]) {
    if (!name) {
      continue;
    }
    const link = path.join(dir, name);
    try {
      fs.symlinkSync(path.join(installed, name), link, 'junction');
    } catch {
      fs.cpSync(path.join(installed, name), link, { recursive: true });
    }
  }
}

async function main(): Promise<void> {
  // The real path: the Java server reports diagnostics under it, not under a short 8.3 name.
  // macOS: VS Code puts a socket in the user data folder, and the long $TMPDIR exceeds the socket path limit.
  const base = process.platform === 'darwin' ? '/tmp' : os.tmpdir();
  const work = fs.realpathSync.native(fs.mkdtempSync(path.join(base, 'javaasync-vscode-test-')));
  const workspace = path.join(work, 'maven-project');
  fs.cpSync(path.join(root, 'test-fixtures', 'maven-project'), workspace, { recursive: true });
  const extensionsDir = path.join(work, 'extensions');
  prepareExtensionsDir(extensionsDir);
  const userData = path.join(work, 'user-data');
  fs.mkdirSync(path.join(userData, 'User'), { recursive: true });
  fs.writeFileSync(
    path.join(userData, 'User', 'settings.json'),
    JSON.stringify({
      'update.mode': 'none',
      'telemetry.telemetryLevel': 'off',
      'redhat.telemetry.enabled': false,
      'extensions.autoUpdate': false,
      'workbench.startupEditor': 'none',
      'security.workspace.trust.enabled': false,
    }),
  );
  try {
    // Without an installed VS Code, download one into the folder that scripts/install-test-extensions.mjs uses.
    const executable = findVSCodeExecutable() ?? macExecutable(await downloadAndUnzipVSCode({ cachePath: path.join(root, '.vscode-test') }));
    await runTests({
      vscodeExecutablePath: executable,
      extensionDevelopmentPath: root,
      extensionTestsPath: path.join(__dirname, 'suite', 'index'),
      extensionTestsEnv: { JAVAASYNC_TEST_WORKSPACE: workspace },
      launchArgs: [workspace, '--extensions-dir', extensionsDir, '--user-data-dir', userData, '--disable-workspace-trust', '--skip-welcome', '--skip-release-notes'],
    });
  } finally {
    if (!process.env.JAVAASYNC_KEEP_TEST_DIR) {
      try {
        fs.rmSync(work, { recursive: true, force: true, maxRetries: 5, retryDelay: 1000 });
      } catch (e) {
        // On Windows a process that VS Code started can still hold a file; the tests have already passed or failed.
        console.warn('Could not delete ' + work + ': ' + e);
      }
    } else {
      console.log('Kept ' + work);
    }
  }
}

main().catch((e) => {
  console.error('The extension tests failed:', e);
  process.exit(1);
});
