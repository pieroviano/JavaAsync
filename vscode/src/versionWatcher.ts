import * as fs from 'fs';
import * as path from 'path';
import * as vscode from 'vscode';
import { LanguageClient } from 'vscode-languageclient/node';
import { compareVersions, describeMismatch, gradlePluginVersion, mavenPluginVersion, VersionMismatch } from './versionCheck';

const EXCLUDE = '**/{node_modules,target,out,build,.git,.vscode-test}/**';

/**
 * Warns when a project builds with another JavaAsync version than the compiler that the extension bundles: the Java
 * that the editor generates (and the debug information) may then differ from what the build produces.
 */
export class VersionWatcher {
  private readonly shown = new Set<string>();

  constructor(
    private readonly state: vscode.Memento,
    private readonly output: vscode.OutputChannel,
  ) {}

  /** The mismatches of the build files of the workspace, for the compiler version of the running server. */
  async check(client: LanguageClient): Promise<VersionMismatch[]> {
    const bundled = client.initializeResult?.serverInfo?.version;
    const found: VersionMismatch[] = [];
    if (!bundled) {
      return found;
    }
    const files = [
      ...(await vscode.workspace.findFiles('**/pom.xml', EXCLUDE, 100)),
      ...(await vscode.workspace.findFiles('**/build.gradle{,.kts}', EXCLUDE, 100)),
    ];
    for (const file of files) {
      try {
        const text = fs.readFileSync(file.fsPath, 'utf8');
        const declared = file.fsPath.endsWith('pom.xml') ? mavenPluginVersion(text) : gradlePluginVersion(text);
        const mismatch = compareVersions(vscode.workspace.asRelativePath(path.dirname(file.fsPath)) || path.basename(path.dirname(file.fsPath)), declared, bundled);
        if (mismatch) {
          found.push(mismatch);
        }
      } catch (e) {
        this.output.appendLine(`Version check: cannot read ${file.fsPath}: ${e}`);
      }
    }
    return found;
  }

  /** Checks and shows each warning once per session, unless the user dismissed it for that pair of versions. */
  async run(client: LanguageClient): Promise<void> {
    if (!vscode.workspace.getConfiguration('javaasync').get<boolean>('versionCheck.enabled', true)) {
      return;
    }
    for (const mismatch of await this.check(client)) {
      const key = `javaasync.versionIgnored:${mismatch.project}:${mismatch.declared}:${mismatch.bundled}`;
      if (this.shown.has(key) || this.state.get<boolean>(key)) {
        continue;
      }
      this.shown.add(key);
      this.output.appendLine(describeMismatch(mismatch));
      void vscode.window.showWarningMessage(describeMismatch(mismatch), 'Do not warn again for these versions').then((choice) => {
        if (choice) {
          void this.state.update(key, true);
        }
      });
    }
  }
}
