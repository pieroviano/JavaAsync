import * as fs from 'fs';
import * as vscode from 'vscode';
import { LanguageClient } from 'vscode-languageclient/node';
import { generatedSourceName } from './generated';
import { dedupeKey, findWord, shouldRedirect, wordAt } from './navigationMapping';
import { LineLocation, Methods } from './protocol';

type AnyLocation = vscode.Location | vscode.LocationLink;

const asLocation = (l: AnyLocation): vscode.Location =>
  'targetUri' in l ? new vscode.Location(l.targetUri, l.targetSelectionRange ?? l.targetRange) : l;

/**
 * Navigation between `.jasync` sources and the Java that is generated from them. The language server maps lines
 * (`javaasync/generatedLocation`, `javaasync/sourceLocation`); Java knowledge (JDK and library classes, references from
 * Java, call hierarchy) comes from the Java extension, asked about the generated file and mapped back.
 */
export class NavigationSupport implements vscode.Disposable {
  private readonly subscriptions: vscode.Disposable[] = [];
  private readonly suppressed = new Map<string, number>();
  /** Items that the call hierarchy provider returned, with the Java extension's item they stand for. */
  private readonly origins = new WeakMap<vscode.CallHierarchyItem, vscode.CallHierarchyItem>();
  private redirecting = false;

  constructor(
    private readonly getClient: () => LanguageClient | undefined,
    private readonly output: vscode.OutputChannel,
  ) {
    const jasync: vscode.DocumentSelector = { language: 'jasync' };
    this.subscriptions.push(
      vscode.window.onDidChangeActiveTextEditor((e) => void this.redirect(e).catch((x) => this.output.appendLine(`Redirect: ${x}`))),
      vscode.languages.registerReferenceProvider(jasync, { provideReferences: (d, p, c) => this.references(d, p, c.includeDeclaration) }),
      vscode.languages.registerCallHierarchyProvider(jasync, {
        prepareCallHierarchy: (d, p) => this.prepareCallHierarchy(d, p),
        provideCallHierarchyIncomingCalls: (item) => this.incoming(item),
        provideCallHierarchyOutgoingCalls: (item) => this.outgoing(item),
      }),
    );
  }

  /** The generated file was opened on purpose: do not replace it by its source for a few seconds. */
  suppressRedirect(uri: vscode.Uri): void {
    this.suppressed.set(uri.toString(), Date.now() + 5000);
  }

  private isSuppressed(uri: vscode.Uri): boolean {
    const until = this.suppressed.get(uri.toString());
    return until !== undefined && until > Date.now();
  }

  // --- Java -> .jasync --------------------------------------------------------------------------------------------

  private async redirect(editor: vscode.TextEditor | undefined): Promise<void> {
    if (!editor || this.redirecting || editor.document.languageId !== 'java' || editor.document.uri.scheme !== 'file') {
      return;
    }
    const enabled = vscode.workspace.getConfiguration('javaasync').get<boolean>('navigation.redirectGeneratedToSource', true);
    const document = editor.document;
    if (!enabled || !(generatedSourceName(document) || fs.existsSync(document.uri.fsPath + '.jasyncmap'))) {
      return;
    }
    // Go to definition can set the selection a moment after the editor opens: until then it is at the start.
    await selectionSettled(editor, 1000);
    const line = editor.selection.active.line;
    if (!shouldRedirect({ enabled, isGenerated: true, selectionLine: line, suppressed: this.isSuppressed(document.uri) })) {
      return;
    }
    const target = await this.toSource(document.uri, new vscode.Range(editor.selection.start, editor.selection.end));
    if (!target) {
      return;
    }
    this.redirecting = true;
    try {
      await vscode.window.showTextDocument(target.uri, { selection: target.range, viewColumn: editor.viewColumn });
    } finally {
      this.redirecting = false;
    }
  }

  // --- mapping ----------------------------------------------------------------------------------------------------

  private async lines(method: string, uri: vscode.Uri, line: number): Promise<LineLocation | null> {
    const client = this.getClient();
    return client ? client.sendRequest<LineLocation | null>(method, { uri: uri.toString(), line }) : null;
  }

  private isGeneratedFile(uri: vscode.Uri): boolean {
    return uri.scheme === 'file' && uri.fsPath.endsWith('.java') && fs.existsSync(uri.fsPath + '.jasyncmap');
  }

