import * as vscode from 'vscode';
import { LanguageClient } from 'vscode-languageclient/node';
import { DebugSupport } from './debug';
import { GeneratedCodeLensProvider, GeneratedFiles } from './generated';
import { JdkInfo } from './jdk';
import { NavigationSupport } from './navigation';
import { ProjectSync } from './projects';
import { ServerManager, ServerState } from './serverManager';
import { VersionWatcher } from './versionWatcher';

/** What the extension returns from activate: for other extensions and for the tests. */
export interface JavaAsyncApi {
  state(): ServerState;
  client(): LanguageClient | undefined;
  jdk(): JdkInfo | undefined;
  /** Resolves when a server is running and has been told about the projects. */
  whenRunning(): Promise<void>;
  /** Sends the project configuration to the server again. */
  configure(): Promise<void>;
  /** Builds and writes the SMAP into the class files, as before a debug launch. */
  prepareLaunch(): Promise<{ classes: number } | undefined>;
  /** The projects whose build uses another JavaAsync version than the bundled compiler. */
  versionMismatches(): Promise<{ project: string; declared: string; bundled: string }[]>;
}

let manager: ServerManager | undefined;

export async function activate(context: vscode.ExtensionContext): Promise<JavaAsyncApi> {
  const output = vscode.window.createOutputChannel('JavaAsync');
  context.subscriptions.push(output);
  manager = new ServerManager(context, output);
  const projects = new ProjectSync(context.workspaceState, output);
  const files = new GeneratedFiles(() => manager?.getClient());
  const debug = new DebugSupport(() => manager?.getClient(), output);
  const navigation = new NavigationSupport(() => manager?.getClient(), output);
  files.onShowGenerated = (u) => navigation.suppressRedirect(u);
  manager.definitionFallback = (d, p) => navigation.definitionViaJava(d, p);
  context.subscriptions.push(manager, projects, files, debug, navigation);

  const versions = new VersionWatcher(context.workspaceState, output);
  let running: Promise<void>;
  let resolveRunning: () => void;
  const resetRunning = () => {
    running = new Promise<void>((resolve) => (resolveRunning = resolve));
  };
  resetRunning();
  manager.onStarted((client) => {
    projects.attach(client);
    void versions.run(client).catch((e) => output.appendLine('Version check failed: ' + e));
    resolveRunning();
  });

  context.subscriptions.push(
    vscode.commands.registerCommand('javaasync.showGeneratedJava', (uri?: vscode.Uri) => files.showGenerated(uri)),
    vscode.commands.registerCommand('javaasync.openSource', (uri?: vscode.Uri) => files.openSource(uri)),
    vscode.commands.registerCommand('javaasync.regenerateAll', () => files.regenerateAll()),
    vscode.commands.registerCommand('javaasync.restartServer', async () => {
      resetRunning();
      await manager?.restart();
    }),
    vscode.commands.registerCommand('javaasync.showOutput', () => output.show()),
    vscode.languages.registerCodeLensProvider({ language: 'java', scheme: 'file' }, new GeneratedCodeLensProvider()),
    vscode.workspace.onDidChangeConfiguration((e) => {
      if (e.affectsConfiguration('javaasync.jdk.home') || e.affectsConfiguration('javaasync.server') || e.affectsConfiguration('java.jdt.ls.java.home')) {
        void vscode.window
          .showInformationMessage('JavaAsync: restart the language server to apply the new settings?', 'Restart')
          .then((choice) => (choice === 'Restart' ? vscode.commands.executeCommand('javaasync.restartServer') : undefined));
      }
    }),
  );

  void manager.start();

  return {
    state: () => manager?.getState() ?? 'stopped',
    client: () => manager?.getClient(),
    jdk: () => manager?.jdk,
    whenRunning: () => running,
    configure: () => projects.send(),
    prepareLaunch: () => debug.prepareLaunch(),
    versionMismatches: async () => {
      const client = manager?.getClient();
      return client ? versions.check(client) : [];
    },
  };
}

export async function deactivate(): Promise<void> {
  await manager?.stop();
}
