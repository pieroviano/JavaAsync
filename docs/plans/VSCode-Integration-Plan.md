# JavaAsync --- VS Code Integration Plan

## 1. Goal

Make `async`/`await` feel like part of Java when working in Visual Studio Code:

-   `.jasync` files are edited with the same quality as `.java` files.
    That means highlighting, errors as you type, hover, completion and go-to-definition.
-   Java files call async methods declared in `.jasync` files with no extra steps.
    Completion, type checking and navigation work.
-   **Run**, **Debug** and **Test** in VS Code work on a project that mixes both kinds of
    file, and the generated code behaves exactly as the command-line build does.
-   Breakpoints can be set in `.jasync` files, and stepping stops there.
-   The same project builds from the command line and in CI with Maven, and later Gradle.
    The editor uses the same compiler as the build.

"Transparent" means the developer never runs the transpiler by hand and never edits generated code.
They rarely need to look at it either.

### Non-goals for the first release

-   Refactorings across languages, such as renaming a Java method from a `.jasync`
    caller, or the other way around. Rename stays within `.jasync` files in v1.
-   Formatting of `.jasync` files.
-   Editors other than VS Code. The language server uses LSP, so other editors can be
    added later at low cost, but they are not tested.
-   Gradle in the first release. Gradle is phase 7.

## 2. Starting point

What the compiler offers today, at version 0.2.0-SNAPSHOT:

| Asset | Where | Use for the IDE |
|---|---|---|
| ANTLR parser with error recovery | `javaasync-grammar` | Parsing while the user types |
| `Desugarer` + `OffsetMap`: a plain-Java view of a `.jasync` file, with offsets mapped both ways | `compiler/semantic` | javac can analyze `.jasync` code; positions map back exactly |
| `JavacAttribution`: javac `JavacTask` on the desugared view, against a classpath | `compiler/semantic` | Types, elements and scopes for hover, completion and definition |
| `Diagnostic` with codes JA0xxx–JA9xxx, line and column | `compiler` | Editor diagnostics |
| Generated code marks states with `// line N` comments | `transform` | Starting point for a line map |
| CLI `-d out [-cp path] files...`, which writes nothing if any input has errors | `cli/Main` | Not enough for an IDE (see phase 1) |

Missing:

-   a machine-readable mapping from generated code to source;
-   compilation that tolerates errors;
-   an incremental, in-memory API;
-   a build plugin;
-   any editor integration.

## 3. Architecture

```
┌────────────────────────── VS Code ───────────────────────────┐
│  javaasync extension (TypeScript)                            │
│   ├─ language "jasync": TextMate grammar (embeds source.java),│
│   │  snippets, language configuration                         │
│   ├─ starts the JavaAsync language server (LSP over stdio)   │
│   ├─ debug glue: breakpoints in .jasync, generated → source  │
│   └─ generated-file UX: read-only, "open source" redirect    │
│                                                              │
│  redhat.java (jdt.ls) + vscode-java-debug  ◄── unchanged     │
│   compiles .java + generated .java, runs/debugs/tests        │
└──────────────────────────────────────────────────────────────┘
          │ LSP                              ▲ files on disk
          ▼                                  │
┌───────────── JavaAsync language server (Java 17+) ──────────────┐
│  lsp4j front end                                                │
│  javaasync-compiler IDE API:                                    │
│   - parse + desugar + javac analysis per keystroke (debounced)  │
│   - diagnostics, hover, completion, definition, symbols         │
│   - on save: generate state-machine Java + source map ──────────┘
│     into the generated-sources folder
└─────────────────────────────────────────────────────────────────┘

Command line / CI:  javaasync-maven-plugin
  generate-sources → target/generated-sources/javaasync
  (process-classes → inject the SMAP debug mapping into classes, see phase 5)
```

### Key decision: two views of each `.jasync` file

1.  **The state-machine Java**, the real output, is what jdt.ls sees and compiles.
    -   Run, Debug, Test and calls from Java files therefore use the real code.
    -   The method signature is unchanged by the transformation, so Java callers
        type-check correctly.
2.  **The desugared view**, which the compiler already uses for type checking, is what
    the language server analyzes for editing features inside `.jasync` files.
    -   Locals stay locals.
    -   Positions map back exactly through `OffsetMap`.
    -   No `$frame.` rewriting interferes.