  /** The position in the generated Java that matches a position of a .jasync document, or undefined. */
  private async toGenerated(document: vscode.TextDocument, position: vscode.Position): Promise<vscode.Location | undefined> {
    const target = await this.lines(Methods.generatedLocation, document.uri, position.line);
    if (!target) {
      return undefined;
    }
    const uri = vscode.Uri.parse(target.uri);
    const generated = await vscode.workspace.openTextDocument(uri);
    const word = wordAt(document.lineAt(position.line).text, position.character);
    if (!word) {
      return undefined;
    }
    // A statement can span several generated lines (a hoisted declaration, then the code): take the first with the word.
    for (const line of target.lines ?? [target.line]) {
      if (line >= generated.lineCount) {
        continue;
      }
      const column = findWord(generated.lineAt(line).text, word.word, word.occurrence);
      if (column) {
        return new vscode.Location(uri, new vscode.Range(line, column.start, line, column.end));
      }
    }
    return undefined;
  }

  /** A location in a generated file, as a location in its .jasync source; a location elsewhere stays as it is. */
  private async toSource(uri: vscode.Uri, range: vscode.Range): Promise<vscode.Location | undefined> {
    if (!this.isGeneratedFile(uri)) {
      return new vscode.Location(uri, range);
    }
    const target = await this.lines(Methods.sourceLocation, uri, range.start.line);
    if (!target) {
      return undefined;
    }
    const sourceUri = vscode.Uri.parse(target.uri);
    const generated = await vscode.workspace.openTextDocument(uri);
    const source = await vscode.workspace.openTextDocument(sourceUri);
    const sourceLine = source.lineAt(Math.min(target.line, source.lineCount - 1)).text;
    const word = wordAt(generated.lineAt(range.start.line).text, range.start.character);
    const column = word ? findWord(sourceLine, word.word, word.occurrence) : undefined;
    return new vscode.Location(
      sourceUri,
      column ? new vscode.Range(target.line, column.start, target.line, column.end) : new vscode.Range(target.line, 0, target.line, sourceLine.length),
    );
  }

  // --- definition (called by the client's middleware when the server has no answer) -------------------------------

  async definitionViaJava(document: vscode.TextDocument, position: vscode.Position): Promise<vscode.Location[]> {
    const generated = await this.toGenerated(document, position);
    if (!generated) {
      return [];
    }
    const found = await vscode.commands.executeCommand<AnyLocation[]>('vscode.executeDefinitionProvider', generated.uri, generated.range.start);
    const result: vscode.Location[] = [];
    for (const l of (found ?? []).map(asLocation)) {
      const mapped = await this.toSource(l.uri, l.range);
      if (mapped) {
        result.push(mapped);
      }
    }
    return result;
  }

  // --- references -------------------------------------------------------------------------------------------------

  private async references(document: vscode.TextDocument, position: vscode.Position, includeDeclaration: boolean): Promise<vscode.Location[]> {
    const found = new Map<string, vscode.Location>();
    const add = (l: vscode.Location) => found.set(dedupeKey(l.uri.toString(), l.range.start.line, l.range.start.character), l);
    // Same-file uses that the server knows (locals and parameters are not visible to the Java extension).
    const highlights = await vscode.commands.executeCommand<vscode.DocumentHighlight[]>('vscode.executeDocumentHighlights', document.uri, position);
    for (const h of highlights ?? []) {
      add(new vscode.Location(document.uri, h.range));
    }
    const generated = await this.toGenerated(document, position);
    if (generated) {
      const refs = await vscode.commands.executeCommand<AnyLocation[]>('vscode.executeReferenceProvider', generated.uri, generated.range.start);
      for (const l of (refs ?? []).map(asLocation)) {
        // Matches inside generated files are the .jasync file again: keep those that map back, drop the others.
        const mapped = await this.toSource(l.uri, l.range);
        if (mapped) {
          add(mapped);
        }
      }
    }
    const all = [...found.values()];
    if (includeDeclaration) {
      return all;
    }
    const declaration = (await this.declarationKey(document, position)) ?? undefined;
    return declaration ? all.filter((l) => dedupeKey(l.uri.toString(), l.range.start.line, l.range.start.character) !== declaration) : all;
  }

  private async declarationKey(document: vscode.TextDocument, position: vscode.Position): Promise<string | undefined> {
    const defs = await vscode.commands.executeCommand<AnyLocation[]>('vscode.executeDefinitionProvider', document.uri, position);
    const first = defs?.map(asLocation)[0];
    return first ? dedupeKey(first.uri.toString(), first.range.start.line, first.range.start.character) : undefined;
  }

  // --- call hierarchy ---------------------------------------------------------------------------------------------

