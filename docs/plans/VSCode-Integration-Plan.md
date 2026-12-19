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
┌───────────── JavaAsync language server (Java 25+) ──────────────┐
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
| S5 | Which Java runtime runs the server? It needs `jdk.compiler`. Does the JRE embedded in redhat.java include it? | Inspect the embedded runtime's `release` and `java --list-modules`. | Require a JDK 25+ (setting `javaasync.jdk.home`, then `JAVA_HOME`, then `java.jdt.ls.java.home`) and report a clear error. |

### Phase 0 results

Run on 2026-12-18 on Windows 11 with VS Code 1.148.0, redhat.java 1.59.0 (jdt.ls 1.64.0, embedded
JRE 25.0.5), vscode-java-debug 0.60.1 (java-debug 0.53.2), and JDK 17.0.21 / 25.0.5. The spike code
was throw-away and is not in the repository. Live VS Code checks ran the installed VS Code with a
scratch test extension (`--extensionTestsPath`, separate user-data and extensions folders).
The first live run ended after 13 s, before jdt.ls was ready, for an unknown reason. The four
runs after it completed normally; extension tests in phase 3 should allow for this.

**S1 --- confirmed (live).** A scratch Maven plugin, goal `generate` bound to `generate-sources`,
that writes `target/generated-sources/javaasync/demo/Gen.java` and calls
`project.addCompileSourceRoot`, with embedded `META-INF/m2e/lifecycle-mapping-metadata.xml`
(`runOnIncremental` and `runOnConfiguration` true, no groupId/artifactId in the filter):
-   On import, jdt.ls ran the goal: `Gen.java` existed, the folder was listed as a source path
    (`java.project.getSettings`, `java.project.listSourcePaths`), and `Main.java` calling `Gen.hello()`
    had no errors.
-   Rewriting `Gen.java` with plain file I/O from outside VS Code (renaming `hello` to `hello2`) produced
    the error in `Main.java` within about 2 s; restoring the file cleared it within 1--2 s (polled every second).
-   Deleting `Gen.java` made jdt.ls's incremental build run the goal again, which recreated it.
-   jdt.ls compiles into the Maven output folder (`outputPath` = `target/classes`), and a debug launch
    of a class whose source is in the generated folder ran (see S2).
-   Not tested: Plexus `BuildContext` (the spike did not use it and did not need it), a multi-module
    project, and Gradle. The redhat.java setting `java.project.sourcePaths` states that it does not
    affect Maven or Gradle projects, so the fallback in the table applies only to unmanaged folders.

**S2 --- confirmed (live), with conditions.** A `.jasync` file was compiled with the existing CLI, the
generated Java was put in the generated-sources folder of a Maven project open in VS Code, and after
jdt.ls compiled it, an SMAP (default stratum `JavaAsync`, file path
`src/main/jasync/demo/Hello.jasync`, hand-written line map) was injected with ASM into the ECJ class files.
A scratch extension contributing `breakpoints: [{language: "jasync"}]` set a breakpoint on a `.jasync` line
and started a `java` launch:
-   VS Code sent `setBreakpoints` for the `.jasync` source to java-debug; the breakpoint was verified and hit.
    java-debug finds the class by parsing the `.jasync` file with JDT's recovering parser
    (`BreakpointLocationLocator` resolves `demo.Hello` despite `async`/`await` syntax errors; also checked
    offline), then calls `Method.locationsOfLine(int)`, which uses the class's default stratum.
-   Stack frames showed `Hello.jasync` with source lines (inside the state-machine lambda, `run` and
    `main`), and the path resolved to the file in `src/main/jasync`: java-debug uses
    `sourcePaths(null)` and the default stratum, and the project-relative SMAP path was found by the
    project source container. A package-relative path (`demo/Hello.jasync`) was not tried in VS Code.
-   Step over from the breakpoint stopped on a generated line the hand-written SMAP did not map, shown
    with line 0 and no source. The real source map must map **every** generated line, including the
    state-machine scaffolding, or stepping shows "unknown source".
-   Control run without SMAP: java-debug reported the `.jasync` breakpoint as verified, but it never hit
    (it was bound to line 10 of the generated Java). "Verified" therefore proves nothing; tests must check hits.
-   JDI alone (javac-compiled class with the same SMAP): `defaultStratum` = `JavaAsync`, breakpoints by
    `.jasync` line bind and hit, frames report `Hello.jasync` lines.
-   Inferred, not tested: with default stratum `JavaAsync`, breakpoints set in the generated `.java`
    file no longer bind at the right lines, because java-debug always uses the default stratum.
    Hot code replace with injected classes was not tested.
-   ECJ output has no SMAP. It only worked because the spike injected after jdt.ls's build; every jdt.ls
    rebuild of the class drops the attribute again.

