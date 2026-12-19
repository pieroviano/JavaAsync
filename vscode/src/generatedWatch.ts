// Makes sure that VS Code, and with it the Java extension, sees the generated Java change on disk.
//
// The language server writes the generated files itself, and the Java extension learns about changes through VS Code's
// file watcher. On Linux the workspace watcher misses changes in folders created after it started (CI showed it: no
// events at all below target/generated-sources/javaasync, while a file at the workspace root was reported), so Java
// callers kept the old version of a .jasync class. A non-recursive watcher on each folder of generated files makes
// VS Code watch that folder by itself, and VS Code passes its events to the watchers of every extension.
import * as fs from 'fs';
import * as path from 'path';
import * as vscode from 'vscode';
import { listFolders } from './projectLayout';

export class GeneratedFolderWatcher implements vscode.Disposable {
  private roots: string[] = [];
  // Keyed by folder; the inode tells a folder that was deleted and created again, whose old watch no longer works.
  private readonly watchers = new Map<string, { ino: number; watcher: vscode.Disposable }>();
  private readonly timer: NodeJS.Timeout;
  private readonly onSave: vscode.Disposable;

  constructor(private readonly output: vscode.OutputChannel, intervalMs = 3000) {
    this.timer = setInterval(() => this.refresh(), intervalMs);
    // The server generates on save: look for new folders soon after.
    this.onSave = vscode.workspace.onDidSaveTextDocument((d) => {
      if (d.uri.fsPath.endsWith('.jasync')) {
        setTimeout(() => this.refresh(), 750);
      }
    });
  }

  /** The folders the generated Java of the projects goes to; they need not exist yet. */
  setRoots(roots: string[]): void {
    this.roots = [...new Set(roots.map((r) => path.resolve(r)))];
    this.refresh();
  }

  refresh(): void {
    const current = new Map<string, number>();
    for (const dir of this.roots.flatMap(listFolders)) {
      try {
        current.set(dir, fs.statSync(dir).ino);
      } catch {
        // deleted meanwhile
      }
    }
    for (const [dir, entry] of this.watchers) {
      if (current.get(dir) !== entry.ino) {
        entry.watcher.dispose();
        this.watchers.delete(dir);
      }
    }
    for (const [dir, ino] of current) {
      if (!this.watchers.has(dir)) {
        const watcher = vscode.workspace.createFileSystemWatcher(new vscode.RelativePattern(vscode.Uri.file(dir), '*.java'));
        this.watchers.set(dir, { ino, watcher });
        // Files written before this folder was watched were possibly never reported: touch them once the watcher
        // runs. (Not a rewrite: the server may be writing a newer version at the same moment.)
        setTimeout(() => this.touch(dir), 1000);
      }
    }
  }

  private touch(dir: string): void {
    let names: string[];
    try {
      names = fs.readdirSync(dir).filter((n) => n.endsWith('.java'));
    } catch {
      return;
    }
    for (const name of names) {
      const file = path.join(dir, name);
      try {
        const now = new Date();
        fs.utimesSync(file, now, now);
      } catch (e) {
        this.output.appendLine(`Could not refresh ${file}: ${e}`);
      }
    }
  }

  dispose(): void {
    clearInterval(this.timer);
    this.onSave.dispose();
    this.watchers.forEach((w) => w.watcher.dispose());
    this.watchers.clear();
  }
}
