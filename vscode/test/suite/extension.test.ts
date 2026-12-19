import * as assert from 'assert';
import { execFileSync } from 'child_process';
import * as fs from 'fs';
import * as path from 'path';
import * as vscode from 'vscode';
import type { JavaAsyncApi } from '../../src/extension';
import { StopWatcher, FrameInfo } from '../../src/debugMapping';
import { GeneratedCodeLensProvider } from '../../src/generated';

const workspace = process.env.JAVAASYNC_TEST_WORKSPACE as string;
const greeter = vscode.Uri.file(path.join(workspace, 'src', 'main', 'jasync', 'demo', 'Greeter.jasync'));
const main = vscode.Uri.file(path.join(workspace, 'src', 'main', 'java', 'demo', 'Main.java'));
const generated = vscode.Uri.file(path.join(workspace, 'target', 'generated-sources', 'javaasync', 'demo', 'Greeter.java')).fsPath;

/** When each path from `root` down to `file` was created, relative to `root`: tells whether folders appeared at once. */
function creationTimes(root: string, file: string): string {
  const parts = path.relative(root, file).split(path.sep);
  const paths = parts.map((_, i) => path.join(root, ...parts.slice(0, i)));
  paths.push(file);
  const times = paths.map((p) => (fs.existsSync(p) ? fs.statSync(p).birthtimeMs : NaN));
  const first = times[0];
  return paths.map((p, i) => `${path.basename(p)}=${Math.round(times[i] - first)}`).join(' ');
}

/** True when the active editor shows `uri` with the cursor on a line containing `text`. */
function activeLineIn(uri: vscode.Uri, text: string): boolean {
  const active = vscode.window.activeTextEditor;
  return !!active && active.document.uri.fsPath === uri.fsPath && active.document.lineAt(active.selection.active.line).text.includes(text);
}

function describeActive(): string {
  const active = vscode.window.activeTextEditor;
  return active ? `${active.document.uri.fsPath}, line ${active.selection.active.line}: ${active.document.lineAt(active.selection.active.line).text.trim()}` : 'no active editor';
}

async function waitFor<T>(what: string, check: () => T | undefined | false | Promise<T | undefined | false>, timeoutMs = 90000, details?: () => string): Promise<T> {
  const end = Date.now() + timeoutMs;
  for (;;) {
    const value = await check();
    if (value) {
      return value;
    }
    if (Date.now() > end) {
      throw new Error(`Timed out waiting for ${what}${details ? ': ' + details() : ''}`);
    }
    await new Promise((r) => setTimeout(r, 250));
  }
}

async function replaceAll(uri: vscode.Uri, text: string): Promise<vscode.TextDocument> {
  const doc = await vscode.workspace.openTextDocument(uri);
  const edit = new vscode.WorkspaceEdit();
  edit.replace(uri, new vscode.Range(0, 0, doc.lineCount, 0), text);
  assert.ok(await vscode.workspace.applyEdit(edit));
  return doc;
}

const errors = (uri: vscode.Uri) => vscode.languages.getDiagnostics(uri).filter((d) => d.severity === vscode.DiagnosticSeverity.Error);

