import * as assert from 'assert';
import * as fs from 'fs';
import * as path from 'path';
import * as oniguruma from 'vscode-oniguruma';
import * as vsctm from 'vscode-textmate';
import { findBuiltinExtensions, findVSCodeExecutable } from '../vscodeLocator';

const root = path.resolve(__dirname, '..', '..', '..');

interface Token {
  text: string;
  scopes: string[];
}

describe('TextMate grammar', function () {
  this.timeout(30000);
  let grammar: vsctm.IGrammar;

  before(async function () {
    const builtin = process.env.VSCODE_BUILTIN_EXTENSIONS ?? findBuiltinExtensions(findVSCodeExecutable(), root);
    if (!builtin) {
      this.skip(); // the Java grammar that source.jasync includes belongs to VS Code
    }
    const javaGrammar = path.join(builtin, 'java', 'syntaxes', 'java.tmLanguage.json');
    const wasm = fs.readFileSync(path.join(root, 'node_modules', 'vscode-oniguruma', 'release', 'onig.wasm'));
    await oniguruma.loadWASM(wasm.buffer.slice(wasm.byteOffset, wasm.byteOffset + wasm.byteLength) as ArrayBuffer);
    const registry = new vsctm.Registry({
      onigLib: Promise.resolve({
        createOnigScanner: (sources: string[]) => new oniguruma.OnigScanner(sources),
        createOnigString: (s: string) => new oniguruma.OnigString(s),
      }),
      loadGrammar: async (scope: string) => {
        const file = scope === 'source.java' ? javaGrammar : scope === 'source.jasync' ? path.join(root, 'syntaxes', 'jasync.tmLanguage.json') : undefined;
        return file ? vsctm.parseRawGrammar(fs.readFileSync(file, 'utf8'), file) : null;
      },
    });
    const loaded = await registry.loadGrammar('source.jasync');
    assert.ok(loaded, 'the grammar loads');
    grammar = loaded;
  });

  function tokenize(code: string): Token[][] {
    let stack = vsctm.INITIAL;
    return code.split('\n').map((line) => {
      const result = grammar.tokenizeLine(line, stack);
      stack = result.ruleStack;
      return result.tokens.map((t) => ({ text: line.substring(t.startIndex, t.endIndex), scopes: t.scopes }));
    });
  }

  const scopesOf = (lines: Token[][], text: string): string[] | undefined => lines.flat().find((t) => t.text === text)?.scopes;

  it('scopes the async modifier on a method', () => {
    const lines = tokenize('public class A {\n  public async CompletableFuture<String> load() {\n    return null;\n  }\n}');
    assert.ok(scopesOf(lines, 'async')?.includes('storage.modifier.async.jasync'), JSON.stringify(lines[1]));
  });

  it('scopes async(cancellable) on a method', () => {
    const lines = tokenize('public class A {\n  public async(cancellable) CompletableFuture<String> load() {\n    return null;\n  }\n}');
    assert.ok(scopesOf(lines, 'async')?.includes('storage.modifier.async.jasync'), JSON.stringify(lines[1]));
    assert.ok(scopesOf(lines, 'cancellable')?.includes('storage.modifier.async.jasync'), JSON.stringify(lines[1]));
  });

  it('scopes async(cancellable) before the parameters of a lambda, and not a parameter named cancellable', () => {
    const lines = tokenize('class A {\n  void f() {\n    var a = async(cancellable) x -> x;\n    var b = async(cancellable) (x, y) -> x;\n    var c = async ( cancellable ) () -> 1;\n    var d = async(cancellable) (String s) -> s;\n    var e = async (cancellable) -> cancellable;\n  }\n}');
    const keyword = (t: Token) => t.scopes.includes('storage.modifier.async.jasync');
    for (const i of [2, 3, 4, 5]) {
      assert.ok(lines[i].some((t) => t.text === 'async' && keyword(t)), JSON.stringify(lines[i]));
      assert.ok(lines[i].some((t) => t.text === 'cancellable' && keyword(t)), JSON.stringify(lines[i]));
    }
    assert.ok(lines[6].some((t) => t.text === 'async' && keyword(t)), JSON.stringify(lines[6]));
    assert.ok(lines[6].every((t) => t.text !== 'cancellable' || !keyword(t)), JSON.stringify(lines[6]));
  });

  it('scopes async before a lambda, and not a call of a method named async', () => {
    const lines = tokenize('class A {\n  void f() {\n    var a = async () -> 1;\n    var b = async x -> x;\n    var c = async (x, y) -> { return x; };\n    int d = async(1);\n    int e = async (1);\n  }\n}');
    const keyword = (t: Token) => t.scopes.includes('storage.modifier.async.jasync');
    for (const i of [2, 3, 4]) {
      assert.ok(lines[i].some((t) => t.text === 'async' && keyword(t)), JSON.stringify(lines[i]));
    }
    for (const i of [5, 6]) {
      assert.ok(lines[i].every((t) => !keyword(t)), JSON.stringify(lines[i]));
    }
  });

  it('scopes await in an expression', () => {
    const lines = tokenize('class A {\n  void f() {\n    var x = await fetch();\n    foo(await bar());\n  }\n}');
    const awaits = lines.flat().filter((t) => t.text === 'await');
    assert.strictEqual(awaits.length, 2);
    assert.ok(awaits.every((t) => t.scopes.includes('keyword.control.await.jasync')));
  });

  it('scopes the await of a for loop over a stream', () => {
    const lines = tokenize('class A {\n  async void f(Publisher<String> p) {\n    for (await String s : p) {\n    }\n    for (await final var t : p) {\n    }\n  }\n}');
    for (const i of [2, 4]) {
      const awaits = lines[i].filter((t) => t.text === 'await');
      assert.strictEqual(awaits.length, 1);
      assert.ok(awaits[0].scopes.includes('keyword.control.await.jasync'), JSON.stringify(lines[i]));
    }
  });

  it('scopes the yield return of an async stream as keywords, and leaves the yield of a switch alone', () => {
    const lines = tokenize('class A {\n  async Flow.Publisher<Integer> f() {\n    yield return 1;\n    int k = switch (1) { default -> { yield 2; } };\n  }\n}');
    const scopesOf = (line: number, text: string) => lines[line].filter((t) => t.text === text).map((t) => t.scopes);
    const yieldReturn = scopesOf(2, 'yield')[0];
    const returnWord = scopesOf(2, 'return')[0];
    assert.ok(yieldReturn.some((s) => s.startsWith('keyword.control')), JSON.stringify(lines[2]));
    assert.ok(returnWord.some((s) => s.startsWith('keyword.control')), JSON.stringify(lines[2]));
    const switchYield = scopesOf(3, 'yield')[0];
    assert.ok(switchYield.some((s) => s.startsWith('keyword.control')), JSON.stringify(lines[3]));
  });

  it('scopes the yield return of an async stream lambda as keywords', () => {
    const lines = tokenize('class A {\n  Supplier<Flow.Publisher<Integer>> s = async () -> {\n    yield return await f();\n  };\n}');
    const scopesOf = (line: number, text: string) => lines[line].filter((t) => t.text === text).map((t) => t.scopes);
    assert.ok(scopesOf(1, 'async')[0].some((s) => s.startsWith('storage.modifier') || s.startsWith('keyword')), JSON.stringify(lines[1]));
    assert.ok(scopesOf(2, 'yield')[0].some((s) => s.startsWith('keyword.control')), JSON.stringify(lines[2]));
    assert.ok(scopesOf(2, 'return')[0].some((s) => s.startsWith('keyword.control')), JSON.stringify(lines[2]));
    assert.ok(scopesOf(2, 'await')[0].includes('keyword.control.await.jasync'), JSON.stringify(lines[2]));
  });

  it('scopes on after the operand of an await, and nowhere else', () => {
    const lines = tokenize('class A {\n  void f() {\n    var x = await fetch(1) on pool;\n    int on = 1;\n    foo(on, on);\n  }\n}');
    const keyword = (t: Token) => t.scopes.includes('keyword.control.await.jasync');
    const ons = lines[2].filter((t) => t.text === 'on');
    assert.strictEqual(ons.length, 1, JSON.stringify(lines[2]));
    assert.ok(keyword(ons[0]), JSON.stringify(lines[2]));
    assert.ok(lines.slice(3).flat().every((t) => !keyword(t)), JSON.stringify(lines.slice(3)));
    assert.ok(lines[2].some((t) => t.text === 'await' && t.scopes.includes('keyword.control.await.jasync')));
    assert.ok(lines[2].some((t) => t.text === 'fetch' && t.scopes.some((s) => s.startsWith('entity.name.function'))), JSON.stringify(lines[2]));
  });

  it('does not scope a variable named on inside the operand of an await', () => {
    const lines = tokenize('class A {\n  void f() {\n    int x = await foo(a, on + 1);\n    int y = await foo(on) on pool;\n  }\n}');
    const keyword = (t: Token) => t.scopes.includes('keyword.control.await.jasync');
    assert.ok(lines[2].filter((t) => t.text === 'on').every((t) => !keyword(t)), JSON.stringify(lines[2]));
    const ons = lines[3].filter((t) => t.text === 'on');
    assert.strictEqual(ons.length, 2, JSON.stringify(lines[3]));
    assert.ok(!keyword(ons[0]) && keyword(ons[1]), JSON.stringify(lines[3]));
  });

  it('keeps Java highlighting', () => {
    const lines = tokenize('class A {\n  String s = "x";\n}');
    assert.ok(scopesOf(lines, 'class')?.some((s) => s.startsWith('storage.modifier.java')), JSON.stringify(lines[0]));
    assert.ok(lines[1].some((t) => t.scopes.some((s) => s.startsWith('string.quoted.double.java'))));
  });

  it('does not scope async or await in comments and strings', () => {
    const lines = tokenize('class A {\n  // await async x\n  String s = "await it";\n  /* async await y */\n}');
    for (const t of lines.flat()) {
      assert.ok(!t.scopes.some((s) => s.endsWith('.jasync') && s !== 'source.jasync'), `${t.text}: ${t.scopes}`);
    }
  });

  it('does not scope names that are not the keywords', () => {
    const lines = tokenize('class A {\n  void f() {\n    int awaiting = 1;\n    asyncCount = 2;\n    x.await();\n  }\n}');
    for (const t of lines.flat()) {
      assert.ok(!t.scopes.some((s) => s.endsWith('.jasync') && s !== 'source.jasync'), `${t.text}: ${t.scopes}`);
    }
  });
});
