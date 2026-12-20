# Plan: JavaAsync in the Eclipse IDE

The goal is the same experience in Eclipse as in VS Code ([docs/vscode.md](../vscode.md)). You write `.jasync` files
next to `.java` files and get:

- errors as you type, hover, completion and navigation;
- Java generated on save, which Java callers compile against;
- breakpoints that stop in the `.jasync` source.

The VS Code extension is a thin client over the JavaAsync language server (`javaasync-language-server`, LSP over
stdio). The Eclipse plugin reuses that server unchanged and adds the Eclipse-side pieces. Nothing in the compiler
changes, unless phase 0 finds that the generated code does not compile with Eclipse's own Java compiler.

## How VS Code features map to Eclipse

| VS Code extension | Eclipse plugin | Eclipse technology |
|---|---|---|
| Language client (`serverManager.ts`) | Starts and stops the language server, restarts it with backoff | LSP4E `org.eclipse.lsp4e.languageServer` extension point, with a `ProcessStreamConnectionProvider` subclass |
| `languages`, `grammars`, `snippets` | A content type for `*.jasync`, the Generic Editor, syntax colors from the same TextMate grammar | `org.eclipse.core.contenttype.contentTypes`, `org.eclipse.ui.genericeditor`, TM4E grammar registration |
| Diagnostics, hover, completion, signature help, definition, outline, folding, highlights, semantic tokens, quick fixes, rename | The same, from the server | LSP4E. Check which of these LSP4E shows in the Generic Editor; see phase 0 |
| `jdk.ts` (`javaasync.jdk.home`) | Finds a JDK 25+ with `jdk.compiler` for the server: preference, then Eclipse's installed JREs, then `JAVA_HOME` | JDT `JavaRuntime` and `IVMInstall` |
| `projects.ts`, `projectLayout.ts` (`javaasync/configure`) | Sends each Eclipse project's source folders, generated folders and class path to the server | JDT `IJavaProject`; m2e and Buildship set up the projects |
| Generate on save (`generated.ts`) | The server writes the Java. The plugin refreshes the generated folder and marks the files derived, so JDT compiles them and Eclipse warns before they are edited | `IResource.refreshLocal`, `setDerived` |
| `javaasync.showGeneratedJava`, `openSource`, `regenerateAll`, `restartServer`, `showOutput` | The same commands, in the editor's context menu and the Project Explorer | `org.eclipse.ui.commands`, handlers, `org.eclipse.ui.menus`; a console for the output |
| `navigation.ts` (generated Java redirected to the source) | When JDT opens a generated file (Open Declaration, a stack trace link), open the `.jasync` file at the mapped line instead | `IPartListener2`, and `javaasync/sourceLocation` from the server |
| `debug.ts` (SMAP injected before launch, the source opened when stopped in generated code) | See "Debugging" in phase 5 | JDT Debug stratum breakpoints, a project builder |
| `versionCheck.ts` | Warns when the project's Maven or Gradle plugin version differs from the bundled server | The same rules, read from `pom.xml` and `build.gradle` |
| Settings (`javaasync.*`) | A preference page with the same options and defaults | `org.eclipse.ui.preferencePages`, `IEclipsePreferences` |
| Packaged as a VSIX | A feature in a p2 update site, built with Tycho | Tycho, `eclipse-feature`, `eclipse-repository` |

## Where Eclipse differs from VS Code

1. **Eclipse compiles Java with ECJ, not `javac`.** JDT's incremental builder compiles the generated Java.
   - The generated code was only ever checked with `javac`: `-Xlint:all -Werror` in the tests. It uses local classes
     inside lambdas, labeled `continue`, intersection casts, pattern switches and `@SuppressWarnings`. ECJ must
     accept all of it with the same meaning.
   - This is the main risk. Phase 0 checks it before anything is built.
2. **ECJ rewrites the class files on every build.** The SMAP that the server injects is lost each time JDT recompiles
   a class. VS Code had the same issue with jdt.ls, which also uses ECJ, and solved it by injecting before each
   launch and periodically. In Eclipse a project builder that runs after the Java builder can inject at the end of
   every build. That is simpler and never late.
3. **m2e and Buildship run inside the IDE.** The Maven plugin already has m2e lifecycle metadata: `generate` runs on
   configuration and on incremental builds, and the `inject-smap` goals are ignored. Phase 0 must check that m2e
   adds `target/generated-sources/javaasync` (main and test) as source folders without a connector, and that
   Buildship does the same for the Gradle plugin's source sets.
