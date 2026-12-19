import * as fs from 'fs';
import * as path from 'path';
import * as vscode from 'vscode';
import { LanguageClient } from 'vscode-languageclient/node';
import { GeneratedFolderWatcher } from './generatedWatch';
import { gradleGeneratedRoots, groupByProject, isGradle, isManaged } from './projectLayout';
import { Methods, ProjectConfig } from './protocol';

/** The part of the API of redhat.java (version 0.14) that we use. */
interface JavaApi {
  serverReady(): Promise<unknown>;
  getClasspaths(uri: string, options: { scope: 'runtime' | 'test' }): Promise<{ classpaths: string[]; modulepaths: string[] }>;
  onDidClasspathUpdate?: vscode.Event<vscode.Uri>;
}

const EXCLUDE = '**/{node_modules,target,out,build,.git,.vscode-test}/**';
const GENERATED_FOLDER = 'target/generated-sources/javaasync';

/**
 * Tells the language server which projects there are and what their class paths are, with what redhat.java knows.
 * The server works without it (it uses folders and no class path), so this runs in the background.
 */
export class ProjectSync implements vscode.Disposable {
  private readonly subscriptions: vscode.Disposable[] = [];
  private timer: NodeJS.Timeout | undefined;
  private current: LanguageClient | undefined;
  private readonly generatedFolders: GeneratedFolderWatcher;

  constructor(
    private readonly state: vscode.Memento,
    private readonly output: vscode.OutputChannel,
  ) {
    this.generatedFolders = new GeneratedFolderWatcher(output);
  }

  /** Call when a server has started. */
  attach(client: LanguageClient): void {
    this.current = client;
    this.schedule(0);
    if (this.subscriptions.length === 0) {
      this.subscriptions.push(
        vscode.workspace.onDidChangeWorkspaceFolders(() => this.schedule(500)),
        vscode.workspace.createFileSystemWatcher('**/pom.xml').onDidChange(() => this.schedule(2000)),
      );
      void this.watchClasspath();
    }
  }

  private async javaApi(): Promise<JavaApi | undefined> {
    const ext = vscode.extensions.getExtension('redhat.java');
    if (!ext) {
      return undefined;
    }
    try {
      return (ext.isActive ? ext.exports : await ext.activate()) as JavaApi;
    } catch (e) {
      this.output.appendLine(`The Java extension did not activate: ${e}`);
      return undefined;
    }
  }

  private async watchClasspath(): Promise<void> {
    const api = await this.javaApi();
    if (api?.onDidClasspathUpdate) {
      this.subscriptions.push(api.onDidClasspathUpdate(() => this.schedule(1000)));
    }
  }

  private schedule(delay: number): void {
    if (this.timer) {
      clearTimeout(this.timer);
    }
    this.timer = setTimeout(() => {
      this.timer = undefined;
      this.send().catch((e) => this.output.appendLine(`Could not configure the projects: ${e}`));
    }, delay);
  }

  async send(): Promise<void> {
    const client = this.current;
    const folders = vscode.workspace.workspaceFolders;
    if (!client || !folders) {
      return;
    }
    const files = (await vscode.workspace.findFiles('**/*.jasync', EXCLUDE, 500)).map((u) => u.fsPath);
    const groups = groupByProject(files, folders.map((f) => f.uri.fsPath));
    this.generatedFolders.setRoots(
      [...groups.keys()].flatMap((dir) => {
        const gradle = isGradle(dir) ? gradleGeneratedRoots(dir) : undefined;
        return gradle
          ? [gradle.generatedRoot, gradle.testGeneratedRoot]
          : [path.join(dir, 'target', 'generated-sources', 'javaasync'), path.join(dir, 'target', 'generated-test-sources', 'javaasync')];
      }),
    );
    const api = await this.javaApi();
    // Without the class path the server still reports syntax errors, so do not wait for the Java server forever.
    const ready = api ? await Promise.race([api.serverReady().then(() => true), delay(120000, false)]) : false;

    const projects: ProjectConfig[] = [];
    for (const [dir, group] of groups) {
      const config: ProjectConfig = { root: vscode.Uri.file(dir).toString() };
      if (isGradle(dir)) {
        Object.assign(config, gradleGeneratedRoots(dir));
      }
      if (api && ready) {
        try {
          const result = await api.getClasspaths(vscode.Uri.file(group[0]).toString(), { scope: 'test' });
          config.classPath = [...(result.classpaths ?? []), ...(result.modulepaths ?? [])];
          // The folders on the class path are the build output of the project (and of the projects it depends on).
          const folders = config.classPath.filter((p) => isDirectory(p));
          if (folders.length > 0) {
            config.outputFolders = folders;
          }
        } catch (e) {
          this.output.appendLine(`No class path for ${dir}: ${e}`);
        }
        const roots = await this.javaSourceRoots(group[0]);
        if (roots.length > 0) {
          config.javaSourceRoots = roots;
        }
      }
      projects.push(config);
      void this.offerSourcePath(dir);
    }
    if (client === this.current && projects.length > 0) {
      this.output.appendLine(`Configuring ${projects.length} project(s): ${projects.map((p) => `${p.root} (${p.classPath?.length ?? 0} class path entries)`).join(', ')}`);
      await client.sendNotification(Methods.configure, { projects });
    }
  }