Generated Java is written to disk only when a file is **saved** and compiles without errors.
-   While the user types, Java callers see the last good version. This matches how
    annotation processors behave in jdt.ls.
-   Errors in the `.jasync` file still show immediately, because they come from the
    language server.

### Alternatives considered and rejected

| Alternative | Why rejected |
|---|---|
| A javac plugin or annotation processor over `.java` files containing `async`/`await` | `async`/`await` are not valid Java syntax. jdt.ls uses the Eclipse compiler (ECJ), which reports syntax errors and never runs javac plugins. Annotation processors cannot rewrite method bodies anyway. |
| Teaching jdt.ls to parse `.jasync`, as Groovy-Eclipse patches JDT | Depends heavily on JDT internals, must be redone for every jdt.ls release, and requires a fork of the Java extension. |
| Putting the *desugared* view in the generated-sources folder | jdt.ls compiles and runs what it sees. Run and Debug would execute stubs that throw, so the behavior would differ from the real build. |
| Forwarding every request to jdt.ls through the generated state-machine Java | The rewritten code hides locals as `$frame.x`, positions move around, and the file goes stale whenever the source has errors. It remains useful for one narrow case: navigation out of a `.jasync` file into binary types (phase 6). |

## 4. Open questions to settle first (phase 0 spikes)

Each spike is a small throw-away experiment, and each answer changes the design.
They run before any production code.

| # | Question | How to check | If the answer is no |
|---|---|---|---|
| S1 | Does jdt.ls (m2e) pick up `target/generated-sources/javaasync` added by a Maven plugin as a source root? Does it recompile when the language server rewrites a file there? | Minimal Maven project, a plugin calling `project.addCompileSourceRoot`, and lifecycle mapping metadata (`META-INF/m2e/lifecycle-mapping-metadata.xml`). Edit the generated file from outside VS Code and watch the Problems view and Run. | Use `build-helper-maven-plugin` `add-source`, or the extension adds the folder to `java.project.sourcePaths` for unmanaged folders. |
| S2 | Does vscode-java-debug honor JSR-45 `SourceDebugExtension` (SMAP)? Can it bind breakpoints and show stack frames in a non-`.java` file? | Compile a class by hand, inject an SMAP with ASM, then set a breakpoint in the mapped `.jasync` file. The `contributes.breakpoints` entry for the language is required. | Phase 5 uses fallback B: the extension mirrors `.jasync` breakpoints to generated lines and shows `// line N`. |
| S3 | Can the extension get the resolved classpath and source roots of the project that owns a file? The candidate is `java.execute.workspaceCommand` → `java.project.getClasspaths`, as used by vscode-java-test. | Call it from a scratch extension on a Maven project and on an unmanaged folder. | The language server reads the classpath from the Maven plugin's output (`target/javaasync/classpath.txt`). |
| S4 | Is javac analysis fast enough per keystroke? | Time `JavacAttribution` on a 500-line `.jasync` file with a Spring-sized classpath, cold and warm, reusing one `JavacFileManager`. | Analyze only the changed method body with the rest of the class as stubs, or debounce longer and show syntax errors first. |
| S5 | Which Java runtime runs the server? It needs `jdk.compiler`. Does the JRE embedded in redhat.java include it? | Inspect the embedded runtime's `release` and `java --list-modules`. | Require a JDK 17+ (setting `javaasync.jdk.home`, then `JAVA_HOME`, then `java.jdt.ls.java.home`) and report a clear error. |

## 5. Implementation phases

### Phase 0 --- Spikes and decisions

-   [ ] Run spikes S1–S5 and record the results in this file.
-   [ ] Decide the debugging strategy: SMAP or breakpoint mirroring.
-   [ ] Decide the layout of the repository's new modules. Proposed:
    -   `javaasync-language-server`: a Maven module that depends on the compiler and lsp4j;
    -   `javaasync-maven-plugin`: a Maven module;
    -   `vscode/`: the TypeScript extension, built with npm, so not part of the Maven reactor.

### Phase 1 --- Compiler support for tools

The compiler must serve an editor. A one-shot CLI is not enough.

-   [ ] **IDE API** in `javaasync.compiler.ide`, a stable public package:
    -   `Workspace`: holds the open documents (in memory) and the files on disk, plus the classpath and source path;
    -   `analyze(uri)`: returns diagnostics and a `SemanticModel` handle;
    -   `generate(uri)`: returns the Java text and a source map.
