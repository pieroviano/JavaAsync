import * as fs from 'fs';
import * as vscode from 'vscode';
import { LanguageClient } from 'vscode-languageclient/node';
import { StopWatcher, generatedSourceNameIn, mayBeGenerated, parseOpenSourceMode } from './debugMapping';
import { InjectSmapResult, LineLocation, Methods } from './protocol';

/**
 * Debugging in `.jasync` files. The class files that the Java build writes have no line map to the `.jasync` source;
 * the language server writes it (JSR-45 SMAP) into them. Two things happen here:
 *  - before a Java launch, the workspace is built and the server injects the map, so that a breakpoint set in a
 *    `.jasync` file binds when the program starts (the server also does it by itself every few seconds);
 *  - when the program stops in a generated Java file (no map in that class), the matching `.jasync` line is opened.
 */
export class DebugSupport implements vscode.Disposable {
  private readonly subscriptions: vscode.Disposable[] = [];

  constructor(
    private readonly getClient: () => LanguageClient | undefined,
    private readonly output: vscode.OutputChannel,
  ) {
    this.subscriptions.push(
      vscode.debug.registerDebugConfigurationProvider('java', {
        // Runs after the variables of the launch configuration are substituted. Registered before the Java
        // debugger is activated, so it runs first: it builds, so that the Java debugger's own build changes nothing.
        resolveDebugConfigurationWithSubstitutedVariables: async (_folder, config) => {
          await this.prepareLaunch();
          return config;
        },
      }),
      vscode.debug.registerDebugAdapterTrackerFactory('java', {
        createDebugAdapterTracker: () => {
          const watcher = new StopWatcher();
          return {
            onDidSendMessage: (message: unknown) => {
              const frame = watcher.onMessage(message);
              if (frame) {
                void this.onStopped(frame.path, frame.line).catch((e) => this.output.appendLine(`Debug: ${e}`));
              }
            },
          };
        },
      }),
    );
  }

  /** Builds the workspace and has the server write the SMAP into the new classes. Never blocks a launch for long. */
  async prepareLaunch(): Promise<InjectSmapResult | undefined> {
    const client = this.getClient();
    if (!client || vscode.workspace.getConfiguration('javaasync').get<boolean>('debug.injectBeforeLaunch', true) === false) {
      return undefined;
    }
    const work = (async () => {
      try {
        await vscode.commands.executeCommand('java.workspace.compile', false);
      } catch (e) {
        this.output.appendLine(`Debug: the build before the launch failed: ${e}`);
      }
      return client.sendRequest<InjectSmapResult>(Methods.injectSmap);
    })();
    const result = await Promise.race([work.catch(() => undefined), new Promise<undefined>((r) => setTimeout(() => r(undefined), 60000))]);
    if (result) {
      this.output.appendLine(`Debug: SMAP written into ${result.classes} class file(s) before the launch`);
    }
    return result;
  }

  private async onStopped(path: string, line: number): Promise<void> {
    const mode = parseOpenSourceMode(vscode.workspace.getConfiguration('javaasync').get('debug.openSourceWhenStoppedInGenerated'));
    const client = this.getClient();
    if (mode === 'never' || !client || !mayBeGenerated(path) || !fs.existsSync(path)) {
      return;
    }
    const head = fs.readFileSync(path, { encoding: 'utf8' }).slice(0, 600);
    const name = generatedSourceNameIn(head);
    if (!name) {
      return;
    }
    const location = await client.sendRequest<LineLocation | null>(Methods.sourceLocation, {
      uri: vscode.Uri.file(path).toString(),
      line: line - 1,
    });
    if (!location) {
      return;
    }
    if (mode === 'ask') {
      const choice = await vscode.window.showInformationMessage(
        `The program stopped in generated code (${name}). Open the source?`,
        'Open source',
      );
      if (choice !== 'Open source') {
        return;
      }
    }
    const position = new vscode.Position(location.line, 0);
    await vscode.window.showTextDocument(vscode.Uri.parse(location.uri), { selection: new vscode.Range(position, position) });
  }

  dispose(): void {
    this.subscriptions.forEach((s) => s.dispose());
  }
}
