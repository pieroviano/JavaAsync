# JavaAsync in VS Code

The extension edits `.jasync` files (Java with `async`/`await`) next to `.java` files, and plugs into the Java
extension (`redhat.java`). This page is the guide: setup, navigation, tests, versions, debugging, and what is not done.
The features and settings are listed in [vscode/README.md](../vscode/README.md); the build plugins are in
[build-integration.md](build-integration.md).

## Setup

1. **A JDK 25 or later** runs the language server (it needs the `jdk.compiler` module). The extension looks in the
   setting `javaasync.jdk.home`, then `java.jdt.ls.java.home`, the runtime embedded in the Java extension, and
   `JAVA_HOME`. The projects themselves can target a lower release (for example `maven.compiler.release` 17).
2. **The Java extensions**: `redhat.java` (a dependency, installed with the extension), and for running, debugging and
   testing `vscjava.vscode-java-debug` and `vscjava.vscode-java-test` (the Extension Pack for Java has all three).
3. **The extension.** It is not on the Marketplace yet (publishing needs the owner's approval and credentials).

   - **Download:** the VSIX of the current version is in the repository,
     [vscode/dist/javaasync-0.9.0.vsix](../vscode/dist/javaasync-0.9.0.vsix). Download it and install it with
     **Extensions > ... > Install from VSIX...**, or from a terminal:

     ```shell
     code --install-extension javaasync-0.9.0.vsix
     ```

   - **Or build it** from the repository:

     ```shell
     # JAVA_HOME = a JDK 25+; in the repository root
     cd vscode && npm ci && npm run package    # builds the language server and writes dist/javaasync-0.9.0.vsix
     code --install-extension dist/javaasync-0.9.0.vsix
     ```

   One VSIX works on every system: the language server is a Java jar inside it. The JavaAsync Maven plugin is not on
   Maven Central either, so run `./mvnw install -DskipTests` in the repository root once, whichever way you install the
   extension: it puts the Maven plugin that projects such as the sample need in `~/.m2`.
4. **The build plugin in the project**, so that `mvn` or Gradle produce the same Java as the editor:
   - Maven: `javaasync-maven-plugin` with the goals `generate`, `inject-smap`, `generate-test` and `inject-test-smap`
     (see [samples/vscode-sample/pom.xml](../samples/vscode-sample/pom.xml)). If the project has `.jasync` tests, add
     the `build-helper-maven-plugin` `add-test-source` execution of the sample: m2e, the Maven importer of the Java
     extension, does not otherwise make `target/generated-test-sources/javaasync` a test source folder (see
     [Limitations](#limitations)).
   - Gradle: `id 'dev.javaasync' version '0.9.0-SNAPSHOT'` (see [build-integration.md](build-integration.md#gradle)).
   - No build tool: the extension offers to add the generated folder to `java.project.sourcePaths`.
5. Open the folder. A sample to try is [samples/vscode-sample](../samples/vscode-sample/README.md).

## Navigation between `.jasync` and Java

The language server maps lines between a `.jasync` file and its generated Java (the `.jasyncmap` next to it). Whatever
needs Java's knowledge is asked from the Java extension about the generated file, and the answers are mapped back:

| From | Feature | How |
|---|---|---|
| `.jasync` | go to definition of project classes | the language server (other `.jasync` files, `.java` sources) |
| `.jasync` | go to definition of JDK and library classes | when the server has no answer, the Java extension on the generated line (opens `jdt://` class files as in Java) |
| `.jasync` | find all references | the same-file uses from the server, plus the Java extension's references to the generated declaration. Matches in generated files are mapped back to the `.jasync` line; matches that cannot be mapped are dropped |
| `.jasync` | call hierarchy (incoming and outgoing) | the Java extension's call hierarchy of the generated method, with items in generated files shown at their `.jasync` line |
| Java | go to definition into an async method | the Java extension opens the generated file; the extension then opens the `.jasync` source at the matching line instead (setting `javaasync.navigation.redirectGeneratedToSource`, on by default). **JavaAsync: Show Generated Java** is never redirected |

The map is line based, so a column is found by looking for the same identifier on the mapped line; if it is not there,
nothing is offered (definition, references) or the whole line is selected (redirect). A statement with `await` becomes
several generated lines (a hoisted declaration, then the code): the first line that holds the identifier is used.

## Tests written in `.jasync`

JUnit methods in `src/test/jasync` are translated to `target/generated-test-sources/javaasync` (Gradle:
`build/generated-test-sources/javaasync`), compiled with the project's test classes and run by Maven, Gradle and the Java
extension like any other test.

- **Discovery is verified**: with `vscjava.vscode-java-test` installed, the Java test extension's server finds the test class
  and its methods in the generated file (`vscode.java.test.findTestTypesAndMethods`, in `vscode/test/suite`), once the generated
  test folder is a source folder of the project (see the m2e limitation below).
- **Source locations**: the Testing view lists the tests under the generated Java file, and its locations are generated
  lines. Opening one (clicking a test, or a failure) opens the generated file at a line below the banner, and the redirect
  above opens the `.jasync` source at the matching line (verified with the test method line). Failure messages and stack traces
  in the Testing view still name generated files and lines: mapping them is not done. Debugging a test with breakpoints in the
  `.jasync` file should work through the same SMAP as a program (not tested for a test launch).
- **Running** from the Testing view was not repeated by an automated test (the Java test extension offers no API to read
  its results); the same classes are run by `mvn test` and `./gradlew test`, which are tested.

## Versions

The extension carries one compiler version (the server reports it in the `JavaAsync` output). If a project's
`javaasync-maven-plugin` (or `dev.javaasync` Gradle plugin) version differs, a warning is shown once per pair of versions:
the Java that the editor generates, and with it the diagnostics, can then differ from what the build produces. The check reads
`pom.xml` (also a version in a `${property}`) and `build.gradle[.kts]`; a version that is not written there (inherited, or
managed elsewhere) is not checked. Turn it off with `javaasync.versionCheck.enabled`.

## Limitations

- **m2e does not make the generated test folder a source folder.** The Java extension's Maven importer runs the plugin's
  `generate` goal when it imports, and `target/generated-sources/javaasync` becomes a source folder; for `generate-test` it
  does not (observed with `redhat.java` 1.59.0: `java.project.getSettings` lists no generated test folder, and the Java test
  extension answers that the folder is "not on its project's build path"). Adding `build-helper-maven-plugin:add-test-source`
  for the folder fixes it (tested). The cause in m2e was not investigated.
- Gradle: the plugin and its functional tests (Gradle TestKit) are verified, but the import in VS Code (Buildship) was not
  run. The plugin registers its tasks as the Eclipse model's synchronization tasks, which Buildship should run before it reads
  the source folders; this is unverified.
- Navigation to JDK and library classes, references and call hierarchy depend on the Java extension having imported the
  project; before that they answer nothing.
- The call hierarchy items are prepared again before each expansion. VS Code names the sessions of the call hierarchy
  commands with numbers that every provider counts for itself, and an item of the Java extension could be answered by our own
  provider again (an endless recursion that was seen in testing).
- References from Java into a `.jasync` declaration (Shift+F12 in a `.java` file) are the Java extension's own and list the
  generated file, not the source.
- Linux and macOS are built and tested by the CI workflow `.github/workflows/extension.yml`, but were not run by hand.
- Publishing (Marketplace, Open VSX, Maven Central, the Gradle plugin portal) is not done. It needs the owner's approval and
  credentials, and a license (the repository has none yet).

## Debugging

Requirements: the Java extension pack parts `redhat.java` and `vscjava.vscode-java-debug` (Debugger for Java).

### Breakpoints and stepping in `.jasync` files

Set a breakpoint in a `.jasync` file as in any file (the extension contributes the breakpoint type for the
`jasync` language), then run or debug the program as usual (Run and Debug, a `launch.json` entry of type `java`,
or the Test Explorer). The debugger stops in the `.jasync` file, and the stack frames show `Greeter.jasync:8`.

How it works: the compiler records, for every line of the generated Java, the `.jasync` line it comes from
(`Name.java.jasyncmap`). The same map is written as a JSR-45 `SourceDebugExtension` (SMAP) into the compiled
classes, with the default stratum `JavaAsync`. The Java debugger uses the default stratum, so it binds a breakpoint
of a `.jasync` line to the generated code and reports frames in the `.jasync` file.

- **Maven builds** (`mvn compile`, `mvn test`, CI): the plugin goals `inject-smap` and `inject-test-smap` write
  the SMAP into the classes (see [build-integration.md](build-integration.md)).
- **VS Code builds**: the Java server of the editor (ECJ in `redhat.java`) writes class files without an SMAP
  and writes them again whenever it recompiles. The JavaAsync language server therefore writes the SMAP
  into the classes in the build output. It does so
  - before every Java launch (the extension builds the workspace first, then asks the server, so a breakpoint
    binds when the program starts; setting `javaasync.debug.injectBeforeLaunch`), and
  - every 1.5 seconds in the background, which covers builds that run while you edit.

  Writing it again is safe and costs nothing when nothing changed.

A breakpoint set in the generated `.java` file does **not** bind, because the debugger uses the `.jasync`
line numbers of those classes. Set it in the `.jasync` file. If the program stops in a generated Java file anyway
(a class that has no SMAP yet), the extension opens the matching `.jasync` line; the setting
`javaasync.debug.openSourceWhenStoppedInGenerated` is `auto` (default), `ask` or `never`.

Stepping: every generated line is mapped, so a step always lands on a `.jasync` line. Step over a statement that
contains an `await` and you leave the method for a moment: the method suspends, the debugger continues in the
caller or in the completion code (a frame of the JDK, with no `.jasync` source), and the program stops again in
your method when something steps it back in. Put a breakpoint on the statement after the `await` to stop there
for sure.

### Variables: `$frame`

Locals and parameters that are used across an `await` are fields of a local class `$Frame`, in the variable
`$frame` (see the [language specification](language-spec.md#11-current-implementation-state-machines)). The Variables
view therefore shows them under `$frame`:

| In the source | In the Variables view |
|---|---|
| `String prefix` | `$frame` > `prefix` |
| a parameter `name` | `$frame` > `name` |
| the awaited value, before it is assigned | `$frame` > `$await0` |
| the state number | `$frame` > `$state` (0 is the start of the method; each `await` adds one) |
| the failure of an awaited stage | `$frame` > `$error` |

In the Debug Console, evaluate `$frame.prefix` (watch expressions work the same).
Flattening `$frame` into the locals is not done in this version; it would need a debug adapter proxy.

### Reading async stack frames

The body of an async method runs inside a lambda in the same class, called `lambda$<method>$N`. A stop in the
method shows frames like this (illustrative; the exact numbers and JDK frames vary):

```
Greeter.lambda$greetAsync$0()   Greeter.jasync:8     <- your code
CompletableFuture.uniWhenComplete / postComplete ... <- the completion of the awaited stage
...ForkJoinPool / thread pool frames
```

- The first frame is your code. The frames below are the thread that completed the awaited stage, not the caller of
  the async method. The caller's stack is gone once the method suspended at its first `await`; VS Code
  cannot rebuild a logical "async call stack" in this version.
- Before the first `await`, the code runs synchronously inside the call, so the caller is below it.
- To see who started the call, set a breakpoint in the caller, or log at the start of the method.
- Stack traces that the JVM prints (exceptions, `Thread.dumpStack`) do not use the SMAP: they show the generated
  `Greeter.java` and its line numbers. The `// line N` comments in the generated file give the `.jasync` line, and the
  banner of the generated file opens the source.

### What was tested and what was not

Tested automatically:
- the SMAP text, with golden files (`javaasync-compiler`);
- the debugger side with JDI, the interface the Java debugger is built on (`javaasync-language-server`,
  `SmapDebugTest`): a breakpoint set by `.jasync` line binds, the frames report `App.jasync` with its project-relative path,
  steps stay on mapped `.jasync` lines and reach the next statement, a build that drops the SMAP is repaired, and without
  the SMAP a `.jasync` breakpoint does not bind;
- in a real VS Code with `redhat.java` and the Java debugger (`vscode/test/suite`): a breakpoint in `Greeter.jasync` stops
  the program there, with the `.jasync` path and line in the stack trace;
- the logic that reads stop events and generated files (`vscode/test/unit/debugMapping.test.ts`).

Needs a manual check (not tested): stepping over and into an `await` in the VS Code UI, exception breakpoints,
hot code replace of an edited `.jasync` file, conditional breakpoints and logpoints, Linux and macOS, and Gradle
projects. Hot code replace in particular: the SMAP is written after the build, so the classes that the debugger
re-defines are the ones the server has already changed; whether a redefinition keeps or drops the map is not verified.