  private async prepareCallHierarchy(document: vscode.TextDocument, position: vscode.Position): Promise<vscode.CallHierarchyItem[] | undefined> {
    const generated = await this.toGenerated(document, position);
    if (!generated) {
      return undefined;
    }
    const items = await vscode.commands.executeCommand<vscode.CallHierarchyItem[]>('vscode.prepareCallHierarchy', generated.uri, generated.range.start);
    const mapped: vscode.CallHierarchyItem[] = [];
    for (const item of items ?? []) {
      const m = await this.mapItem(item);
      if (m) {
        mapped.push(m);
      }
    }
    return mapped;
  }

  /** The item as it is shown: one in a generated file becomes one in the .jasync file; others stay. */
  private async mapItem(item: vscode.CallHierarchyItem): Promise<vscode.CallHierarchyItem | undefined> {
    if (!this.isGeneratedFile(item.uri)) {
      return item;
    }
    const range = await this.toSource(item.uri, item.range);
    const selection = await this.toSource(item.uri, item.selectionRange);
    if (!range || !selection) {
      return undefined;
    }
    // The range must contain the selection range; both are only lines of a mapped statement.
    const mapped = new vscode.CallHierarchyItem(item.kind, item.name, item.detail ?? '', range.uri, range.range.union(selection.range), selection.range);
    this.origins.set(mapped, item);
    return mapped;
  }

  /**
   * The Java extension's item for one of ours, prepared again just now. VS Code keeps the sessions of the call
   * hierarchy commands by a number that every provider counts for itself, so an item that was prepared while our own
   * session was being created can share its number and be answered by us again (an endless recursion). A session
   * that is created right before it is used is the one that is registered under its number.
   */
  private async freshOrigin(item: vscode.CallHierarchyItem): Promise<vscode.CallHierarchyItem> {
    const known = this.origins.get(item) ?? item;
    const fresh = await vscode.commands.executeCommand<vscode.CallHierarchyItem[]>('vscode.prepareCallHierarchy', known.uri, known.selectionRange.start);
    return fresh?.find((i) => i.name === known.name) ?? fresh?.[0] ?? known;
  }

  private async incoming(item: vscode.CallHierarchyItem): Promise<vscode.CallHierarchyIncomingCall[]> {
    const origin = await this.freshOrigin(item);
    const calls = await vscode.commands.executeCommand<vscode.CallHierarchyIncomingCall[]>('vscode.provideIncomingCalls', origin);
    const result: vscode.CallHierarchyIncomingCall[] = [];
    for (const call of calls ?? []) {
      const from = await this.mapItem(call.from);
      if (!from) {
        continue;
      }
      const ranges: vscode.Range[] = [];
      for (const r of call.fromRanges) {
        const m = await this.toSource(call.from.uri, r);
        if (m) {
          ranges.push(m.range);
        }
      }
      result.push(new vscode.CallHierarchyIncomingCall(from, ranges));
    }
    return result;
  }

  private async outgoing(item: vscode.CallHierarchyItem): Promise<vscode.CallHierarchyOutgoingCall[]> {
    const origin = await this.freshOrigin(item);
    const calls = await vscode.commands.executeCommand<vscode.CallHierarchyOutgoingCall[]>('vscode.provideOutgoingCalls', origin);
    const result: vscode.CallHierarchyOutgoingCall[] = [];
    for (const call of calls ?? []) {
      const to = await this.mapItem(call.to);
      if (!to) {
        continue;
      }
      const ranges: vscode.Range[] = [];
      for (const r of call.fromRanges) {
        // The ranges are in the file of `item`, which is the generated one when `origin` is.
        const m = await this.toSource(origin.uri, r);
        if (m) {
          ranges.push(m.range);
        }
      }
      result.push(new vscode.CallHierarchyOutgoingCall(to, ranges));
    }
    return result;
  }

  dispose(): void {
    this.subscriptions.forEach((s) => s.dispose());
  }
}

/**
 * Resolves at once when the selection of `editor` is past the start of the document, otherwise at its first change,
 * or after `timeoutMs`. (A fixed delay was too short on slow machines: the redirect then used the first line.)
 */
function selectionSettled(editor: vscode.TextEditor, timeoutMs: number): Promise<void> {
  if (!editor.selection.active.isEqual(new vscode.Position(0, 0))) {
    return Promise.resolve();
  }
  return new Promise((resolve) => {
    const done = () => {
      clearTimeout(timer);
      listener.dispose();
      resolve();
    };
    const listener = vscode.window.onDidChangeTextEditorSelection((e) => {
      if (e.textEditor === editor) {
        done();
      }
    });
    const timer = setTimeout(done, timeoutMs);
  });
}