describe('JavaAsync extension', function () {
  let api: JavaAsyncApi;
  let original: string;

  before(async function () {
    const ext = vscode.extensions.getExtension('javaasync.javaasync');
    assert.ok(ext, 'the extension is installed in the test host');
    api = (await ext.activate()) as JavaAsyncApi;
    original = fs.readFileSync(greeter.fsPath, 'utf8');
  });

  afterEach(async () => {
    await vscode.commands.executeCommand('workbench.action.closeAllEditors', { rejectResultsOnDirty: false });
    fs.writeFileSync(greeter.fsPath, original);
  });

  it('registers the jasync language and its contributions', async () => {
    assert.ok((await vscode.languages.getLanguages()).includes('jasync'));
    const doc = await vscode.workspace.openTextDocument(greeter);
    assert.strictEqual(doc.languageId, 'jasync');
    const commands = await vscode.commands.getCommands(true);
    for (const c of ['javaasync.showGeneratedJava', 'javaasync.regenerateAll', 'javaasync.restartServer', 'javaasync.openSource']) {
      assert.ok(commands.includes(c), c);
    }
    const readonly = vscode.workspace.getConfiguration('files').get<Record<string, boolean>>('readonlyInclude', {});
    assert.strictEqual(readonly['**/generated-sources/javaasync/**'], true);
  });

  it('starts the language server on a JDK', async () => {
    await api.whenRunning();
    assert.strictEqual(api.state(), 'running');
    const jdk = api.jdk();
    assert.ok(jdk && jdk.version >= 25, 'a runtime was found: ' + JSON.stringify(jdk));
    assert.ok(fs.existsSync(jdk.java));
  });

  it('finds no version mismatch when the project uses the bundled compiler version', async () => {
    await api.whenRunning();
    assert.deepStrictEqual(await api.versionMismatches(), []);
  });

  it('shows errors while typing, with a link to the diagnostic codes, and clears them', async () => {
    await api.whenRunning();
    const doc = await vscode.workspace.openTextDocument(greeter);
    await vscode.window.showTextDocument(doc);
    await replaceAll(greeter, original.replace('return prefix + name;', 'return 42;'));
    assert.ok(doc.isDirty, 'nothing was saved');
    const d = await waitFor('a type error', () => errors(greeter)[0]);
    const code = d.code as { value: string; target: vscode.Uri };
    assert.strictEqual(code.value, 'JA0002');
    assert.ok(code.target.toString().includes('language-spec.md#diagnostic-codes'), String(code.target));
    assert.strictEqual(d.source, 'javaasync');
    assert.strictEqual(d.range.start.line, 8);

    await replaceAll(greeter, original);
    await waitFor('the errors to go', () => errors(greeter).length === 0);
  });

  it('reports syntax errors of incomplete code', async () => {
    await api.whenRunning();
    await vscode.window.showTextDocument(await vscode.workspace.openTextDocument(greeter));
    await replaceAll(greeter, original.replace('return prefix + name;', 'return prefix +'));
    const d = await waitFor('a syntax error', () => errors(greeter).find((e) => (e.code as { value: string })?.value === 'JA0001'));
    assert.strictEqual((d.code as { value: string }).value, 'JA0001');
  });

  it('generates Java on save, read-only and with a banner, and opens the source from it', async () => {
    await api.whenRunning();
    fs.rmSync(generated, { force: true });
    const doc = await vscode.workspace.openTextDocument(greeter);
    await vscode.window.showTextDocument(doc);
    await replaceAll(greeter, original.replace('Hello, ', 'Hi, '));
    assert.ok(await doc.save());
    await waitFor('the generated file', () => fs.existsSync(generated) && fs.readFileSync(generated, 'utf8').includes('Hi, '));
    const java = fs.readFileSync(generated, 'utf8');
    assert.ok(java.includes('@javaasync-generated source=Greeter.jasync'));
    assert.ok(fs.existsSync(generated + '.smap'));

    const genUri = vscode.Uri.file(generated);
    // vscode.executeCodeLensProvider fails with "Illegal argument" in this VS Code, so ask our provider directly.
    const genDoc = await vscode.workspace.openTextDocument(genUri);
    const lenses = new GeneratedCodeLensProvider().provideCodeLenses(genDoc);
    assert.strictEqual(lenses.length, 1);
    assert.ok(lenses[0].command?.title.includes('Greeter.jasync'), lenses[0].command?.title);

    await vscode.window.showTextDocument(await vscode.workspace.openTextDocument(genUri));
    try {
      await vscode.commands.executeCommand('javaasync.openSource', genUri);
    } catch (e) {
      throw new Error('openSource: ' + e);
    }
    await waitFor('the source to open', () => vscode.window.activeTextEditor?.document.uri.fsPath === greeter.fsPath);
  });

  it('shows the generated Java beside the source, at the matching line', async () => {
    await api.whenRunning();
    const doc = await vscode.workspace.openTextDocument(greeter);
    const editor = await vscode.window.showTextDocument(doc);
    const line = original.split('\n').findIndex((l) => l.includes('return prefix + name;'));
    editor.selection = new vscode.Selection(line, 0, line, 0);
    await vscode.commands.executeCommand('javaasync.showGeneratedJava');
    const shown = await waitFor('the generated file beside', () =>
      vscode.window.visibleTextEditors.find((e) => e.document.uri.fsPath === generated));
    assert.notStrictEqual(shown.viewColumn, editor.viewColumn);
    const text = shown.document.lineAt(shown.selection.active.line).text;
    assert.ok(text.includes('prefix'), `line ${shown.selection.active.line}: ${text}`);
  });

  it('regenerates everything on request', async () => {
    await api.whenRunning();
    fs.rmSync(generated, { force: true });
    const result = (await vscode.commands.executeCommand('javaasync.regenerateAll')) as { generated: number } | undefined;
    assert.ok(result && result.generated >= 1, JSON.stringify(result));
    await waitFor('the generated file', () => fs.existsSync(generated));
  });

  it('gives Java callers the generated classes, and rechecks them when the source changes', async function () {
    await api.whenRunning();
    await vscode.window.showTextDocument(await vscode.workspace.openTextDocument(greeter));
    await vscode.commands.executeCommand('javaasync.regenerateAll');
    const javaDoc = await vscode.workspace.openTextDocument(main);
    await vscode.window.showTextDocument(javaDoc);

    // Edits made before the Java server has imported the project are not checked again, so wait for it first.
    const java = vscode.extensions.getExtension('redhat.java');
    assert.ok(java, 'redhat.java is not installed');
    const javaApi = (await java.activate()) as { serverReady?: () => Promise<unknown> };
    await javaApi.serverReady?.();
    // A deliberate error proves that the Java server has looked at the file.
    const mainText = javaDoc.getText();
    await replaceAll(main, mainText.replace('System.out.println', 'int x = "text"; System.out.println'));
    await waitFor('the Java server to check Main.java', () => errors(main).find((d) => d.message.includes('String')), 180000, () => JSON.stringify(vscode.languages.getDiagnostics(main).map((d) => d.message)));
    await replaceAll(main, mainText);
    await waitFor('Main.java to compile against the generated Greeter', () => errors(main).length === 0, 120000);

    // Rename the method in the source: after saving, the generated class changes and the caller breaks.
    // The watcher tells, on failure, whether VS Code itself saw the generated file change (the Java server learns of
    // changes made outside the editor through such watchers).
    const seen: string[] = [];
    const watcher = vscode.workspace.createFileSystemWatcher('**/*');
    const record = (kind: string) => (u: vscode.Uri) => {
      if (/\.(java|probe)$/.test(u.fsPath)) {
        seen.push(kind + ' ' + path.relative(workspace, u.fsPath).replace(/\\/g, '/'));
      }
    };
    watcher.onDidChange(record('changed'));
    watcher.onDidCreate(record('created'));
    // A watcher on the generated folder itself: tells whether such a watcher works, and (with the one above) whether
    // VS Code passes its events to the other watchers, which is what the extension relies on for the Java server.
    const folderWatcher = vscode.workspace.createFileSystemWatcher(new vscode.RelativePattern(vscode.Uri.file(path.dirname(generated)), '*'));
    folderWatcher.onDidChange((u) => seen.push('folder watcher: changed ' + path.basename(u.fsPath)));
    folderWatcher.onDidCreate((u) => seen.push('folder watcher: created ' + path.basename(u.fsPath)));
    // Files written from outside VS Code, one at the root and one beside the generated file: on failure, the
    // events show whether the watcher works at all or misses only the generated folder.
    const probes = [path.join(workspace, 'root.probe'), path.join(path.dirname(generated), 'generated.probe')];
    await new Promise((r) => setTimeout(r, 1000));
    probes.forEach((p) => fs.writeFileSync(p, 'probe'));
    const doc = await vscode.workspace.openTextDocument(greeter);
    try {
      await replaceAll(greeter, original.replace('greetAsync', 'greetLater'));
      await doc.save();
      await waitFor('Main.java to break', () => errors(main).find((d) => d.message.includes('greetAsync')), 120000, () =>
        'generated file renamed: ' + (fs.existsSync(generated) && fs.readFileSync(generated, 'utf8').includes('greetLater')) +
        ', file events seen by VS Code: ' + JSON.stringify(seen) +
        ', created (ms since the first): ' + creationTimes(path.join(workspace, 'target'), generated) +
        ', Main.java diagnostics: ' + JSON.stringify(vscode.languages.getDiagnostics(main).map((d) => d.message)));
    } finally {
      watcher.dispose();
      folderWatcher.dispose();
      probes.forEach((p) => fs.rmSync(p, { force: true }));
      // Restore the source even on failure, so that the later tests start from the sample project.
      await replaceAll(greeter, original);
      await doc.save();
    }
    await waitFor('Main.java to compile again', () => errors(main).length === 0, 120000);
    await vscode.workspace.openTextDocument(main).then((d) => vscode.window.showTextDocument(d));
    await vscode.commands.executeCommand('workbench.action.files.revert');
  });

  it('answers hover, completion, definition, symbols, highlights, tokens and rename', async function () {
    await api.whenRunning();
    const doc = await vscode.workspace.openTextDocument(greeter);
    await vscode.window.showTextDocument(doc);
    const text = doc.getText();
    const at = (needle: string, delta = 0) => doc.positionAt(text.indexOf(needle) + delta);
    const run = <T>(command: string, ...args: unknown[]) => vscode.commands.executeCommand<T>(command, greeter, ...args);

    const hovers = await waitFor('a hover on await', async () => {
      const h = await run<vscode.Hover[]>('vscode.executeHoverProvider', at('await', 2));
      return h?.length ? h : undefined;
    });
    const markdown = hovers.flatMap((h) => h.contents).map((c) => (typeof c === 'string' ? c : c.value)).join('\n');
    assert.ok(markdown.includes('CompletableFuture<String> \u2192 String'), markdown);

    const local = await run<vscode.Hover[]>('vscode.executeHoverProvider', at('prefix + name', 2));
    assert.ok(local.map((h) => h.contents.map((c) => (typeof c === 'string' ? c : c.value)).join('')).join('').includes('String prefix'));

    const symbols = await run<vscode.DocumentSymbol[]>('vscode.executeDocumentSymbolProvider');
    assert.strictEqual(symbols[0].name, 'Greeter');
    assert.deepStrictEqual(symbols[0].children.map((s) => s.name), ['greetAsync']);

    const definitions = await run<(vscode.Location | vscode.LocationLink)[]>('vscode.executeDefinitionProvider', at('prefix + name', 2));
    const target = 'targetUri' in definitions[0] ? definitions[0].targetUri : definitions[0].uri;
    assert.strictEqual(path.basename(target.fsPath), 'Greeter.jasync');

    const highlights = await run<vscode.DocumentHighlight[]>('vscode.executeDocumentHighlights', at('prefix + name', 2));
    assert.strictEqual(highlights.length, 2);

    const legend = await run<vscode.SemanticTokensLegend>('vscode.provideDocumentSemanticTokensLegend');
    assert.ok(legend.tokenTypes.includes('method') && legend.tokenModifiers.includes('async'));
    const tokens = await run<vscode.SemanticTokens>('vscode.provideDocumentSemanticTokens');
    assert.ok(tokens.data.length >= 5 * 5, 'tokens: ' + tokens.data.length);

    const rename = await run<vscode.WorkspaceEdit>('vscode.executeDocumentRenameProvider', at('prefix + name', 2), 'greeting');
    assert.strictEqual(rename.get(greeter).length, 2);

    await replaceAll(greeter, original.replace('return prefix + name;', 'return prefix.'));
    const edited = doc.getText();
    const dot = doc.positionAt(edited.indexOf('prefix.') + 'prefix.'.length);
    const completions = await waitFor('members of a String', async () => {
      const list = await run<vscode.CompletionList>('vscode.executeCompletionItemProvider', dot, '.');
      return list?.items.length ? list : undefined;
    });
    const labels = completions.items.map((i) => (typeof i.label === 'string' ? i.label : i.label.label));
    assert.ok(labels.includes('toUpperCase') && labels.includes('length'), labels.slice(0, 20).join(','));
    assert.ok(!labels.includes('prefix'));
  });

  it('stops at a breakpoint set in a .jasync file, in the .jasync source', async function () {
    if (!vscode.extensions.getExtension('vscjava.vscode-java-debug')) {
      this.skip();
    }
    await api.whenRunning();
    const doc = await vscode.workspace.openTextDocument(greeter);
    await vscode.window.showTextDocument(doc);
    assert.ok(await doc.save() || !doc.isDirty);
    await waitFor('the generated file', () => fs.existsSync(generated));
    const line = original.split('\n').findIndex((l) => l.includes('return prefix + name;'));
    const breakpoint = new vscode.SourceBreakpoint(new vscode.Location(greeter, new vscode.Position(line, 0)));
    vscode.debug.addBreakpoints([breakpoint]);

    const frames: FrameInfo[] = [];
    const tracker = vscode.debug.registerDebugAdapterTrackerFactory('java', {
      createDebugAdapterTracker: () => {
        const watcher = new StopWatcher();
        return {
          onDidSendMessage: (m: unknown) => {
            const frame = watcher.onMessage(m);
            if (frame) {
              frames.push(frame);
            }
          },
        };
      },
    });
    try {
      const folder = vscode.workspace.workspaceFolders?.[0];
      const started = await vscode.debug.startDebugging(folder, { type: 'java', name: 'JavaAsync test', request: 'launch', mainClass: 'demo.Main' });
      assert.ok(started, 'the debug session started');
      const top = await waitFor('the program to stop at the breakpoint', () => frames[0], 120000, () => JSON.stringify(frames));
      assert.strictEqual(top.path.toLowerCase().replace(/\\/g, '/'), greeter.fsPath.toLowerCase().replace(/\\/g, '/'));
      assert.strictEqual(top.line, line + 1);
    } finally {
      tracker.dispose();
      vscode.debug.removeBreakpoints([breakpoint]);
      await vscode.debug.stopDebugging();
    }
  });

  describe('navigation between .jasync and Java', function () {
    const gen = vscode.Uri.file(generated);

    before(async function () {
      await api.whenRunning();
      await vscode.window.showTextDocument(await vscode.workspace.openTextDocument(greeter));
      await vscode.commands.executeCommand('javaasync.regenerateAll');
      await waitFor('the generated file', () => fs.existsSync(generated));
      // The Java server imports the project slowly: wait until it resolves a call into the generated class.
      const javaDoc = await vscode.workspace.openTextDocument(main);
      await vscode.window.showTextDocument(javaDoc);
      const at = javaDoc.positionAt(javaDoc.getText().indexOf('greetAsync') + 2);
      await waitFor('the Java server to resolve greetAsync', async () => {
        const d = await vscode.commands.executeCommand<(vscode.Location | vscode.LocationLink)[]>('vscode.executeDefinitionProvider', main, at);
        return d?.length ? d : undefined;
      }, 180000);
    });

    it('opens the .jasync source when go to definition from Java lands in generated code', async () => {
      const javaDoc = await vscode.workspace.openTextDocument(main);
      const editor = await vscode.window.showTextDocument(javaDoc);
      const pos = javaDoc.positionAt(javaDoc.getText().indexOf('greetAsync') + 2);
      editor.selection = new vscode.Selection(pos, pos);
      await vscode.commands.executeCommand('editor.action.revealDefinition');
      // An editor can become active a moment before its new selection is applied: wait for both.
      await waitFor('the .jasync source at the method', () => activeLineIn(greeter, 'greetAsync'), 30000, describeActive);
    });

    it('does not redirect when the setting is off', async () => {
      const config = vscode.workspace.getConfiguration('javaasync');
      await config.update('navigation.redirectGeneratedToSource', false, vscode.ConfigurationTarget.Workspace);
      try {
        const javaDoc = await vscode.workspace.openTextDocument(main);
        const editor = await vscode.window.showTextDocument(javaDoc);
        const pos = javaDoc.positionAt(javaDoc.getText().indexOf('greetAsync') + 2);
        editor.selection = new vscode.Selection(pos, pos);
        await vscode.commands.executeCommand('editor.action.revealDefinition');
        await waitFor('the generated file', () => vscode.window.activeTextEditor?.document.uri.fsPath === gen.fsPath, 30000);
        await new Promise((r) => setTimeout(r, 800));
        assert.strictEqual(vscode.window.activeTextEditor?.document.uri.fsPath, gen.fsPath);
      } finally {
        await config.update('navigation.redirectGeneratedToSource', undefined, vscode.ConfigurationTarget.Workspace);
      }
    });

    it('goes from .jasync to JDK classes through the Java extension', async () => {
      const doc = await vscode.workspace.openTextDocument(greeter);
      await vscode.window.showTextDocument(doc);
      const pos = doc.positionAt(doc.getText().indexOf('completedFuture') + 3);
      const defs = await waitFor('a definition of completedFuture', async () => {
        const d = await vscode.commands.executeCommand<(vscode.Location | vscode.LocationLink)[]>('vscode.executeDefinitionProvider', greeter, pos);
        return d?.length ? d : undefined;
      }, 120000);
      const uri = 'targetUri' in defs[0] ? defs[0].targetUri : defs[0].uri;
      assert.ok(uri.scheme === 'jdt' || /CompletableFuture\.(java|class)$/.test(uri.path), uri.toString());
      assert.ok(uri.path.includes('CompletableFuture'), uri.toString());
    });

    it('finds references to a .jasync method from Java and maps generated matches back', async () => {
      const doc = await vscode.workspace.openTextDocument(greeter);
      await vscode.window.showTextDocument(doc);
      const pos = doc.positionAt(doc.getText().indexOf('greetAsync') + 2);
      const refs = await waitFor('references to greetAsync', async () => {
        const r = await vscode.commands.executeCommand<vscode.Location[]>('vscode.executeReferenceProvider', greeter, pos);
        return r?.some((l) => l.uri.fsPath === main.fsPath) ? r : undefined;
      }, 120000);
      assert.ok(!refs.some((l) => l.uri.fsPath === gen.fsPath), 'no match inside the generated file');
      assert.ok(refs.some((l) => l.uri.fsPath === greeter.fsPath), 'the declaration, mapped back to the source');
    });

    it('shows the call hierarchy of a .jasync method, with callers in Java', async function () {
      this.timeout(400000);
      const doc = await vscode.workspace.openTextDocument(greeter);
      await vscode.window.showTextDocument(doc);
      const pos = doc.positionAt(doc.getText().indexOf('greetAsync') + 2);
      const items = await waitFor('a call hierarchy item', async () => {
        const i = await vscode.commands.executeCommand<vscode.CallHierarchyItem[]>('vscode.prepareCallHierarchy', greeter, pos);
        return i?.length ? i : undefined;
      }, 120000);
      assert.strictEqual(items[0].name.replace(/\(.*/, ''), 'greetAsync');
      assert.strictEqual(items[0].uri.fsPath, greeter.fsPath);
      const calls = await vscode.commands.executeCommand<vscode.CallHierarchyIncomingCall[]>('vscode.provideIncomingCalls', items[0]);
      assert.ok(calls.some((c) => c.from.uri.fsPath === main.fsPath), JSON.stringify(calls.map((c) => c.from.uri.fsPath)));
    });

    it('lets the Java test extension discover tests written in .jasync', async function () {
      if (!vscode.extensions.getExtension('vscjava.vscode-java-test')) {
        this.skip();
      }
      const testSource = vscode.Uri.file(path.join(workspace, 'src', 'test', 'jasync', 'demo', 'GreeterTest.jasync'));
      const testGenerated = vscode.Uri.file(path.join(workspace, 'target', 'generated-test-sources', 'javaasync', 'demo', 'GreeterTest.java'));
      await vscode.window.showTextDocument(await vscode.workspace.openTextDocument(testSource));
      await vscode.commands.executeCommand('javaasync.regenerateAll');
      await waitFor('the generated test', () => fs.existsSync(testGenerated.fsPath));
      interface Item { fullName?: string; label?: string; uri?: string; children?: Item[] }
      const names = (items: Item[]): string[] => items.flatMap((i) => [i.fullName ?? i.label ?? '', ...names(i.children ?? [])]);
      const found = await waitFor('vscode-java-test to find greetsTwice', async () => {
        const items = await vscode.commands.executeCommand<Item[]>('java.execute.workspaceCommand', 'vscode.java.test.findTestTypesAndMethods', testGenerated.toString());
        return items && names(items).some((n) => n.includes('greetsTwice')) ? items : undefined;
      }, 180000, () => 'tests are found in the generated Java only');
      // The test items point to the generated Java; opening one lands in the source through the redirect.
      assert.ok(found.length > 0);
      const doc = await vscode.workspace.openTextDocument(testGenerated);
      const line = doc.getText().split('\n').findIndex((l) => l.includes('greetsTwice'));
      await vscode.window.showTextDocument(doc, { selection: new vscode.Range(line, 5, line, 5) });
      await waitFor('the test source at the test method', () => activeLineIn(testSource, 'greetsTwice'), 30000, describeActive);
    });
  });

  it('restarts the server on command', async () => {
    await api.whenRunning();
    const before = api.client();
    await vscode.commands.executeCommand('javaasync.restartServer');
    await api.whenRunning();
    await waitFor('a new running server', () => api.state() === 'running' && api.client() !== before);
  });

  it('starts the server again, with backoff, when it dies', async function () {
    await api.whenRunning();
    const before = api.client();
    killServer();
    await waitFor('the server to restart', () => api.state() === 'running' && api.client() && api.client() !== before, 60000);
    // It works again.
    await vscode.window.showTextDocument(await vscode.workspace.openTextDocument(greeter));
    await replaceAll(greeter, original.replace('return prefix + name;', 'return 42;'));
    await waitFor('a type error from the new server', () => errors(greeter)[0]);
  });
});

/** Kills the language server's process (found by its jar on the command line). */
function killServer(): void {
  if (process.platform === 'win32') {
    execFileSync('powershell.exe', [
      '-NoProfile',
      '-Command',
      "Get-CimInstance Win32_Process | Where-Object { $_.CommandLine -like '*javaasync-language-server*' -and $_.Name -like 'java*' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }",
    ]);
  } else {
    execFileSync('pkill', ['-f', 'javaasync-language-server']);
  }
}
