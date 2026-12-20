# JavaAsync for Visual Studio Code

Edit `.jasync` files (Java with `async`/`await`) in VS Code, next to `.java` files.

- Syntax highlighting: Java, plus `async` and `await`. Snippets `asyncm`, `awaitv`, `asyncvoid`, `awaittry`.
- Errors as you type (300 ms after the last keystroke), with links from the `JAxxxx` codes to the
  [diagnostic codes](../docs/language-spec.md#diagnostic-codes).
- **Generate on save**: a `.jasync` file without errors is translated to Java in
  `target/generated-sources/javaasync` (`target/generated-test-sources/javaasync` for `src/test/jasync`), the
  folder that the Maven plugin uses. The Java extension compiles it, so Java files get completion and errors for
  async classes, and **Run**, **Debug** and **Test** work.
  The Java of a file with errors is not touched: Java files see the last good version.
- Generated files are read-only (`files.readonlyInclude`) and carry a "Generated from X.jasync" banner (a
  CodeLens) that opens the source at the matching line.
- **Language features** inside `.jasync` files, computed with javac on the Java that each file stands for:
  - hover (signature, Javadoc; on `await`, the awaited type `CompletableFuture<String> ? String`);
  - completion of names in scope, members after `.`, and `async`/`await` where they are legal, and signature help;
  - go to definition (in the file, in other `.jasync` files and in the `.java` sources of the project, and into the
    JDK and libraries through the Java extension), find references and call hierarchy (through the Java extension on the
    generated code, mapped back), outline, folding, highlights of a name, semantic highlighting (also marks `async` methods);
  - quick fixes: change the return type to `CompletableFuture<T>`, add `await`, make a method async, remove
    `async` / `synchronized` / `throws`, import a JDK type;
  - rename of local variables and parameters.
  Completion needs the method around the cursor to be free of other syntax errors. Types of the class path that are
  not imported are not offered yet.
- Commands (category `JavaAsync`): **Show Generated Java** (beside the source, cursor kept in step),
  **Regenerate All**, **Restart Language Server**, **Show Output**.

## Installation

The extension is not on the Marketplace. The VSIX of the current version is in the repository:
[dist/javaasync-0.9.0.vsix](dist/javaasync-0.9.0.vsix). Install it with **Extensions > ... > Install from VSIX...** or
`code --install-extension javaasync-0.9.0.vsix`. The setup of a project is in [docs/vscode.md](../docs/vscode.md#setup).

## Requirements

- The Java extension (`redhat.java`): the extension depends on it. It supplies the class path of the project.
- A **JDK 25 or later** to run the language server. The extension looks for it, in this order, in the setting
  `javaasync.jdk.home`, `java.jdt.ls.java.home`, the runtime embedded in the Java extension (only in its
  platform-specific packages), and `JAVA_HOME`. A runtime without the `jdk.compiler` module is skipped.
- For Maven projects: `javaasync-maven-plugin` in the build, so that `mvn` produces the same Java
  (see [docs/build-integration.md](../docs/build-integration.md)). The sample in
  [test-fixtures/maven-project](test-fixtures/maven-project/pom.xml) shows the configuration.
- In a folder without Maven or Gradle, the generated folder must be a Java source path. The extension offers to
  add it to `java.project.sourcePaths` (setting `javaasync.generatedFolder.addToSourcePaths`).

## Settings

| Setting | Meaning |
|---|---|
| `javaasync.jdk.home` | JDK 25+ for the server |
| `javaasync.server.vmargs` | extra JVM arguments for the server |
| `javaasync.server.debounce` | delay in ms between typing and analysis (default 300) |
| `javaasync.navigation.redirectGeneratedToSource` | when go to definition opens a generated Java file, open the `.jasync` source instead (default on) |
| `javaasync.versionCheck.enabled` | warn when the project's plugin version differs from the bundled compiler (default on) |
| `javaasync.trace.server` | `off`, `messages` or `verbose`: protocol trace in the `JavaAsync` output |
| `javaasync.generatedFolder.addToSourcePaths` | offer to add the generated folder to `java.project.sourcePaths` |

The `JavaAsync` output channel shows the server's log. If the server dies it is started again after 1, 2, 4, ...
seconds (at most 30), and the extension gives up after five failures in a row (restart it with the command).

## Building and testing

```shell
# JAVA_HOME must point to a JDK 25+ (it builds the language server with Maven)
cd vscode
npm install
npm run build-server   # Maven: javaasync-language-server, copied to server/
npm run build          # type check, esbuild bundle to out/extension.js, copy the server jar
npm test               # unit tests, then the extension tests in VS Code
npm run package        # builds the server and the extension and writes dist/javaasync-<version>.vsix (does not publish)
```

- `npm run test:unit`: JDK discovery, restart backoff, project layout and the TextMate grammar (the grammar test
  needs a VS Code installation for its Java grammar and skips itself without one).
- `npm run test:integration`: starts the installed VS Code (`VSCODE_EXECUTABLE` to choose another; without any, one
  is downloaded) with the Java extension linked from `~/.vscode/extensions`, on a copy of
  `test-fixtures/maven-project`. It needs `javaasync-maven-plugin` in the local Maven repository
  (`./mvnw install -DskipTests` in the repository root) and a few minutes. `JAVAASYNC_TEST_GREP` runs only the
  matching tests, `JAVAASYNC_KEEP_TEST_DIR=1` keeps the temporary folder.

The extension is not published to the Marketplace. `.vscodeignore` is set up for `vsce package`. The VSIX of each version
is committed as `dist/javaasync-<version>.vsix` (with `git add -f`: `*.vsix` is ignored so that local builds are not
committed by accident).

## Debugging

Breakpoints in `.jasync` files work with the Java debugger; see [docs/vscode.md](../docs/vscode.md#debugging) (settings
`javaasync.debug.injectBeforeLaunch` and `javaasync.debug.openSourceWhenStoppedInGenerated`, `$frame` variables, reading
async stack frames).