-   [ ] **Error-tolerant analysis**:
    -   diagnostics for a file with syntax errors come from ANTLR error recovery;
    -   semantic analysis runs on the methods that parsed;
    -   the analysis never throws on incomplete input.

    Test with a fuzz-style suite that deletes random tokens from every test case.
-   [ ] **Source map** for the generated code:
    -   every verbatim token keeps its origin offset (`render()` already copies tokens one by one);
    -   synthesized statements map to the source statement they come from;
    -   hoisted variables map to their declarations.

    Emit it as a JSON sidecar `Name.java.jasyncmap` and as a JSR-45 SMAP string (stratum `JavaAsync`).
    Golden tests on the existing `EquivalenceTest` cases.
-   [ ] **Positions API** on the desugared view:
    -   element at offset, type at offset, scope at offset (`Trees.getScope`);
    -   all reported in source offsets through `OffsetMap`.
-   [ ] **CLI**: add `--source-map` and `--diagnostics=json`, without changing the default output format.
-   [ ] **Generated-file header**: keep the existing comment that names the source. Add a
    marker the extension can detect (`// @javaasync-generated source=...`).

Done when: the API is covered by unit tests, and the existing 139 tests still pass on JDK 17/21/25.

### Phase 2 --- Build integration (Maven)

-   [ ] `javaasync-maven-plugin`, goal `generate` (phase `generate-sources`):
    -   reads `src/main/jasync` (configurable) and `src/test/jasync` for goal `generate-test`;
    -   writes to `target/generated-sources/javaasync`;
    -   adds that folder as a compile source root;
    -   classpath = the project's compile classpath;
    -   regenerates only when a source is newer than its output or the classpath changed.
-   [ ] m2e lifecycle mapping metadata (`runOnIncremental=true`, `runOnConfiguration=true`)
    and Plexus BuildContext change notification, so that jdt.ls runs the goal on Maven
    project import and on incremental builds (per S1).
-   [ ] Write the resolved classpath to `target/javaasync/classpath.txt` for the language
    server, if S3 fails.
-   [ ] Integration tests with `maven-invoker-plugin`:
    -   a mixed project where a `.java` caller uses a `.jasync` async method;
    -   `mvn test` passes;
    -   generated code compiles with `-Werror`.
-   [ ] Document the usage in README and in `docs/build-integration.md`.

Done when: `mvn verify` builds a mixed project from a clean checkout, and VS Code with
only redhat.java (no JavaAsync extension yet) imports it with zero errors in the `.java` files.

### Phase 3 --- VS Code extension: minimum viable integration

-   [ ] Extension skeleton in `vscode/`:
    -   TypeScript, `vscode-languageclient`;
    -   esbuild bundle;
    -   `extensionDependencies: ["redhat.java"]`.
-   [ ] Language contribution:
    -   language id `jasync`, extension `.jasync`, with an icon;
    -   language configuration (brackets, comments, indentation rules copied from Java);
    -   TextMate grammar that includes `source.java` and adds the `async` modifier and
        `await` operator scopes;
    -   snippets (`asyncm`: async method; `awaitv`: `var x = await ...;`).
-   [ ] Language server process:
    -   the extension bundles the server jar and starts it with the JDK found per S5;
    -   it restarts the server on crash, with backoff;
    -   output channel `JavaAsync` and a trace setting.
-   [ ] **Diagnostics as you type**:
    -   debounced at about 300 ms;
    -   JA codes link to `language-spec.md#diagnostic-codes` through `codeDescription`.
-   [ ] **Generate on save**:
    -   the server writes the generated Java into the folder the build uses (from S1),
        only when the file has no errors;
    -   jdt.ls picks the change up and Java callers are re-checked.
    -   The same path serves projects without a build tool: the generated folder is added
        to `java.project.sourcePaths`.
-   [ ] **Generated-file experience**:
    -   `files.readonlyInclude` for the generated folder;
    -   an editor banner or CodeLens "Generated from Foo.jasync --- open source";
    -   optional `search.exclude`.
-   [ ] Commands:
    -   `JavaAsync: Show Generated Java` (side by side, cursor synchronized through the source map);
    -   `JavaAsync: Regenerate All`;
    -   `JavaAsync: Restart Language Server`.