4. **The server needs JDK 25 with `jdk.compiler`.** Eclipse runs on its own bundled JRE (JustJ), which may not be
   version 25 and may not contain `jdk.compiler`. The plugin must start the server on a separate JDK, never inside
   Eclipse's own JVM.

## Phase 0: spikes, to answer before building anything

Each spike has a written result, recorded in this plan as the VS Code plan did, and a decision. Until the spikes are
done, the technologies named in this plan are the intended approach, not verified facts.

| # | Question | How to answer it | Outcome that changes the plan |
|---|---|---|---|
| S1 | Does ECJ compile every generated file, with no errors or new warnings, and does the result behave the same? | Compile all golden files and the `examples/` output with the ECJ batch compiler (`org.eclipse.jdt:ecj` from Maven Central, the version of the target Eclipse release) at `--release 21` and `25`, and run `ExamplesTest` and `EquivalenceTest` against ECJ-compiled classes. | Any ECJ rejection or different behavior needs a compiler change first, or a documented ECJ restriction. |
| S2 | Can LSP4E start the server on a chosen JDK, send the custom `javaasync/*` requests and receive notifications? Which LSP features appear in the Generic Editor: semantic tokens, inlay or code lens, rename, quick fixes, folding, outline? | Minimal plugin in a runtime workbench. Check the `languageServer` extension point's attributes (`clientImpl`, `serverInterface`) in the LSP4E version of the target platform. | Missing features are listed as limitations, or filled in by the plugin. |
| S3 | Does TM4E load `vscode/syntaxes/jasync.tmLanguage.json` unchanged, with the right colors in light and dark themes? | Register it in the spike plugin. | A grammar that differs needs one shared source file and a build step. |
| S4 | Do JDT stratum breakpoints work? Create a breakpoint on a `.jasync` line, launch, and check that it binds and stops. Then check source lookup: does the Debug view open the `.jasync` file when stopped? | `JDIDebugModel.createStratumBreakpoint(...)`, the API WTP uses for JSP, with stratum `JavaAsync`. For source lookup, check whether JDT's `JavaSourceLookupParticipant` resolves the SMAP source path against the launch's source containers, and what has to be added for `src/main/jasync`. | If stratum breakpoints do not bind, fall back to the VS Code approach: map the line and set a Java line breakpoint in the generated file. Source lookup may need a source path computer or source container contribution. |
| S5 | Does m2e add the generated main and test folders as source folders on import, and does Buildship do so for Gradle? | Import `samples/vscode-sample` and `vscode/test-fixtures/maven-project` with m2e, and a Gradle copy with Buildship. | If not, the plugin adds them through JDT (`IClasspathEntry`) on import, as the VS Code setting `generatedFolder.addToSourcePaths` does for VS Code. |
| S6 | Which Eclipse release to support, which JRE it bundles, and whether that JRE has `jdk.compiler`. | Check the latest release's JustJ JRE. | Fixes the minimum Eclipse version and the JDK lookup order. |

## Phase 0 results

Decisions from the spikes S1 to S6, run on 2026-12-20. They replace the intended approaches above where they differ.

### Release and versions

- **Eclipse 2026-12 (platform 4.42, released 2026-12-09) is the minimum and only supported release.** Release repository:
  `https://download.eclipse.org/releases/2026-12/202612091000/`. The IDE needs Java 25 (`-Dosgi.requiredJavaVersion=25`;
  `org.eclipse.core.filesystem` requires `osgi.ee` JavaSE 25). The EPP Java package bundles JustJ JRE 25.0.5 with
  `jdk.compiler`. Checked on Windows x86_64 only, not on Linux or macOS.
- **Tycho 5.0.4**, the latest on Maven Central. Pin it, no range.
- **LSP4E 0.20.1.202611300722** with LSP4J 1.0.0, and **TM4E 0.18.0.202608200919** plus `org.eclipse.tm4e.language_pack`
  (provides `source.java`), all from the release repository.
- **ECJ 3.47.0** (`org.eclipse.jdt:ecj`, `ecj.version` in the parent pom). JDT Core in the platform is 3.48.0, JDT Debug 3.27.0.
- Orbit: `https://download.eclipse.org/tools/orbit/simrel/orbit-aggregation/2026-12/` (the dated path, not `/latest/`).
  m2e 2.8.100 and Buildship 3.1.12 from the release repository.
