import * as vscode from 'vscode';
import { LanguageClient } from 'vscode-languageclient/node';
import { GENERATED_MARKER, GenerateAllResult, LineLocation, Methods } from './protocol';

/** The first lines of a generated Java file: `// @javaasync-generated source=Name.jasync`. */
export function generatedSourceName(document: vscode.TextDocument): string | undefined {
  for (let i = 0; i < Math.min(5, document.lineCount); i++) {
    const m = GENERATED_MARKER.exec(document.lineAt(i).text);
    if (m) {
      return m[1];
    }
  }
  return undefined;
}

/** "Generated from Name.jasync - open source" above the first line of a generated Java file: the banner. */
export class GeneratedCodeLensProvider implements vscode.CodeLensProvider {
  private readonly changed = new vscode.EventEmitter<void>();
  readonly onDidChangeCodeLenses = this.changed.event;

  provideCodeLenses(document: vscode.TextDocument): vscode.CodeLens[] {
    const name = generatedSourceName(document);
    if (!name) {
      return [];
    }
    const range = new vscode.Range(0, 0, 0, 0);
    return [
      new vscode.CodeLens(range, {
        title: `Generated from ${name}: do not edit. Open source`,
        tooltip: 'Open the .jasync file that this Java file was generated from, at the matching line',
        command: 'javaasync.openSource',
        arguments: [document.uri],
      }),
    ];
  }
}

/** The commands that work with generated files, and the synchronized cursor. */
export class GeneratedFiles implements vscode.Disposable {
  private readonly subscriptions: vscode.Disposable[] = [];
  private syncTimer: NodeJS.Timeout | undefined;
  private syncing = false;
  /** Called before a generated file is opened on purpose, so that it is not replaced by its source. */
  onShowGenerated: ((uri: vscode.Uri) => void) | undefined;

  constructor(private readonly getClient: () => LanguageClient | undefined) {
    this.subscriptions.push(
      vscode.window.onDidChangeTextEditorSelection((e) => {
        if (this.syncing && e.textEditor.document.languageId === 'jasync') {
          this.scheduleSync(e.textEditor);
        }
      }),
    );
  }

  private requireClient(): LanguageClient | undefined {
    const client = this.getClient();
    if (!client) {
      void vscode.window.showWarningMessage('The JavaAsync language server is not running.');
    }
    return client;
  }

  /** JavaAsync: Show Generated Java. Saves the file (which generates it) and opens the Java beside it. */
  async showGenerated(uri?: vscode.Uri): Promise<vscode.TextEditor | undefined> {
    const editor = vscode.window.activeTextEditor;
    const document = uri ? await vscode.workspace.openTextDocument(uri) : editor?.document;
    if (!document || document.languageId !== 'jasync') {
      void vscode.window.showInformationMessage('Open a .jasync file first.');
      return undefined;
    }
    const client = this.requireClient();
    if (!client) {
      return undefined;
    }
    if (document.isDirty) {
      await document.save();
    }
    const line = editor && editor.document === document ? editor.selection.active.line : 0;
    const location = await client.sendRequest<LineLocation | null>(Methods.generatedLocation, {
      uri: document.uri.toString(),
      line,
    });
    if (!location) {
      void vscode.window.showWarningMessage(
        'No generated Java for this file. It may have errors (see Problems), or it is not in a JavaAsync source folder.',
      );
      return undefined;
    }
    this.syncing = true;
    this.onShowGenerated?.(vscode.Uri.parse(location.uri));
    return this.reveal(location, vscode.ViewColumn.Beside, true);
  }

  /** The banner's command: opens the .jasync file for a generated Java file, at the line that matches the cursor. */
  async openSource(uri?: vscode.Uri): Promise<void> {
    const editor = vscode.window.activeTextEditor;
    const document = uri ? await vscode.workspace.openTextDocument(uri) : editor?.document;
    if (!document) {
      return;
    }
    const client = this.requireClient();
    if (!client) {
      return;
    }
    const line = editor && editor.document === document ? editor.selection.active.line : 0;
    const location = await client.sendRequest<LineLocation | null>(Methods.sourceLocation, {
      uri: document.uri.toString(),
      line,
    });
    if (!location) {
      void vscode.window.showWarningMessage(`Cannot find the source of ${document.fileName}.`);
      return;
    }
    await this.reveal(location, undefined, false);
  }

  private async reveal(location: LineLocation, column: vscode.ViewColumn | undefined, preserveFocus: boolean): Promise<vscode.TextEditor> {
    const position = new vscode.Position(location.line, 0);
    return vscode.window.showTextDocument(vscode.Uri.parse(location.uri), {
      viewColumn: column,
      preserveFocus,
      selection: new vscode.Range(position, position),
    });
  }

  private scheduleSync(source: vscode.TextEditor): void {
    if (this.syncTimer) {
      clearTimeout(this.syncTimer);
    }
    this.syncTimer = setTimeout(async () => {
      const client = this.getClient();
      if (!client) {
        return;
      }
      const location = await client.sendRequest<LineLocation | null>(Methods.generatedLocation, {
        uri: source.document.uri.toString(),
        line: source.selection.active.line,
      });
      if (!location) {
        return;
      }
      const target = vscode.window.visibleTextEditors.find((e) => e.document.uri.toString() === vscode.Uri.parse(location.uri).toString());
      if (target) {
        const position = new vscode.Position(location.line, 0);
        target.selection = new vscode.Selection(position, position);
        target.revealRange(new vscode.Range(position, position), vscode.TextEditorRevealType.InCenterIfOutsideViewport);
      }
    }, 150);
  }

  /** JavaAsync: Regenerate All. */
  async regenerateAll(): Promise<GenerateAllResult | undefined> {
    const client = this.requireClient();
    if (!client) {
      return undefined;
    }
    return vscode.window.withProgress(
      { location: vscode.ProgressLocation.Notification, title: 'JavaAsync: generating Java' },
      async () => {
        const result = await client.sendRequest<GenerateAllResult>(Methods.generateAll);
        const message = `JavaAsync: generated ${result.generated} file(s)` + (result.failed > 0 ? `, ${result.failed} with errors (see Problems)` : '');
        if (result.failed > 0) {
          void vscode.window.showWarningMessage(message);
        } else {
          void vscode.window.showInformationMessage(message);
        }
        return result;
      },
    );
  }

  dispose(): void {
    if (this.syncTimer) {
      clearTimeout(this.syncTimer);
    }
    this.subscriptions.forEach((s) => s.dispose());
  }
}