-   [ ] Tests:
    -   extension tests with `@vscode/test-electron`, on a sample workspace in `vscode/test-fixtures`;
    -   language server tests in-process with lsp4j.

Done when: in a sample Maven project, the user writes a `.jasync` file and sees its errors
live, then saves. A Java class calling it gets completion and compiles, and **Run** and
**Debug** work, with stepping in the generated Java for now.

### Phase 4 --- Language features inside `.jasync`

All of these use the desugared view and javac, with positions mapped by `OffsetMap`.

-   [ ] Hover: the element signature and Javadoc (`Elements.getDocComment` for sources;
    none for binaries in v1). On `await e`, show the awaited type
    `CompletionStage<T> → T`.
-   [ ] Completion:
    -   identifiers in scope: locals, parameters, fields, methods, and types from imports;
    -   members after `.` (`Elements.getAllMembers` of the receiver type, filtered by accessibility);
    -   the keywords `async` and `await`, only where they are legal (await only inside an async method body);
    -   auto-import of types from the classpath index, which comes later.
-   [ ] Signature help for method calls.
-   [ ] Go to definition:
    -   within the file;
    -   into other `.jasync` and `.java` sources on the source path;
    -   into binaries in phase 6.
-   [ ] Document symbols / outline, folding ranges, document highlights.
-   [ ] Semantic tokens, so `async`/`await` and locals color consistently with Java's
    semantic highlighting.
-   [ ] Quick fixes for common JA codes, for example:
    -   "make this method async";
    -   "change return type to `CompletableFuture<T>`";
    -   "move `await` out of this construct" (refer to the spec).
-   [ ] Rename of locals and parameters within a `.jasync` file.

Done when: the user can write a non-trivial `.jasync` method without looking at Java
files for names or types. The latency budget is met: under 150 ms at the 95th
percentile for completion and under 500 ms for diagnostics on a 500-line file.

### Phase 5 --- Debugging in `.jasync` sources

Plan A (if S2 succeeds): **JSR-45 SMAP**

-   [ ] Classes compiled by the Maven build: goal `process-classes` injects the
    `SourceDebugExtension` attribute from the source map. This needs ASM, as a build-time
    dependency only, so generated code still needs no runtime library.
-   [ ] Classes compiled by jdt.ls: ECJ cannot add SMAP. Either:
    -   the extension runs the same injector on jdt.ls output after each build (via
        `java.onDidProjectsImport` or watching the output folder);
    -   or, if that is not reliable, fall back to plan B for runs started from VS Code.
-   [ ] `contributes.breakpoints` for `jasync`; verify step over, step into, exception
    breakpoints and stack frames that show `Foo.jasync:42`.

Plan B (fallback): **breakpoint mirroring**

-   [ ] The extension translates each breakpoint in a `.jasync` file to the first generated
    line for that statement (through the source map) and registers it with
    `vscode.debug.addBreakpoints`. These breakpoints are hidden from the user and kept in
    sync on edit and on regeneration.
-   [ ] When a debug session stops in a generated file, the extension offers "open
    source at line N", or navigates there automatically, depending on a setting.

For both plans:

-   [ ] Variables:
    -   hoisted locals appear as `$frame.x`;
    -   document this in v1;
    -   evaluate later a debug adapter proxy that flattens `$frame` into the locals view
        (it is not part of the first release).
-   [ ] Async call stacks: document how to read `lambda$method$N` frames; VS Code cannot
    reconstruct logical async stacks in v1.

Done when: a breakpoint set in a `.jasync` file hits, and stepping across an `await` lands
on the next source statement, at least for runs launched from VS Code (plan B) or for both
VS Code runs and `mvn` builds (plan A).

### Phase 6 --- Navigation across Java and JavaAsync

-   [ ] From Java to `.jasync`: when go-to-definition opens a generated file, redirect to
    the source declaration through the source map. The extension listens to
    `window.onDidChangeActiveTextEditor` for files carrying the generated marker; a
    setting controls this, on by default.
-   [ ] From `.jasync` to binaries and the JDK: ask jdt.ls through
    `vscode.executeWorkspaceSymbolProvider` / `vscode.executeDefinitionProvider` on a
    generated location, so `jdt://` class-file views open as they do for Java.
-   [ ] Find references and call hierarchy from `.jasync` declarations:
    -   combine the server's own results in `.jasync` files with jdt.ls results on the
        generated Java, mapped back;
    -   drop matches inside generated files.