  /** The folders with the project's Java sources, where go to definition looks for declarations. */
  private async javaSourceRoots(file: string): Promise<string[]> {
    const key = 'org.eclipse.jdt.ls.core.sourcePaths';
    try {
      const result = await vscode.commands.executeCommand<Record<string, unknown>>(
        'java.execute.workspaceCommand',
        'java.project.getSettings',
        vscode.Uri.file(file).toString(),
        [key],
      );
      const value = result?.[key];
      return Array.isArray(value) ? value.filter((v): v is string => typeof v === 'string' && path.isAbsolute(v)) : [];
    } catch (e) {
      this.output.appendLine(`No Java source folders for ${file}: ${e}`);
      return [];
    }
  }

  /** In a folder that Java does not manage, Java files only see the generated classes if the folder is a source path. */
  private async offerSourcePath(dir: string): Promise<void> {
    if (isManaged(dir) || !vscode.workspace.getConfiguration('javaasync').get<boolean>('generatedFolder.addToSourcePaths', true)) {
      return;
    }
    const key = `javaasync.sourcePathAsked:${dir}`;
    if (this.state.get<boolean>(key)) {
      return;
    }
    const folder = vscode.workspace.getWorkspaceFolder(vscode.Uri.file(dir));
    if (!folder) {
      return;
    }
    const config = vscode.workspace.getConfiguration('java', folder.uri);
    const existing = config.get<string[]>('project.sourcePaths', []);
    const relative = path.relative(folder.uri.fsPath, path.join(dir, GENERATED_FOLDER)).split(path.sep).join('/');
    if (existing.includes(relative)) {
      return;
    }
    await this.state.update(key, true);
    const added = [...existing];
    if (added.length === 0) {
      // sourcePaths replaces the folders that Java would find by itself: keep the usual one.
      for (const candidate of ['src/main/java', 'src']) {
        if (fs.existsSync(path.join(dir, candidate))) {
          added.push(path.relative(folder.uri.fsPath, path.join(dir, candidate)).split(path.sep).join('/'));
          break;
        }
      }
    }
    added.push(relative);
    const choice = await vscode.window.showInformationMessage(
      `JavaAsync: add "${relative}" to "java.project.sourcePaths" so that Java files see the classes generated from .jasync files? (Source paths: ${added.join(', ')})`,
      'Add',
      'Not now',
    );
    if (choice === 'Add') {
      await config.update('project.sourcePaths', added, vscode.ConfigurationTarget.WorkspaceFolder);
    }
  }

  dispose(): void {
    if (this.timer) {
      clearTimeout(this.timer);
    }
    this.subscriptions.forEach((s) => s.dispose());
    this.generatedFolders.dispose();
  }
}

function isDirectory(p: string): boolean {
  try {
    return fs.statSync(p).isDirectory();
  } catch {
    return false;
  }
}

function delay<T>(ms: number, value: T): Promise<T> {
  return new Promise((resolve) => setTimeout(() => resolve(value), ms));
}
