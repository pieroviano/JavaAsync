# JavaAsync in Eclipse

The plugin edits `.jasync` files (Java with `async`/`await`) next to `.java` files, and works with JDT, m2e and Buildship.
It is the Eclipse counterpart of the [VS Code extension](vscode.md): a thin client over the same language server
(`javaasync-language-server`, bundled in the plugin). This page is the guide: setup, features, navigation, debugging, and what is
not done. The build plugins are in [build-integration.md](build-integration.md#eclipse-m2e-buildship-and-plain-projects).

## Setup

1. **Eclipse 2026-12 (platform 4.42) or later.** It is the only release that is built and tested; the target platform pins
   it. The IDE itself needs Java 25, which the Eclipse packages bundle (JustJ). The plugin needs LSP4E, TM4E (with its
   language pack), and for projects m2e or Buildship; they are in the Eclipse IDE for Java Developers, and the installer
   fetches missing ones from the Eclipse release repository.
2. **A JDK 25 or later** runs the language server, as a separate process (it needs the `jdk.compiler` module). The plugin
   looks in the preference *JDK home*, then the installed JREs of Eclipse (Java 25 or later, with `jdk.compiler`), then
   `JAVA_HOME`, then the JRE that runs Eclipse if it has `jdk.compiler`. When there is none, a message links to the
   preference page. The projects themselves can target a lower release (for example `maven.compiler.release` 17): the
   release is read from the project's compiler compliance.
3. **The plugin.** It is not on a p2 site or the Eclipse Marketplace yet (publishing needs the owner's approval and
   credentials). Build the update site and install it from the zip:

   ```shell
   # JAVA_HOME = a JDK 25+; in the repository root
   ./mvnw install -DskipTests -Dinvoker.skip=true     # the language server jar that the plugin bundles
   ./mvnw -f eclipse/pom.xml verify                   # needs the network (download.eclipse.org)
   ```

   Then in Eclipse: **Help > Install New Software... > Add... > Archive...**, choose
   `eclipse/javaasync.eclipse.repository/target/javaasync.eclipse.repository-0.9.0-SNAPSHOT.zip`, select *JavaAsync* and
   finish. The CI workflow `.github/workflows/eclipse.yml` builds the same zip and keeps it as the artifact
   `javaasync-eclipse-update-site`. It works on every system: the language server is a Java jar inside the plugin.
   (The `verify` goal also runs the plugin's tests; add `-DskipTests` to only build the zip.)
4. **The build plugin in the project**, so that Maven or Gradle produce the same Java as the editor:
   - Maven: `javaasync-maven-plugin` with the goals `generate`, `inject-smap`, `generate-test` and `inject-test-smap`
     (see [samples/vscode-sample/pom.xml](../samples/vscode-sample/pom.xml)). If the project has `.jasync` tests, add the
     `build-helper-maven-plugin` `add-test-source` execution of the sample (see [Limitations](#limitations)).
   - Gradle: `id 'dev.javaasync' version '0.9.0-SNAPSHOT'` (see [build-integration.md](build-integration.md#gradle)).
   - No build tool: the plugin adds the generated folders to the source paths (preference *Add the generated folders to the
     source paths*).
5. Import the project (Maven or Gradle project, or an existing Java project) and open a `.jasync` file; it opens in the
   Generic Editor. A sample to try is [samples/vscode-sample](../samples/vscode-sample/README.md).

## Features

The plugin starts the language server with LSP4E and uses the same TextMate grammar as VS Code, through TM4E.

| Feature | Where |
|---|---|
| Errors and warnings as you type | markers on the `.jasync` file, in the editor and the Problems view |
| Hover, completion, signature help | the Generic Editor, from the server |
| Snippets | templates in the content assist, the same ones as `vscode/snippets` |
| Go to definition, Ctrl+click | the server (other `.jasync` files, `.java` sources, JDK and library classes) |
| Highlight of the declaration and its uses, outline, folding, semantic tokens, quick fixes, rename of locals and parameters | from the server |
| Syntax colors, bracket matching and auto closing | the shared grammar and `language-configuration.json` |
| Java generated on save | the server writes it; the plugin refreshes the folder and marks the files derived, so that JDT builds them at once |

Commands, in the context menu *JavaAsync* of a `.jasync` editor (and *Regenerate All* in the Project Explorer):

- **JavaAsync: Show Generated Java**: saves the file and opens the generated Java at the matching line.
- **JavaAsync: Open Source**: in a generated Java file, opens the `.jasync` file at the matching line.
- **JavaAsync: Regenerate All**: generates the Java of all `.jasync` files again. It fails for a file when the file, or a file that
  it uses, has errors; the message names them.
- **JavaAsync: Restart Language Server** and **JavaAsync: Show Output** (the *JavaAsync* console, with the server's log).

**Window > Preferences > JavaAsync** has the options of the VS Code settings (`javaasync.*`), with the same defaults: JDK home,
server VM arguments, the delay after typing (300 ms), inject the SMAP before a launch, open the source when
stopped in generated code (automatically, ask, never), add the generated folders to the source paths, redirect generated Java to
its source, the version check, and the trace of the server messages (off, messages, verbose).

The generated Java is ordinary Java, compiled by the Eclipse compiler (ECJ). It compiles with no errors; ECJ reports a few
optional warnings (an unused `$Frame` field, an unused lambda parameter), which the plugin hides in the generated source folders
(the class path attribute `ignore_optional_problems`, put back after *Maven > Update Project* and a Gradle synchronization). A permanent test of the
compiler (`EcjCompilationTest`) compiles all golden files with ECJ.

## Navigation between `.jasync` and Java

| From | Feature | How |
|---|---|---|
| `.jasync` | go to definition of project, JDK and library classes | the language server |
| Java | Open Declaration, Open Type, a Search result or a stack trace link into an async method | JDT opens the generated file; the plugin then opens the `.jasync` source at the matching line (preference *Open the .jasync source instead of a generated Java file*, on by default). **Show Generated Java** is never redirected |

The map is line based, so the column is found by looking for the same identifier on the mapped line. A statement with `await`
becomes several generated lines: the first line that holds the identifier is used. A generated file is read-only in effect: it is
derived, and Eclipse warns before it is edited.

## Versions

The plugin carries one compiler version. A project that builds with another version of the Maven or Gradle plugin gets a warning
on its `pom.xml` or `build.gradle[.kts]` (Problems view), because the Java generated by the editor can then differ from the
build's. The check reads versions written in the file (also in a `${property}`); an inherited or managed version is not checked.
The preference *Warn when the build plugin version differs from the bundled compiler* turns it off.

## Debugging

Set a breakpoint in a `.jasync` file (double-click the ruler, or **Run > Toggle Breakpoint**) and run or debug the program as
usual (*Debug As > Java Application*, JUnit). The debugger stops in the `.jasync` file, and the frames read `Greeter.jasync line: 8`.

How it works: the compiler records, for every line of the generated Java, the `.jasync` line it comes from
(`Name.java.jasyncmap`), and the same map is written into the compiled classes as a JSR-45 `SourceDebugExtension` (SMAP, default
stratum `JavaAsync`). The breakpoint is a JDT stratum breakpoint (`JDIDebugModel.createStratumBreakpoint`).

- **Maven builds** write the SMAP with the goals `inject-smap` and `inject-test-smap` ([build-integration.md](build-integration.md)).
- **Eclipse builds**: ECJ writes the class files without an SMAP, on every build. A project builder, *JavaAsync line map*, runs
  after the Java builder of every project that has `.jasync` files and writes the SMAP into the classes that ECJ just wrote (in the
  output folders of JDT, so also m2e's `target/classes` and Buildship's `bin/main`). A launch waits (at most a minute) for an
  automatic build that is still pending. The preference *Write the debugging line map (SMAP) before a launch* turns this off.
- If the program stops in a generated Java file anyway (a class without a map), the plugin opens the matching `.jasync` line
  (preference *Open the .jasync source when stopped in generated Java*).
- Breakpoints of a project apply only to launches that have the project on their class path, so two projects with the same class
  and path do not stop in each other's run.

Behavior to know:

- **A line can stop more than once.** A breakpoint stops once per generated location that the map assigns to its line (the method,
  `$Frame` and the lambdas).
- **Variables.** Locals and parameters that are used across an `await` are fields of a local class `$Frame`, in the variable
  `$frame`; the Variables view shows them there (see [Variables: `$frame`](vscode.md#variables-frame)). Flattening is not done.
- **Stepping over an `await`** leaves the method until the awaited stage completes; put a breakpoint on the next statement to
  stop there for sure. The first frame is your code; the frames below belong to the thread that completed the stage, not to the
  caller (see [Reading async stack frames](vscode.md#reading-async-stack-frames)).
- Stack traces that the JVM prints, and the failure trace of the JUnit view, use the class file's lines, so they name the
  generated Java and its line numbers. A double-click on such a line opens the generated file, which the redirect should turn
  into the `.jasync` source (the redirect is tested for Open Declaration and for a failure-trace frame, opened as the JUnit view's double-click does; the
  click in the JUnit view itself was not tried).

## Tests written in `.jasync`

JUnit methods in `src/test/jasync` are generated into `target/generated-test-sources/javaasync` (Gradle:
`build/generated-test-sources/javaasync`) and run like any Java test. For Maven the folder must be a test source folder: see
the first limitation.

## What was tested and what was not

The plugin's tests run in a real workbench (Tycho Surefire, headless, on Linux under Xvfb in CI) and cover: the bundle, the server
as a process on the found JDK and its lifecycle (restart, several projects, a project created later), diagnostics as markers,
hover, completion, signature help, go to definition and hyperlinks, highlights, the outline, semantic tokens
(the server's `async`/`await` keyword tokens through LSP4E), folding (the viewer's projection annotations), quick fixes (the import fix for an unknown class, as a
marker resolution that edits the document), rename of a local, the preferences, the JDK lookup, the project layout sent to the server, generated files, the redirect, a Maven
project (m2e) and a Gradle project (Buildship), the version check, the grammar, the snippets, and debugging: the builder
after the Java builder, the map in the output folders, breakpoints that bind and stop on the right line before and after an
`await`, stepping over an `await`, the editor that opens on suspend, referenced projects and two projects with the same
path, `.jasync` tests generated into the test sources (m2e and Buildship) and run with the JUnit launcher, and the failure trace
redirect.

Not verified: the update site installed into a clean Eclipse, by hand; Linux and macOS by hand (the CI workflow, which has not run yet, builds and tests
them, the JustJ JRE with `jdk.compiler` was checked on Windows only); dark themes on screen; exception breakpoints,
conditional breakpoints and hot code replace in `.jasync` files; Eclipse releases other than 2026-12.

## Limitations

- **The server always generates Java when a `.jasync` file is saved**: there is no setting to turn it off (the
  `javaasync.generate.onSave` setting of the VS Code extension is not read there either).
- **A crashed language server is not restarted by itself.** There is no restart with backoff as in VS Code. LSP4E starts it again
  when a `.jasync` file is opened; **JavaAsync: Restart Language Server** does it at once.
- **m2e does not make the generated test folder a source folder** (the same as in VS Code): only `generate` makes
  `target/generated-sources/javaasync` one. Add `build-helper-maven-plugin:add-test-source` for the test folder, then
  *Maven > Update Project*. The plugin puts a warning on the `pom.xml` when `src/test/jasync` exists and the folder is not on the
  class path.
- m2e puts a "Failed to execute mojo" problem on the `pom.xml` when the plugin reports an error in a `.jasync` file; it duplicates
  the problem on the file. With *Build automatically* off, the first import can show a transient `generate-test` error.
- A JDT build does not run Gradle: in Eclipse the generated Java of a Gradle project comes from the server (generate on save).
- Rename works for locals and parameters only (the server's limit). Generating a package fails when one of its files has errors.
- The Search and Call Hierarchy views list the generated files and lines of references to async methods; opening a result
  lands in the `.jasync` file through the redirect. References from Java into a `.jasync` declaration list the generated file.
- The update site is not published, and the Eclipse Marketplace has no listing. That needs the owner's approval and credentials,
  and a license (the repository has none yet).