- Bundles: `Bundle-RequiredExecutionEnvironment: JavaSE-25`, version `0.5.0.qualifier`.
- Versions come from the spikes. Only Tycho, ECJ and the repository URLs were re-checked online on 2026-12-20.

### Results per spike

- **S1, ECJ: passed, no compiler change.** ECJ compiles all 13 golden files at `--release 21` and `25` with 0 errors, and
  `ExamplesTest` and `EquivalenceTest` (104 tests) pass on ECJ-compiled classes (surefire executions `ecj-21`, `ecj-25`).
  ECJ warns only "The value of the field $Frame.x is not used" and "The value of the lambda parameter $v is not used";
  JDT also shows "The label $machine is never explicitly referenced". Decision: keep the generator unchanged and keep the
  permanent ECJ check (`EcjCompilationTest`, the two executions, the `KNOWN_ECJ_WARNING` allow-list). The plugin hides
  these optional warnings in generated folders. Revisit `@SuppressWarnings("unused")` in the generator only if phase 3
  cannot keep the Problems view clean. ECJ defaults to Java 1.8 without `--release`; in Eclipse the release comes from
  the project's compiler compliance.
- **S2, LSP4E: passed.** Generic Editor with the `languageServer` extension: `ProcessStreamConnectionProvider`,
  `serverInterface` = an API interface with the five `javaasync/*` requests, `singleton=true`, no `clientImpl`. Verified:
  diagnostics, quick fixes, hover, completion, semantic tokens, folding, outline, rename (locals and parameters only, the
  server's limit), all custom messages, generate on save. Required: content type with base type
  `org.eclipse.core.runtime.text`, and `Import-Package: org.eclipse.lsp4j.jsonrpc`. Not yet exercised, so phase 2 tests
  cover them: document highlight, signature help, go to definition and hyperlinks, restart, several workspace folders,
  file watching. Failures become limitations in `docs/eclipse.md`. `generateAll` fails for the whole package when one
  document has errors (existing server behavior).
- **S3, TM4E: works with a one-line grammar change.** TM4E qualifies the root scope as `source.jasync@<bundle>`, so the
  injection selector `L:source.jasync - (...)` never matches. Change the shared
  `vscode/syntaxes/jasync.tmLanguage.json` key to `L:source - (comment | string | meta.embedded.block.javadoc)`, provided
  the VS Code grammar unit tests still pass (`npm run test:unit`). Fallback: the Eclipse build copies the file with the
  selector rewritten. `vscode/language-configuration.json` loads unchanged. Token colors match Java's in a light and a
  dark theme; on-screen colors were checked in the light theme only.
- **S4, debugging: passed, no fallback to mapped Java breakpoints.**
  `JDIDebugModel.createStratumBreakpoint(file, "JavaAsync", <SMAP file name>, <project-relative SMAP path>,
  "<package>.<Class>*", line, -1, -1, 0, true, attrs)` on the `.jasync` `IFile`. Frames report the `.jasync` name and
  line, and `JavaProjectSourceContainer` resolves the file with no extra source container; keep the server's
  project-root-relative SMAP path. ECJ drops the SMAP on every build, so the SMAP builder after `javabuilder` is
  required. The frame label is `Greeter.jasync line: N`. Accepted caveat: one source line can stop several times, once
  per generated location mapped to it; documented as a limitation. Not verified, so phase 5 tests: the label in a real
  workbench, the editor opening on suspend, a `.jasync` file in a referenced project, two projects with the same
  relative path.
- **S5, import: Maven main works, Maven test needs build-helper, Gradle works.** m2e runs `generate` and `generate-test`
  on import and on incremental builds; `target/generated-sources/javaasync` becomes a source folder without a connector;
  `target/generated-test-sources/javaasync` only with `build-helper:add-test-source` (already documented). Decision:
  build-helper stays the documented requirement, and the plugin warns when a Maven project has `src/test/jasync` but the
  generated test folder is not on the class path. An m2e configurator is an optional follow-up. Buildship makes both
  generated folders source folders (outputs `bin/main`, `bin/test`); a JDT build does not run Gradle, so on Gradle the
  generated files come from the server's generate on save. The SMAP builder reads output folders from JDT. m2e side
  effects: a noisy `pom.xml` "Failed to execute mojo" marker duplicating the `.jasync` marker, and a transient
  `generate-test` error on first import with auto build off. A Gradle build that uses the SNAPSHOT plugin needs
  `pluginManagement { repositories { mavenLocal(); gradlePluginPortal() } }`.
- **S6, release and JRE:** see above. The server always runs as a separate process. JDK lookup order: the preference,
  then installed JREs (`JavaRuntime` VM installs of version 25 or later with `jdk.compiler`), then `JAVA_HOME`, then
  Eclipse's own `java.home` if it has `jdk.compiler`. If none is found, show a clear error that links to the preference page.

### Plan edits

- Phase 1: Tycho 5.0.4, BREE JavaSE-25, target platform = 2026-12 release repository plus Orbit 2026-12. Tycho Surefire
  tests use JUnit 4 (`Require-Bundle: org.junit`), as verified; JUnit 5 through `Import-Package` is unverified. Headless UI
  tests use `getWorkbenchWindows()[0]` and `useUIThread=false`. Tycho needs the network (`-o` fails for source bundles).
- Phase 2: grammar change above; tests for the rows S2 did not exercise.
- Phase 3: the release comes from `IJavaProject.getOption(JavaCore.COMPILER_COMPLIANCE, true)`, never a default. Hide ECJ's
  optional warnings in generated folders (for example the class path attribute `ignore_optional_problems`; verify it in JDT
  Core 3.48, and that it survives m2e Update Project and Buildship synchronize). Fallback: a generator change adding
  `@SuppressWarnings("unused")`, with deliberate golden file updates and removal of `KNOWN_ECJ_WARNING`.
- Phase 5: no "source lookup set up as S4 found" (none is needed); expect the label `Greeter.jasync line: N`. Document
  the multiple stops per line and that variables appear under `$frame`.
- Phase 7: `docs/eclipse.md` lists Eclipse 2026-12 or later and a Java 25 runtime; `docs/build-integration.md` gets the
  build-helper requirement and the Gradle note.
- Risks: the S4 row is resolved (stratum breakpoints work). The JustJ row shrinks: the bundled JRE has `jdk.compiler` on
  Windows.

Not verified anywhere yet: JustJ `jdk.compiler` on Linux and macOS, the dark theme on screen, the whole IDE launched on
the JustJ JRE, the grammar change against the VS Code tests.

## Phase 1: build skeleton

- **A separate `eclipse/` build**, like `vscode/` and `javaasync-gradle-plugin/`. It is not part of the Maven reactor,
  because Tycho needs its own build. Tycho is manifest-first, at the current Tycho release, pinned after checking.
  - `eclipse/javaasync.eclipse/`: the plugin bundle, an OSGi `MANIFEST.MF`. It contains the language server's shaded
    jar, copied from `javaasync-language-server/target/*-all.jar` of the current version, never by "first match".
    It also contains the TextMate grammar.
  - `eclipse/javaasync.eclipse.feature/`.
  - `eclipse/javaasync.eclipse.repository/`: the p2 update site, built as a zip.
  - `eclipse/javaasync.eclipse.tests/`: Tycho Surefire tests, with UI tests where needed.
  - `eclipse/target-platform/`: a `.target` file. It pins the Eclipse release repository and the LSP4E and TM4E
    release repositories at the versions phase 0 chose.
- **Versions:** the bundle and feature versions follow the project version, `0.5.0.qualifier` for
  `0.5.0-SNAPSHOT`.
- **CI:** a job in `.github/workflows/extension.yml`, or a new workflow, that builds the language server, then the
  Tycho build, then runs the tests on Linux (under Xvfb), Windows and macOS.

## Phase 2: the editor

- A content type `javaasync.jasync` for `*.jasync`, opened in the Generic Editor.
- TM4E syntax coloring from the shared grammar. Bracket matching and auto-closing come from a language configuration,
  with the same rules as `vscode/language-configuration.json`.
- The LSP4E server definition. The connection provider:
  - starts `java <vmargs> -jar <bundled server jar>` on the JDK chosen as in S6 (preference, installed JREs, then
    `JAVA_HOME`);
  - fails with a clear message, and a link to the preference page, when there is no JDK 25+ with `jdk.compiler`.
- Every LSP feature that S2 found working in the Generic Editor. Snippets become templates: the same ones as
  `vscode/snippets`.
- A console, "JavaAsync", for the server's log and the `showOutput` command. `restartServer` restarts the connection.
- A preference page with the same options as the VS Code settings, mapped one to one where they apply:
  - JDK home;
  - server VM arguments;
  - debounce;
  - generate on save;
  - inject SMAP before launch;
  - open the source when stopped in generated code;
  - add generated folders to source paths;
  - redirect generated files to their source;
  - version check;
  - trace.

## Phase 3: projects and generation

- On startup and when projects change, send `javaasync/configure` with each Java project's layout, as
  `projectLayout.ts` does: source and generated folders from JDT's class path, the class path, and the release.
  Listen for class path changes (`IElementChangedListener`).
- **Generate on save:** after the server writes a file, refresh it in the workspace and mark it derived, so JDT builds
  it at once. Mark the generated editor read-only, with a banner that links to the source, like the VS Code banner.
- The commands `showGeneratedJava`, `openSource` and `regenerateAll`.
- The version check, with the same rules and texts as `versionCheck.ts`.
- **Tests:**
  - import the Maven fixture;
  - edit and save a `.jasync` file;
  - check that the generated file exists and that a Java caller in the project compiles against it;
  - rename an async method and check that the caller gets a JDT error.

## Phase 4: navigation

- **Generated to source:** when an editor opens on a file that has the `@javaasync-generated` header, close it and
  open the `.jasync` file at the line from `javaasync/sourceLocation`, as `navigation.ts` does in VS Code, unless the
  preference turns this off.
  - This covers Open Declaration from Java, the Open Type dialog, the Search view and stack trace links.
  - Wait for the editor to be ready before moving the cursor. Phase 4 of the VS Code work fixed a flaky cursor wait
    there.
- **Source to Java:** Go to Definition in `.jasync` files comes from the server, which already resolves JDK, library
  and project classes.
- **References and call hierarchy across both languages:**
  - JDT finds references to async methods through the generated Java, so its results point into generated files.
  - With the redirect, opening a result lands in the `.jasync` file.
  - The views themselves still show generated paths. Document this, and show the source path where JDT allows a
    contribution, if S2 shows a way.

## Phase 5: debugging

Implemented, with the tests in `DebugTest`.

- **SMAP builder:** a project builder `javaasync.eclipse.smapBuilder`, added by `SmapBuilderInstaller` to Java projects
  that have `.jasync` files, after `org.eclipse.jdt.core.javabuilder` in the build spec. After every build it writes the
  SMAP of each generated file (`Name.java.smap` next to it) into the class files that ECJ just wrote.
  - It reads the source folders and the output folder of each from JDT (`IClasspathEntry.getOutputLocation()`, else the
    project's): m2e has `target/classes`, Buildship `bin/main` and `bin/test`.
  - It injects in process, with `SmapInjector` from the bundled server jar (own class loader), not through
    `javaasync/injectSmap`. That works without a running server and without the server knowing the output folders. The
    server's own periodic injection stays and writes identical maps.
  - It is idempotent and never fails a build. The preference "inject SMAP before launch" switches it off.
  - `LaunchBuildWait` makes a debug launch wait (at most a minute) for an automatic build that is still pending.
- **Breakpoints in `.jasync` files:** a toggle target for the Generic Editor (`toggleBreakpointsTargetFactories`) creates
  `JDIDebugModel.createStratumBreakpoint(file, "JavaAsync", <file name>, <path from the SMAP>, "<pkg>.<Class>*", line, ...)`.
  Toggling again removes it; enabling, disabling and removing work from the Breakpoints view as for Java breakpoints.
  `ProjectScopedBreakpoints` installs such a breakpoint only in launches whose project has the breakpoint's project on its
  class path: stratum breakpoints match by class name and source path, so two projects with the same class and the same
  relative path would otherwise stop in each other's run.
- **Stopped in a frame of the JavaAsync stratum:** the Debug view and the editor show the `.jasync` file and line.
  The label is `Greeter.jasync line: N`. No source container is added: `JavaProjectSourceContainer` resolves the project-root
  relative path of the SMAP, in the project that has the class (also a referenced project).
- **Stopped in a frame without a map:** `StoppedInGeneratedSource` opens the `.jasync` line from `javaasync/sourceLocation`
  (preference `debug.openSourceWhenStoppedInGenerated`: `auto`, `ask`, `never`), as `debug.ts` does.
- **Variables:** frame variables appear under `$frame`, as in VS Code.
- **Known behavior, to document in `docs/eclipse.md`:** a breakpoint stops once per generated location that the SMAP maps
  to its line (the method, `$Frame` and the lambdas), so a line can stop more than once. Variables that live across an
  `await` are fields of `$frame`.
- **Tests (`DebugTest`):** the builder's place after the Java builder; the map in the output folders of m2e and Buildship
  layouts, and after an ECJ rebuild (with a control that shows ECJ drops it); the toggle adapter; a launch that stops on
  the right line before and after an `await`; step over an `await`; the frame label in a real workbench; the editor that
  opens on suspend (Debug perspective); a `.jasync` file in a referenced project; two projects with the same relative path;
  a frame without a map that opens the `.jasync` line.

## Phase 6: tests written in `.jasync`

- Tests in `src/test/jasync` are generated into the test sources: `generate-test` in m2e, and the Gradle plugin's
  test source set. The JUnit launcher runs them like Java tests.
- As in VS Code, the JUnit view's failure trace shows generated lines, because Java stack traces use the class file's
  `SourceFile` and line numbers, not the SMAP. With the redirect, double-clicking a trace line opens the `.jasync`
  line. Check this, and document it.

Implemented, with the tests in `JasyncTestsTest` (m2e) and `GradleProjectTest` (Buildship).

- **Generation:** m2e runs `generate-test` and puts `target/generated-test-sources/javaasync` on the class path (with the
  documented build-helper); Buildship has `build/generated-test-sources/javaasync` as a source folder and the server writes
  the files on save. Both compile with no warnings from the generated file.
- **JUnit launcher:** `JunitSupport` launches the `org.eclipse.jdt.junit.launchconfig` type and reads the result with
  `JUnitCore.addTestRunListener`. The fixtures use JUnit 6.1.3, so they run with the test kind `junit6`. With Jupiter 5.11.4
  on the class path and the kind `junit5`, the session ended with no tests and no error (the cause is not investigated;
  perhaps a version mismatch), so use the kind that matches the project.
- **Failure trace:** the trace has the generated file's name and lines (`GreeterTest.java:N`). The test does what a
  double-click does (opens the type with `JavaUI.openInEditor`, then selects the frame's line) and checks that the redirect
  opens the `.jasync` file with the cursor on the line of the assertion. JUnit's own action is internal API and is not
  called, and the click in the JUnit view itself was not tried.

## Phase 7: packaging, release and docs

- `eclipse/javaasync.eclipse.repository/target/*.zip` is the deliverable. It installs through Help > Install New
  Software > Add > Archive.
- **Publishing needs the owner's approval and credentials:** a p2 site on GitHub Pages or as a release asset, and an
  Eclipse Marketplace listing. The plan prepares them and does not publish.
- **Docs:**
  - `docs/eclipse.md`, with setup, features, navigation, debugging and limitations, like `docs/vscode.md`;
  - links from the README and the documentation index;
  - a section in `docs/build-integration.md` on m2e and Buildship.
- The article stays about VS Code. A sentence that the same tools exist for Eclipse is added once the plugin is
  released.

## Definition of done

- Every row of the mapping table either works in Eclipse and has a test, or is listed under limitations in
  `docs/eclipse.md` with the reason.
- **CI is green on Linux, Windows and macOS:**
  - the Tycho build;
  - the plugin's tests;
  - S1's ECJ check, kept as a permanent test that compiles the golden files with ECJ.
- The update site zip installs into a clean Eclipse of the supported release. A Maven sample project with a
  `.jasync` file can then be:
  - edited, with errors as you type;
  - saved, with a Java caller compiling;
  - debugged, with a breakpoint in the `.jasync` file stopping.

  Do this by hand once, and record it.

## Risks

| Risk | Mitigation |
|---|---|
| ECJ rejects or miscompiles generated code (S1) | Check first. Fix the generator to emit code both compilers accept, or reject the construct with a diagnostic when ECJ is the target. Keep an ECJ compile test in the compiler's own test suite. |
| Stratum breakpoints or source lookup do not work in JDT (S4) | Resolved: stratum breakpoints bind, stop and resolve their source (phase 5, `DebugTest`). |
| LSP4E lacks a feature, for example semantic tokens in the Generic Editor | List it as a limitation, or implement it in the plugin, using TM4E colors as the baseline. |
| JustJ JRE has no `jdk.compiler`, so the server cannot run inside Eclipse's JVM | Always start the server as a separate process on a JDK 25+, and report clearly when there is none. |
| Two writers: m2e running the Maven plugin, and the server on save | The same situation as VS Code with jdt.ls. Both write identical output, and the server only writes when the content changed (`writeIfChanged`). |
| Large Tycho and target-platform maintenance cost | Pin the target platform to one Eclipse release, and update it once a year. |