**S3 --- confirmed (live).** `java.execute.workspaceCommand` → `java.project.getClasspaths` with
arguments `(uri, JSON.stringify({scope: "runtime" | "test"}))` returns
`{projectRoot, classpaths, modulepaths}`; redhat.java also exports it as `api.getClasspaths(uri, {scope})`
(extension API 0.14), with an `onDidClasspathUpdate` event.
-   It works for a `.jasync` file URI (returns the owning Maven project), the project folder, and an
    unmanaged folder (returns its `lib/*.jar` and a `bin` folder in jdt.ls's workspace storage).
-   The result includes the project's own output folder (`target/classes`); the test scope adds
    `target/test-classes`. Source roots come from `java.project.getSettings` with the key
    `org.eclipse.jdt.ls.core.sourcePaths`.
-   Correction to the table: vscode-java-test 0.47.0 does not call it; redhat.java itself (Lombok support)
    and vscode-java-dependency do. The `classpath.txt` fallback is not needed.

**S4 --- confirmed, provided the file manager is reused.** A generated 615-line `.jasync` file with
35 async methods (loops, try/catch, two awaits each, Spring and Jackson types) against a 111-jar
Spring Boot 3.4 classpath (web, webflux, data-jpa, test), timed in one JVM on JDK 25 (JDK 17 and the
embedded JRE gave similar numbers):

| Measurement | Cold (first call) | Warm |
|---|---|---|
| `JavaAsyncCompiler.compile` (whole pipeline, new file manager per call, as today) | 2.6 s (8.0 s on the embedded JRE) | 0.63--0.75 s |
| `JavacAttribution.attribute` alone (new file manager per call) | --- | 0.5--0.64 s |
| Parse + validate + desugar (ANTLR) | --- | 25--55 ms |
| javac parse + analyze of the desugared view, **one reused** `StandardJavaFileManager` | 0.3--0.4 s (first call on the new file manager) | 85--130 ms |
| Same, new file manager per call | --- | 280--370 ms |

-   Only the first row is a true cold start; the other rows ran after it in the same JVM.
-   Reusing the file manager (the jar index of the classpath) saves about 200--250 ms per analysis. With
    it, front end plus javac is about 120--170 ms warm, within the 500 ms diagnostics budget.
-   Not measured separately: the semantic-model `Collector`, estimated at about 150--200 ms from the
    difference between rows 2 and 5 (inferred); and state-machine generation, about 100 ms
    (difference between rows 1 and 2). Neither is needed per keystroke for diagnostics alone.
-   The phase 1 IDE API must keep one file manager per classpath and invalidate it when the classpath
    changes. The server should warm up once at start, because the first call is slow.

**S5 --- confirmed.** The JRE embedded in redhat.java 1.59.0 (`jre/25.0.5.1-win32-x86_64`, Eclipse JustJ)
lists `jdk.compiler` in its `release` file and in `java --list-modules`, and the JavaAsync compiler ran
end to end on it (`ToolProvider.getSystemJavaCompiler()` non-null; S4 numbers).
-   Only the platform-specific redhat.java packages embed a JRE. The folder layout is not an API and changes
    with each JRE update. The server therefore looks for a runtime in this order: `javaasync.jdk.home`,
    `java.jdt.ls.java.home`, the embedded JRE (`<redhat.java>/jre/*/bin/java`), then `JAVA_HOME`,
    and checks for `jdk.compiler` before starting.
-   Not checked: the embedded JRE on Linux and macOS packages.

**Decisions**

-   **Debugging: plan A (SMAP) for Maven builds and VS Code runs.**
    -   The Maven plugin injects the SMAP at `process-classes`.
    -   In VS Code, the extension (through the language server) re-injects the SMAP into the classes
        jdt.ls writes to `target/classes` after each build.
    -   Plan A is the only plan that gives `.jasync` stack frames, and S2 showed java-debug needs no changes.
    -   Plan B (breakpoint mirroring) stays a documented fallback, built only if phase 5 shows that
        injecting after jdt.ls builds is unreliable (a launch racing the injection, hot code replace).
-   **SMAP content:** default stratum `JavaAsync`, the file path relative to the project root
    (`src/main/jasync/...`), and every generated line mapped, including scaffolding.
-   **Module layout:** as proposed, plus one module for the class-file step:
    -   `javaasync-language-server`: a Maven module that depends on the compiler and lsp4j.
    -   `javaasync-maven-plugin`: a Maven module, packaging `maven-plugin`, with embedded
        `META-INF/m2e/lifecycle-mapping-metadata.xml` as tested in S1.
    -   `javaasync-smap`: a small Maven module with the ASM-based `SourceDebugExtension` injector, used by
        the Maven plugin and the language server. The compiler stays free of ASM: it only produces the
        SMAP text (phase 1).
    -   `vscode/`: the TypeScript extension, built with npm, outside the Maven reactor.

## 5. Implementation phases

### Phase 0 --- Spikes and decisions

-   [x] Run spikes S1–S5 and record the results in this file (section 4, "Phase 0 results").
-   [x] Decide the debugging strategy: SMAP or breakpoint mirroring.
    -   Plan A (SMAP) for both Maven builds and VS Code runs. Plan B is a fallback only (see the decisions in section 4).
-   [x] Decide the layout of the repository's new modules. Proposed:
    -   `javaasync-language-server`: a Maven module that depends on the compiler and lsp4j;
    -   `javaasync-maven-plugin`: a Maven module;
    -   `vscode/`: the TypeScript extension, built with npm, so not part of the Maven reactor.

    Decided as proposed, plus `javaasync-smap` (the ASM-based SMAP injector shared by the plugin and the server).

### Phase 1 --- Compiler support for tools

The compiler must serve an editor. A one-shot CLI is not enough.

-   [x] **IDE API** in `javaasync.compiler.ide`, a stable public package:
    -   `Workspace`: holds the open documents (in memory) and the files on disk, plus the classpath and source path;
    -   `analyze(uri)`: returns diagnostics and a `SemanticModel` handle;
    -   `generate(uri)`: returns the Java text and a source map.

    Done as follows (see the Javadoc of `Workspace`, `Analysis`, `Generated`):
    -   `analyze(uri)` returns an `Analysis`: `problems()` (a `Diagnostic` with a `Range` of source offsets),
        and the position queries. It is not a `SemanticModel`: that class serves the state-machine generator and
        only covers async methods, so the handle exposes `elementAt`, `typeAt` and `scopeAt` instead.
    -   `analyze` reports syntax errors, async/await rule errors and javac errors. It does **not** report the
        restrictions found while generating (JA9xxx): `generate(uri)` does, and so the extension should call it
        on save.
    -   One javac file manager is kept per class path (S4). The URIs of `file:` documents are normalized.
    -   `generate` compiles all documents together. If another document has errors that this one does not depend
        on, it still gets its Java; if it needs the broken one, it gets none.
    -   Documents on disk are the `*.jasync` files under the source roots, re-read when their time or size changes.
        The workspace does not watch files: the caller sets documents, and each `analyze` rescans the roots.
-   [x] **Error-tolerant analysis**:
    -   diagnostics for a file with syntax errors come from ANTLR error recovery;
    -   semantic analysis runs on the methods that parsed;
    -   the analysis never throws on incomplete input.

    Test with a fuzz-style suite that deletes random tokens from every test case.

    Done as follows:
    -   A method that has an error, or contains one, is replaced in the desugared view by a stub body
        (`{ throw new Error(); }`), so that the rest of the file is analyzed; javac then reports against the
        stub-free parts. javac runs with `-XDshould-stop.ifError=ATTR` so that it attributes after errors (flow analysis, e.g. missing return, is reported only when there are no other errors: with FLOW, javac 17 fails an assertion in `Flow` on the trees of erroneous code). The
        javac messages for syntax errors are dropped when the ANTLR parser has reported errors in the file.
    -   Semantic errors that come from a broken part (cascades) are not filtered: they can show up next to the
        syntax error.
    -   `AsyncValidator` now tolerates the trees of incomplete code (methods without body or parts).
    -   javac itself can fail an assertion on the trees of some incomplete code (seen on JDK 17, e.g. "Unexpected tree:
        switch"). `Workspace.analyze` catches it, retries without the documents that have syntax errors, and
        otherwise reports `Analysis.failure()` with only the parser problems. On code that parses, a failure is a bug.
    -   `FuzzTest` deletes, repeats and cuts off random tokens of the examples, the `EquivalenceTest` scenarios
        and a small file, and checks that nothing throws, that no failure happens on code that parses, and that every
        problem is inside the text. The default run is short; `-DfuzzRounds=300` (JDK 25) and `-DfuzzRounds=120` (JDK 17) were run once.
-   [x] **Source map** for the generated code:
    -   every verbatim token keeps its origin offset (`render()` already copies tokens one by one);
    -   synthesized statements map to the source statement they come from;
    -   hoisted variables map to their declarations.

    Emit it as a JSON sidecar `Name.java.jasyncmap` and as a JSR-45 SMAP string (stratum `JavaAsync`).
    Golden tests on the existing `EquivalenceTest` cases.

    Done as follows (`SourceMap`, `SourceMapRecorder`, `SourceMapTest`):
    -   The map is **line-based**: for each generated line, the source line (JSR-45 is line-based too). Column
        and token offsets are not mapped; editing features use the desugared view, which maps exactly. The plan
        item about tokens keeping their offset is therefore met only at line granularity.
    -   Every generated line is mapped (S2): copied statements map to their own lines; synthesized lines
        (await, jumps, state dispatch) to the statement they were made for; `case N: {` and its closing line to
        that state; hoisted fields and constants to the declaration; the frame, the loop and the catch to the
        method's name line; the final `}` to the method's closing brace. Lines outside async methods keep their
        line, shifted by the two header lines (which map to line 1).
    -   Golden files: `golden/examples/**/*.java.jasyncmap` and `.java.smap` for the examples, and
        `golden/sourcemap/EquivalenceCase.java.jasyncmap` for all `EquivalenceTest` scenarios, which are
        compiled as one file (`EquivalenceTest.sourceText()`). `-DupdateGolden=true` rewrites them.
    -   Properties checked for all of those: all lines mapped, to existing lines, and a generated line that
        equals a source line occurring once in the source maps to that line.
    -   The SMAP uses only forms with an increment of 1 (`s#1:g` and `s#1,n:g`; Phase 5 added the file id `#1`, without
        which JDI rejects the map). Not tested in a debugger in this phase; injecting it is phase 2 and 5.
-   [x] **Positions API** on the desugared view:
    -   element at offset, type at offset, scope at offset (`Trees.getScope`);
    -   all reported in source offsets through `OffsetMap`.

    Done as follows: `Analysis.elementAt` (name, kind, description, type, range, declaration `Location` in
    another or the same `.jasync` document), `typeAt` (for `await e` the awaited type, as the range of the whole
    expression), `scopeAt` (locals and parameters, members of the enclosing classes, enclosing class and method).
    The helper that stands in for `await` never shows up. Not done: declarations in `.java` files of the
    project (the workspace only has `.jasync` sources; phase 6).
-   [x] **CLI**: add `--source-map` and `--diagnostics=json`, without changing the default output format.
    -   `--source-map` writes `Name.java.jasyncmap` next to each generated file. `--diagnostics=json` prints one
        JSON document on standard output and nothing on standard error (the "both generate" conflict message stays
        text, on standard error). The SMAP string is not a CLI output: it needs the source path in the project,
        so the Maven plugin and the language server get it from `SourceMap.toSmap`.
-   [x] **Generated-file header**: keep the existing comment that names the source. Add a
    marker the extension can detect (`// @javaasync-generated source=...`).
    -   The second header line is `// @javaasync-generated source=Name.jasync` (file name only, as in the first
        line, so that the output does not depend on the directory it was built from). The golden files changed by
        that line.

Done when: the API is covered by unit tests, and the existing 139 tests still pass on JDK 25.

### Phase 2 --- Build integration (Maven)

-   [x] `javaasync-maven-plugin`, goal `generate` (phase `generate-sources`):
    -   reads `src/main/jasync` (configurable) and `src/test/jasync` for goal `generate-test`;
    -   writes to `target/generated-sources/javaasync`;
    -   adds that folder as a compile source root;
    -   classpath = the project's compile classpath;
    -   regenerates only when a source is newer than its output or the classpath changed.

    Done as follows (`javaasync-maven-plugin`, `Generator`, `GenerateMojo`, `GenerateTestMojo`):
    -   Class path: the compile class path (test class path for `generate-test`). Not in the plan, but
        needed: the project's own `.java` sources are put on javac's source path (`useSourcePath`, default true),
        because a `.jasync` file that uses a class of the same module sees no compiled class at
        `generate-sources`. This needed a new `CompilerOptions.sourcePath` and a `-sourcepath` option of the
        CLI (`javaasync-compiler`). Errors in a `.java` file that javac reads this way are reported at that file.
    -   Incremental: not "newer than the output" per file, because all files are translated together (they may
        refer to each other). One SHA-256 fingerprint of the `.jasync` files (size, time), the class path entries,
        the `.java` files of the source path, the plugin version and the encoding is kept in
        `target/javaasync/generate.properties`; the run is skipped when it is unchanged and all outputs exist. The
        project's own class output is left out of the fingerprint (it changes with every compile). Outputs with
        the same content are not rewritten, and outputs of deleted sources are removed.
    -   Extra files next to each generated `Name.java`: `Name.java.jasyncmap` and `Name.java.smap`, the input of
        `inject-smap`.
    -   Extra goals, from the S2 decision (plan A): `inject-smap` (`process-classes`) and `inject-test-smap`
        (`process-test-classes`), using the new module `javaasync-smap` (ASM `SourceDebugExtension` injector; ASM
        is a dependency of the plugin only). They are idempotent: a class that has the same SMAP is not rewritten.
    -   Build detail: `maven-plugin-plugin` 3.15.1 reads the class files of the dependencies with its own ASM,
        which does not know the Java 25 class files; the plugin build overrides its `asm` dependency.
-   [x] m2e lifecycle mapping metadata (`runOnIncremental=true`, `runOnConfiguration=true`)
    and Plexus BuildContext change notification, so that jdt.ls runs the goal on Maven
    project import and on incremental builds (per S1).
    -   `generate` and `generate-test` run on import and incremental builds; `inject-*smap` are `ignore`d (the
        language server injects there, phase 5). Errors become markers through `BuildContext.addMessage`, and the output
        folder is refreshed with `BuildContext.refresh`.
    -   Not tested in VS Code in this phase: only the metadata format of S1 was reused. The first real import of
        this plugin by jdt.ls is for phase 3/5. `plexus-build-api` 0.0.7 (the `org.sonatype` one that m2e
        supports) with `plexus-utils` 3.5.1: Maven 3.9 does not export `plexus-utils` to plugins.
-   [x] Write the resolved classpath to `target/javaasync/classpath.txt` for the language
    server, if S3 fails.
    -   Not needed: S3 succeeded, the extension gets the classpath from `java.project.getClasspaths`.
-   [x] Integration tests with `maven-invoker-plugin`:
    -   a mixed project where a `.java` caller uses a `.jasync` async method;
    -   `mvn test` passes;
    -   generated code compiles with `-Werror`.

    Done as follows (`javaasync-maven-plugin/src/it`): `mixed` (main and test `.jasync`, a `.java` caller, a `.jasync`
    file that uses a `.java` class of the module, `-Xlint:all -Werror`, release 17, built twice; the second build
    must find everything up to date; its JUnit tests read the `SourceDebugExtension` of the main and test classes)
    and `broken` (the build fails with the error at file and line). The ITs install the plugin into
    `target/local-repo` and read everything else from the normal local repository
    (`maven.repo.local.tail`).
-   [x] Document the usage in README and in `docs/build-integration.md`.

Done when: `mvn verify` builds a mixed project from a clean checkout, and VS Code with
only redhat.java (no JavaAsync extension yet) imports it with zero errors in the `.java` files.

-   The first half is met (the `mixed` IT, from the clone in `target/it`). The second half, importing in VS Code,
    was not run in this phase.

### Phase 3 --- VS Code extension: minimum viable integration

-   [x] Extension skeleton in `vscode/`:
    -   TypeScript, `vscode-languageclient`;
    -   esbuild bundle;
    -   `extensionDependencies: ["redhat.java"]`.
-   [x] Language contribution:
    -   language id `jasync`, extension `.jasync`, with an icon;
    -   language configuration (brackets, comments, indentation rules copied from Java);
    -   TextMate grammar that includes `source.java` and adds the `async` modifier and
        `await` operator scopes;
    -   snippets (`asyncm`: async method; `awaitv`: `var x = await ...;`).
-   [x] Language server process:
    -   the extension bundles the server jar and starts it with the JDK found per S5;
    -   it restarts the server on crash, with backoff;
    -   output channel `JavaAsync` and a trace setting.
-   [x] **Diagnostics as you type**:
    -   debounced at about 300 ms;
    -   JA codes link to `language-spec.md#diagnostic-codes` through `codeDescription`.
-   [x] **Generate on save**:
    -   the server writes the generated Java into the folder the build uses (from S1),
        only when the file has no errors;
    -   jdt.ls picks the change up and Java callers are re-checked.

    Done as follows: the server writes `Name.java`, `Name.java.jasyncmap` and `Name.java.smap` (the same files
    and content as the Maven plugin) to `target/generated-sources/javaasync` (`generated-test-sources` for test
    sources), and does not rewrite a file whose content is unchanged. The restrictions that only generation
    finds (JA9xxx) are published as diagnostics after a save and forgotten at the next edit.
    `Regenerate All` also deletes generated files (by the marker) that no source produces any more.
    -   The same path serves projects without a build tool: the generated folder is added
        to `java.project.sourcePaths`.
-   [x] **Generated-file experience**:
    -   `files.readonlyInclude` for the generated folder;
    -   an editor banner or CodeLens "Generated from Foo.jasync --- open source";
    -   optional `search.exclude`.

    Done, with two differences. `files.readonlyInclude` is set through `configurationDefaults` of the extension, not
    by editing the user's settings. `search.exclude` is **not done** (it was optional). For a folder without a
    build tool the extension does not change `java.project.sourcePaths` on its own: it asks once per folder
    (and, when the setting is empty, adds `src/main/java` or `src` with it, because the setting replaces what
    Java would find by itself). That prompt has no automated test.
-   [x] Commands:
    -   `JavaAsync: Show Generated Java` (side by side, cursor synchronized through the source map);
    -   `JavaAsync: Regenerate All`;
    -   `JavaAsync: Restart Language Server`.
-   [x] Tests:
    -   extension tests with `@vscode/test-electron`, on a sample workspace in `vscode/test-fixtures`;
    -   language server tests in-process with lsp4j.

Done when: in a sample Maven project, the user writes a `.jasync` file and sees its errors
live, then saves. A Java class calling it gets completion and compiles, and **Run** and
**Debug** work, with stepping in the generated Java for now.

Done as follows (details):

-   **Server** (`javaasync-language-server`): lsp4j 1.0.0 over stdio; a shaded jar
    `javaasync-language-server-<version>-all.jar`. Besides LSP it has `javaasync/configure` (projects, class
    paths, folders), `javaasync/generateAll`, `javaasync/generatedLocation` and `javaasync/sourceLocation`
    (source and generated lines in both directions, from the `.jasyncmap` files). All compiler work runs on one
    thread. Diagnostics are debounced (default 300 ms, `--debounce=`); a change in one document refreshes the other
    open documents of its project. Each project has one class path, the test scope (so a main source can see test
    classes; the build catches that). `javaasync.lsp.ServerTest` has 24 tests over a real JSON-RPC connection
    (in-process pipes).
-   **Class path:** the extension asks redhat.java (`api.getClasspaths(uri, {scope: 'test'})`, spike S3) once its
    server is ready, per project folder (nearest `pom.xml`/Gradle/`.classpath` above a `.jasync` file), and again on
    `onDidClasspathUpdate`. Until then the server analyzes without a class path.
-   **Extension** (`vscode/`): TypeScript, esbuild bundle, `vscode-languageclient` 9. The server jar is copied from the
    Maven build into `server/` by `npm run build` (needs `npm run build-server` once, JDK 25). JDK discovery is
    `src/jdk.ts` (S5); restarts with backoff 1, 2, 4 ... 30 s, five failures in a row; output channel `JavaAsync`;
    `javaasync.trace.server`.
-   **Not in Phase 3:** hover, completion, definition (Phase 4); debugging glue (Phase 5; only the `breakpoints`
    contribution for `jasync` is already there, as in spike S2). The server does not watch the file system for
    changes of `.jasync` files outside the editor, except for the `didChangeWatchedFiles` events that the client
    sends; and the generation of one document compiles all documents (slow for very large projects).
-   **Tests that ran** (Windows, JDK 25, VS Code 1.148.0, redhat.java 1.59.0): `ServerTest`; `npm run test:unit`
    (19, including the grammar against VS Code's own Java grammar); `npm run test:integration` (10 tests in a real
    VS Code: diagnostics with code links, syntax errors, generate on save, banner, open source, show generated Java
    beside, regenerate all, Java caller compiles against the generated class and breaks and recovers when the
    method is renamed, restart command, restart after killing the server process). Not tested: Linux and macOS,
    multi-root workspaces, multi-module Maven projects, Gradle, a folder without a build tool.
-   **Run and Debug** from VS Code were not exercised in an automated test in this phase; only that Java compiles against
    the generated classes (which is what they run). Debugging in `.jasync` files is Phase 5.
-   **Test notes:** `vscode.executeCodeLensProvider` fails with "Illegal argument" in VS Code 1.148, so the test calls
    the provider directly. Diagnostics of the Java server come under the real path of a file, not under a
    Windows 8.3 short name, so the test folder is created under the real path.

### Phase 4 --- Language features inside `.jasync`

All of these use the desugared view and javac, with positions mapped by `OffsetMap`.

-   [x] Hover: the element signature and Javadoc (`Elements.getDocComment` for sources;
    none for binaries in v1). On `await e`, show the awaited type
    `CompletionStage<T> → T`.
    -   Done as planned. The hover on the `await` keyword shows `CompletableFuture<String> → String` (the real
        operand type, not always `CompletionStage`); elsewhere it shows the declaration, the declaring type and the
        Javadoc (`{@code}`, `{@link}` and the block tags are turned into Markdown), and for an expression without
        a name its type. Types are shown without package names.
-   [x] Completion:
    -   identifiers in scope: locals, parameters, fields, methods, and types from imports;
    -   members after `.` (`Elements.getAllMembers` of the receiver type, filtered by accessibility);
    -   the keywords `async` and `await`, only where they are legal (await only inside an async method body);
    -   auto-import of types from the classpath index, which comes later.
    -   How it works: the document is analyzed again with the word at the cursor replaced by a name
        (`__jacursor__`), so that `list.` parses; if that still does not parse, the same with `;`, `()` or `();`
        added (ordered by what follows the cursor). The answer is read from the javac tree of that copy, which is
        thrown away. Only the method that holds the cursor is attributed; the bodies of all other methods (and of
        the other documents) are replaced by a stub, so the cost does not grow with the file.
    -   Types offered in a scope: the package of the file, `java.lang` and the imports (also `import p.*`). Types
        of the class path that are not imported are not offered (needs the class-path index; Phase 6, with the
        auto-import).
    -   Limit: if the method that holds the cursor has other syntax errors, there is nothing to offer (an async
        method with syntax errors is replaced by a stub in the analysis, as in Phase 1). Plain Java methods are
        more tolerant.
    -   `await` is offered in the body of an async method, `async` where members are declared; Java keywords by
        context (statement or member).
-   [x] Signature help for method calls.
    -   Works for methods and constructors, in complete and unfinished calls (`f(a, `); it lists all overloads
        with the resolved one (or the first that fits) active, and the argument at the cursor. Trigger
        characters `(` and `,`.
-   [x] Go to definition:
    -   within the file;
    -   into other `.jasync` and `.java` sources on the source path;
    -   into binaries in phase 6.
    -   `.java` files are found by the name of the type in the Java source folders of the project (by default
        `src/main/java` and `src/test/java`; the extension sends the folders of redhat.java in
        `ProjectConfig.javaSourceRoots`), then the member is located by a light scanner, not a parser:
        methods by name and parameter count, fields, enum constants, nested types. Binaries (jars, the JDK) have
        no answer yet.
-   [x] Document symbols / outline, folding ranges, document highlights.
    -   Folding ranges are computed from the text, so they work while the code has errors. Symbols and highlights
        need the analysis; highlights are not offered inside a method that has syntax errors.
-   [x] Semantic tokens, so `async`/`await` and locals color consistently with Java's
    semantic highlighting.
    -   Types: namespace, class, interface, enum, enumMember, typeParameter, parameter, variable, property,
        method, keyword. Modifiers: declaration, static, readonly, deprecated and `async` (a new one, declared in
        `semanticTokenModifiers`, for methods that are declared `async`, also at their calls).
-   [x] Quick fixes for common JA codes, for example:
    -   "make this method async";
    -   "change return type to `CompletableFuture<T>`";
    -   "move `await` out of this construct" (refer to the spec).
    -   Done: Change the return type to `CompletableFuture<T>` (JA1004, boxes primitives, `void` becomes `Void`,
        converts `CompletionStage`/`Future`, adds the import); Remove `async` (JA1001, JA1002, JA1003); Remove
        `synchronized` (JA1006); Remove the `throws` clause (JA1005); Add `await` (JA0002 "incompatible types:
        CompletableFuture<..> cannot be converted", in an async body, with parentheses where needed); Import a
        JDK type (JA0002 "cannot find symbol", for about 20 common names); Make the method async (where `await`
        is used in a method that is not async: adds `async`, wraps the return type, adds the import).
    -   Not done: "move `await` out of this construct" (JA1009, JA1010). There is no automatic edit that keeps the
        meaning; the diagnostic links to the specification.
-   [x] Rename of locals and parameters within a `.jasync` file.
    -   `prepareRename` refuses everything else, names that are not identifiers or are keywords, `async`,
        `await`, `var`, names that start with `$` (JA1011), and names that are already declared where the variable
        is used. It does not check that the new name hides a field that the code uses in the scope of the variable.

Done when: the user can write a non-trivial `.jasync` method without looking at Java
files for names or types. The latency budget is met: under 150 ms at the 95th
percentile for completion and under 500 ms for diagnostics on a 500-line file.

-   **Latency** (`LatencyTest`; a 565-line file with 38 async methods against a class path of the 30 jars of the
    server, JDK 25, a Windows laptop with other work running, 25 requests after 3 warm-up ones, over real
    JSON-RPC, each request right after an edit; two runs):

    | Request | p50 | p95 |
    |---|---|---|
    | completion after `.` | 85-113 ms | 152-190 ms |
    | completion of a name | 72-75 ms | 96-216 ms |
    | signature help | 40-45 ms | 58-60 ms |
    | hover right after an edit (full analysis) | 73-76 ms | 85-93 ms |
    | hover, go to definition after the diagnostics (the analysis is reused) | 1 ms | 2-4 ms |
    | semantic tokens | 21-29 ms | 32-105 ms |
    | diagnostics, after the debounce | about 96 ms | not measured per request |

    The budget is met for diagnostics (500 ms) and at the median for completion; at the 95th percentile
    completion is at the limit (150 ms) and exceeded in some runs by a few tens of milliseconds, on this noisy
    machine. Not measured: a file that uses large libraries (Spring Boot, S4), Linux and macOS.
    What made the difference: ANTLR with SLL prediction first (the parse of 565 lines went from about 70 to 8 ms),
    and analyzing only the method with the cursor for completion and signatures (about 40 ms instead of 100).
    A request that arrives while the diagnostics of the previous edit are running waits for them (one compiler
    thread), up to the analysis time.
-   **Not done in this phase:** completion of members of a method that has other syntax errors, of types of the
    class path that are not imported, and of static imports; go to definition into jars and the JDK; rename of
    fields, methods and types (and across files); quick fixes for JA1007-JA1011 and JA9xxx; `textDocument/formatting`
    and `inlayHint`. The JA9xxx restrictions are still only reported on save.
-   **Tests:** `EditorFeaturesTest` (20, compiler API, with `|` markers), `FeaturesTest` (30, over JSON-RPC: every
    request, with refusals), `LatencyTest`, and one more integration test in VS Code 1.148 (hover, symbols,
    definition, highlights, tokens, rename and completion through the `vscode.execute*Provider` commands).

### Phase 5 --- Debugging in `.jasync` sources

Plan A (S2 succeeded, so this is what was built): **JSR-45 SMAP**

-   [x] Classes compiled by the Maven build: goal `process-classes` injects the `SourceDebugExtension` attribute
    (done in Phase 2: `inject-smap`, `inject-test-smap`).
-   [x] Classes compiled by jdt.ls: ECJ cannot add SMAP, and rewrites the classes on every build. Done as
    follows:
    -   The language server has `javaasync.lsp.SmapSync` and the request `javaasync/injectSmap`. For each
        generated file with a `.smap` sidecar it writes the SMAP into the classes of that file in the output folders
        of the project (`outputFolders` of `javaasync/configure`; the extension sends the directories of the
        project's class path, the server defaults to `target/classes` and `target/test-classes`). It remembers
        the modification time of each class it has handled, and replaces the file through a temporary file.
    -   It runs every 1.5 s in the server (this covers builds while editing, and test runs from the Test Explorer),
        and before each launch: the extension registers a debug configuration provider for type `java`
        (`resolveDebugConfigurationWithSubstitutedVariables`) that runs `java.workspace.compile(false)` and then
        `javaasync/injectSmap` (setting `javaasync.debug.injectBeforeLaunch`, default on). It does not rely on
        `java.onDidProjectsImport`. The race between a launch and a rebuild is closed for launches from VS Code;
        for any other launcher only the 1.5 s poll applies.
    -   Plan B (breakpoint mirroring) was not needed and was not built.
-   [x] `contributes.breakpoints` for `jasync`: done in Phase 3. A breakpoint set in `Greeter.jasync` stops a
    launch of the Maven fixture in a real VS Code, with the `.jasync` path and line in the stack frame
    (`extension.test.ts`). Step over and into, exception breakpoints: tested with JDI only for stepping (below); not in
    the VS Code UI.
-   **Bug found by the JDI test, fixed:** the SMAP written by Phase 1 used line entries without a file id
    (`7,2:6`), which the JDK's JDI parser rejects ("Bad SourceDebugExtension, no matching source id 0"). The
    spike S2 had worked only because its hand-written SMAP used `#1`. Entries are now `7#1,2:6`. Golden files
    changed. The Phase 1 note that "the SMAP uses only `s:g` and `s,n:g`" is out of date.

Plan B (fallback): **breakpoint mirroring**. Not built: plan A works.

-   [ ] Not done, not needed: mirroring breakpoints with `vscode.debug.addBreakpoints`.
-   [x] When a debug session stops in a generated file (a class without SMAP), the extension opens the matching
    `.jasync` line: a debug adapter tracker for `java` watches for `stopped` and the following `stackTrace`
    response (`debugMapping.ts`, unit-tested). Setting `javaasync.debug.openSourceWhenStoppedInGenerated`:
    `auto` (default), `ask`, `never`.

For both plans:

-   [x] Variables: hoisted locals appear as `$frame.x`; documented in [docs/vscode.md](../vscode.md#debugging). A debug
    adapter proxy that flattens `$frame` is not built.
-   [x] Async call stacks: documented how to read the lambda frames and what is lost (`docs/vscode.md`).

Tests: `SmapDebugTest` (JDI, real launch of a JVM: binding by `.jasync` line, frames, stepping across an `await`,
repair after a rebuild, control without SMAP); `debugMapping.test.ts`; the VS Code integration test of the
breakpoint. **Needs a manual check:** step over and into an `await` in the UI, exception breakpoints, hot code replace,
conditional breakpoints, logpoints, Linux/macOS, Gradle. A package-relative SMAP path was not tried; the
project-relative path works.

Done when: a breakpoint set in a `.jasync` file hits, and stepping across an `await` lands
on the next source statement, at least for runs launched from VS Code (plan B) or for both
VS Code runs and `mvn` builds (plan A).

-   Result: the breakpoint hits (VS Code, and JDI). Stepping across an `await` was tested with JDI (it reaches the
    next `.jasync` statement, every stop on a mapped line); in the VS Code UI it was not tested.

### Phase 6 --- Navigation across Java and JavaAsync

-   [x] From Java to `.jasync`: when go-to-definition opens a generated file, redirect to
    the source declaration through the source map. The extension listens to
    `window.onDidChangeActiveTextEditor` for files carrying the generated marker; a
    setting controls this, on by default.
    -   Done in `vscode/src/navigation.ts` (setting `javaasync.navigation.redirectGeneratedToSource`). A generated file is
        recognized by the marker or the `.jasyncmap` next to it. It is redirected only when the cursor is below the
        banner (a definition sets the selection; a plain open lands on line 0), and not when **Show Generated Java**
        opened it. Tested in VS Code: `editor.action.revealDefinition` in `Main.java` on `greetAsync` ends in
        `Greeter.jasync` on the line of the declaration; with the setting off the generated file stays.
    -   The server's `javaasync/generatedLocation` answers now also list all generated lines of a statement (`lines`;
        an `await` statement is several lines and the first is only a hoisted declaration).
-   [x] From `.jasync` to binaries and the JDK: ask jdt.ls through
    `vscode.executeWorkspaceSymbolProvider` / `vscode.executeDefinitionProvider` on a
    generated location, so `jdt://` class-file views open as they do for Java.
    -   Done differently: a middleware on the language client's `provideDefinition` asks `vscode.executeDefinitionProvider`
        on the generated line when the server has no answer, and maps results in generated files back. Not
        `executeWorkspaceSymbolProvider` (not needed). The column comes from the same identifier on the mapped line
        (the map is line based). Tested: definition of `completedFuture` gives the JDK class (`jdt:` or the class file).
-   [x] Find references and call hierarchy from `.jasync` declarations:
    -   combine the server's own results in `.jasync` files with jdt.ls results on the
        generated Java, mapped back;
    -   drop matches inside generated files.
    -   References: the server has no references provider, so a provider in the extension combines the same-file
        highlights of the server (locals) with the Java extension's references to the generated declaration; matches in
        generated files are mapped back to the `.jasync` line, matches that cannot be mapped are dropped. Tested: references
        of `greetAsync` include `Main.java` and the `.jasync` declaration, none in the generated file.
    -   Call hierarchy (incoming and outgoing) is a provider for `jasync` over `vscode.prepareCallHierarchy` /
        `provideIncomingCalls` / `provideOutgoingCalls` on the generated method. Tested: incoming calls of `greetAsync` list
        `Main.main`; the item is at `Greeter.jasync`. Only incoming calls were tested, outgoing calls were not.
    -   Found in testing: sessions of these commands are numbered by each provider on its own, so a nested call from our
        provider was routed back to it (endless recursion). The items are prepared again right before each expansion.
    -   Not done: references and call hierarchy started in a `.java` file still show the generated file for a
        `.jasync` declaration (those providers are the Java extension's).
-   [x] Test Explorer: tests written in `.jasync` (JUnit methods in `src/test/jasync`) run
    through the generated classes. Verify that vscode-java-test discovers them and maps
    results back to source lines.
    -   Verified: `vscode.java.test.findTestTypesAndMethods` (the Java test extension's server command) finds
        `GreeterTest.greetsTwice` in the generated file, and opening the generated test location is redirected to the
        `.jasync` line of the method.
    -   Not done: results are not mapped back. The Testing view shows the tests under the generated file and its
        failure messages and stack traces name generated files; running from the Testing view was not automated.
    -   **Finding**: m2e did not register `target/generated-test-sources/javaasync` as a test source folder
        (`generate-test` is not run when the project is configured, or its roots are not read), and the Java test
        extension then fails with "not on its project's build path". Adding
        `build-helper-maven-plugin:add-test-source` for the folder fixes it; the fixture and the sample do so and
        `docs/vscode.md` and `docs/build-integration.md` describe it. A change in the Maven plugin would be better; not found.

Done when (checked): from a `.jasync` file, definition reaches a JDK class and references and call hierarchy reach Java
callers; from Java, definition into an async method lands in the `.jasync` source.

### Phase 7 --- Packaging, Gradle, release

-   [x] Gradle plugin (`dev.javaasync` or similar): a source set extension, a generate
    task wired before `compileJava`, and Buildship support for jdt.ls. Same integration
    tests as Maven.
    -   `javaasync-gradle-plugin/` (its own Gradle build and wrapper, 9.9.4; outside the Maven reactor). Per source set a
        `generate<Set>Jasync` task, the output folder is added to the set's Java sources, the SMAP is injected in a `doLast` of
        `compileJava`. TestKit tests (6, passing on JDK 25 and Gradle 9.9.4): generation and SMAP in main and test classes, up to
        date, regeneration, removal of deleted outputs, errors with file, line and code, no sources, the Eclipse
        synchronization tasks. Not a "source set extension" (a plain convention: `src/<set>/jasync`).
    -   Buildship support is only configured (`eclipse.synchronizationTasks`); **not run in VS Code**. The VS Code extension
        sends the Gradle generated folders (`build/generated-sources/javaasync`) to the server; the unit test covers the
        layout, no integration test with a Gradle project in VS Code.
    -   Not tested: other Gradle versions, the configuration cache, multi-project builds, Kotlin DSL builds (only
        Groovy), build cache (the task is not cacheable on purpose).
-   [x] Extension packaging:
    -   `vsce package` with the server jar bundled;
    -   one platform-independent VSIX;
    -   a CI job that builds and tests the extension on Windows, Linux and macOS.
    -   `npm run package` builds the server and the bundle and writes `vscode/dist/javaasync-<version>.vsix` with
        `@vscode/vsce` (the server jar and the bundle are inside, no `node_modules`). The license check is skipped because
        the repository has no license (owner's decision).
    -   `.github/workflows/extension.yml`: the extension on ubuntu, windows and macos (unit tests, integration tests with the
        Java extensions installed by `npm run install-test-extensions`, `xvfb` on Linux), the VSIX kept as a build artifact
        (not published), and the Gradle plugin tests on ubuntu and windows. **The workflow was not run** (nothing was pushed);
        the macOS and Linux steps in particular are unverified.
-   [x] Version alignment: the extension warns when the project's
    `javaasync-maven-plugin` version differs from the bundled compiler, because the
    generated code may differ.
    -   `versionCheck.ts` (pom with `${property}`, Gradle plugin version in Groovy and Kotlin DSL) and `versionWatcher.ts`
        (once per pair of versions, can be dismissed, setting `javaasync.versionCheck.enabled`). Unit tests for the
        parsing and comparison; the integration test only checks that no warning appears for the matching fixture
        (the warning dialog itself was not tested).
-   [ ] Publish:
    -   VS Code Marketplace and Open VSX;
    -   the Maven plugin to Maven Central (this needs signing and a namespace, to be decided).
    -   Not done on purpose: publishing needs the owner's approval and credentials (publisher account, tokens, signing
        keys), a namespace for Maven Central and the Gradle plugin portal, and a license for the repository.
-   [x] Documentation:
    -   `docs/vscode.md` (setup, settings, limitations);
    -   a README section and a sample workspace.
    -   `docs/vscode.md` (setup, navigation, tests, versions, limitations, debugging), the README sections for Gradle and VS Code,
        `docs/build-integration.md` (Gradle and the m2e test folder) and `samples/vscode-sample` (builds and tests with
        Maven; opened in VS Code only through the test fixture, which is nearly the same project).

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
    Status: partly met. Tested on Windows with redhat.java 1.59.0 and the fixture projects; multi-module Maven, Gradle (Buildship) and other platforms were not tried.
-   [ ] Editing a `.jasync` file gives live diagnostics, hover, completion, definition,
    outline and quick fixes for the common JA codes.
    Status: met for diagnostics, hover, completion, definition, outline; quick fixes cover only some JA codes (see Phase 4 notes).
-   [ ] Saving updates the generated code. Java callers see the change without manual steps.
    Status: partly met. Java callers see a save of a `.jasync` file; the reverse direction (a Java edit refreshing `.jasync` diagnostics) is covered by file-watcher events for `.java` and `.class` files and has a protocol-level test only.
-   [ ] Run, Debug and Test from VS Code use the generated code. Breakpoints in `.jasync`
    files hit (plan A or B).
    Status: partly met. Run and debug of `.jasync` breakpoints verified in VS Code; Test Explorer discovery works, but results are not mapped back to `.jasync` and runs from the Testing view were not automated. Hot code replace untested.
-   [ ] `mvn verify` from the command line produces the same generated code as the editor.
    Status: not verified. Both use the same compiler and write the same files, but no test compares the plugin output with the server output yet.
-   [ ] Extension and plugin are documented, tested in CI on three operating systems, and
    published.
    Status: not met. Documented, but the CI workflow has never run (nothing pushed) and nothing is published. The build now targets Java 25 (root pom, `build.yml` only has a JDK 25 leg); the earlier JDK 17/21 support is no longer enforced.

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