-   [ ] Test Explorer: tests written in `.jasync` (JUnit methods in `src/test/jasync`) run
    through the generated classes. Verify that vscode-java-test discovers them and maps
    results back to source lines.

### Phase 7 --- Packaging, Gradle, release

-   [ ] Gradle plugin (`dev.javaasync` or similar): a source set extension, a generate
    task wired before `compileJava`, and Buildship support for jdt.ls. Same integration
    tests as Maven.
-   [ ] Extension packaging:
    -   `vsce package` with the server jar bundled;
    -   one platform-independent VSIX;
    -   a CI job that builds and tests the extension on Windows, Linux and macOS.
-   [ ] Version alignment: the extension warns when the project's
    `javaasync-maven-plugin` version differs from the bundled compiler, because the
    generated code may differ.
-   [ ] Publish:
    -   VS Code Marketplace and Open VSX;
    -   the Maven plugin to Maven Central (this needs signing and a namespace, to be decided).
-   [ ] Documentation:
    -   `docs/vscode.md` (setup, settings, limitations);
    -   a README section and a sample workspace.

## 6. Testing strategy

| Layer | Tests |
|---|---|
| Compiler IDE API | Unit tests; golden source maps; fuzzed partial input (no exceptions, stable diagnostics) |
| Language server | In-process lsp4j tests of each request, with positions written as markers in test sources |
| Maven plugin | `maven-invoker-plugin` projects: mixed sources, incremental regeneration, test sources, SMAP presence |
| Extension | `@vscode/test-electron` on fixture workspaces with redhat.java installed: diagnostics appear, saving regenerates, Java callers compile, breakpoints bind |
| Performance | Benchmark of analysis latency on large files, in CI, against the latency budget |
| Manual release checklist | Fresh VS Code profile: install, open sample, edit, run, debug, test |

## 7. Risks

| Risk | Impact | Mitigation |
|---|---|---|
| jdt.ls does not reliably notice regenerated files or new source roots (S1) | Java callers show stale errors | Write through the VS Code workspace file system API so watchers fire; offer the "Regenerate All" and "Java: Clean Workspace" commands; document this |
| vscode-java-debug ignores SMAP (S2) | No native source-level debugging | Plan B breakpoint mirroring; contribute SMAP support upstream to java-debug as a separate effort |
| javac analysis is too slow on large classpaths (S4) | Laggy editing | Reuse the file manager and symbol caches; analyze per method; debounce |
| Server needs a full JDK (S5) | Setup friction | Clear first-run check and setting; documented in `docs/vscode.md` |
| Two analyzers (javac in the server, ECJ in jdt.ls) disagree on edge cases | An error in one place but not the other | The generated Java is authoritative for the build; add the cases to the test suite when found |
| Saving with errors leaves Java callers on the old signature | Confusing transient errors in `.java` files | Status bar item "JavaAsync: generated code out of date (n errors)" |
| Upstream API changes in redhat.java commands | Broken classpath or navigation | Pin minimum versions; integration tests against the current and previous releases |

## 8. Definition of done (first release of the VS Code integration)

-   [ ] A Maven project mixing `.java` and `.jasync` opens in VS Code with redhat.java and
    the JavaAsync extension, and shows no false errors.
-   [ ] Editing a `.jasync` file gives live diagnostics, hover, completion, definition,
    outline and quick fixes for the common JA codes.
-   [ ] Saving updates the generated code. Java callers see the change without manual steps.
-   [ ] Run, Debug and Test from VS Code use the generated code. Breakpoints in `.jasync`
    files hit (plan A or B).
-   [ ] `mvn verify` from the command line produces the same generated code as the editor.
-   [ ] Extension and plugin are documented, tested in CI on three operating systems, and
    published.

## 9. Suggested order and size

| Phase | Depends on | Relative size |
|---|---|---|
| 0 Spikes | --- | S |
| 1 Compiler support | 0 | L |
| 2 Maven plugin | 1 (source roots), S1 | M |
| 3 Extension MVP | 1, 2 | M |
| 4 Language features | 3 | L |
| 5 Debugging | 1 (source map), S2 | M |
| 6 Navigation | 4 | M |
| 7 Packaging, Gradle, release | 3--6 | M |

Phases 4 and 5 can run in parallel once phase 3 is done.
