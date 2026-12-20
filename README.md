# JavaAsync

A source-to-source transpiler that adds C#-style `async`/`await` to Java and
generates ordinary Java source on top of `CompletableFuture`. The generated code
needs no runtime library.

```java
public async CompletableFuture<String> loadAsync() {
    String value = await fetchAsync();
    return value.toUpperCase();
}
```

An async method returns a `CompletableFuture<T>` and runs without blocking. `await`
suspends it until a `CompletionStage` completes, then continues where it left off.
This works inside expressions, loops, `switch`, and `try`/`catch`/`finally`. The
generated code for the [first example](examples/milestone1/Example.jasync) is in
[the golden test file](javaasync-compiler/src/test/resources/golden/examples/milestone1/Example.java).

## Status

Version 0.9.0 is in development; 0.1.0 is the latest release. See the
[language specification](docs/language-spec.md) and the [interop guide](docs/interop.md).

| Works | Not yet |
|---|---|
| `await` in any expression, preserving Java's evaluation order, and in `if`, loops, `switch` statements and expressions (also with patterns and `case null`), `yield`, `assert`, labeled blocks, `try`/`catch`/`finally` and try-with-resources | A virtual-thread backend (not planned: plain virtual threads already suit blocking code) |
| Async lambdas (`async x -> ...`), also producing streams or marked `async(cancellable)`, and async methods in local and anonymous classes | |
| Asynchronous streams on `Flow.Publisher`: `for (await T x : source)` consumes one, an `async Flow.Publisher<T>` method or lambda with `yield return` produces one | |
| `await e on executor`, which resumes the method on that executor | |
| `async(cancellable)`: an `await` after the method's future was cancelled throws `CancellationException` ([details](docs/interop.md#cancellation)) | |
| `CompletableFuture<T>`, `CompletionStage<T>` or `Flow.Publisher<T>` as the return type | |
| Type checking through `javac`, with errors reported at `.jasync` positions | |
| Awaiting any `CompletionStage`; async methods in classes, interfaces, enums and records; generic and static methods | |
| Files without async methods are copied unchanged, byte for byte | |
| A Maven plugin, a Gradle plugin, a VS Code extension ([guide](docs/vscode.md)) and an Eclipse plugin ([guide](docs/eclipse.md)), with breakpoints in `.jasync` files | |

The few constructs that cannot be transformed without changing their meaning are reported as errors (`JA9004` and
`JA9005`; the specification explains why each one cannot be made exact, see
[section 11](docs/language-spec.md#11-current-implementation-state-machines)).
They are never miscompiled.

## Requirements

- The transpiler needs a **JDK** (not a JRE), version 25 or later, because it
  type-checks the code with `javac`. It is tested on JDK 25.
- The generated code compiles with any JDK that accepts the input itself. It uses
  only `CompletableFuture` and `CompletionStage` APIs that have existed since
  Java 8.

## Installation

Download `javaasync-compiler-0.1.0-cli.jar` from the
[v0.1.0 release](https://github.com/pieroviano/JavaAsync/releases/tag/v0.1.0); it needs
nothing else on the class path. Or build from source:

```shell
# JAVA_HOME must point to a JDK 25+
./mvnw verify          # Windows: mvnw.cmd verify
```

This produces the self-contained command-line jar
`javaasync-compiler/target/javaasync-compiler-<version>-cli.jar`.

## Usage

```shell
java -jar javaasync-compiler-<version>-cli.jar -d <output-dir> [-cp <class-path>] [-sourcepath <path>] [-encoding <charset>]
    [--source-map] [--diagnostics=json] <file-or-directory>...
```

- All inputs are compiled together, so they can refer to each other. `-cp` lists
  the compiled classes and jars that they use.
- `-sourcepath` lists roots of `.java` sources that the files use and that are not compiled yet.
- Directories are searched for `*.jasync` files. Each file becomes
  `<output-dir>/<package path>/<name>.java`.
- Diagnostics go to standard error, formatted like `javac`'s: a
  `file:line:column: error: CODE: message` line, followed by the source line and
  a caret.
- Nothing is written if any file has errors.
- `--source-map` also writes `<name>.java.jasyncmap` next to each generated file: JSON that
  gives, for every line of the generated file, the line of the `.jasync` source it comes from
  (`{"version":1,"source":"Name.jasync","generated":"Name.java","lines":[1,1,2,...]}`, where
  element `i` of `lines` is for generated line `i + 1`).
- `--diagnostics=json` prints the diagnostics as one JSON document on standard output
  (`{"diagnostics":[{"source":...,"line":3,"column":9,"severity":"error","code":"JA1005","message":...}]}`)
  instead of text on standard error. The default output is unchanged.
- Exit codes: 0 success, 1 errors in the sources, 2 usage error, 3 I/O error,
  4 internal error (please report it with the input that caused it).

Compile the output like any other Java source, for example:

```shell
java -jar javaasync-compiler-<version>-cli.jar -d build/generated src/main/jasync
javac -d build/classes $(find build/generated -name '*.java')
```

### Maven

The `javaasync-maven-plugin` translates `src/main/jasync` and `src/test/jasync` as part of the build, so that
`.java` and `.jasync` files can use each other, and keeps the `.jasync` line numbers for debuggers.
See [docs/build-integration.md](docs/build-integration.md).

### Gradle

The plugin `dev.javaasync` (`javaasync-gradle-plugin/`, a separate Gradle build with its own wrapper) adds a generation
task before `compileJava` for each source set and writes the debugging line map into the classes. See
[docs/build-integration.md](docs/build-integration.md#gradle).

### Visual Studio Code

The extension in [vscode/](vscode/README.md) edits `.jasync` files with errors as you type, writes the generated
Java on save, and works together with the Java extension (`redhat.java`), so that Java files see the async
classes. It also navigates from `.jasync` into the JDK and libraries, finds references and the call hierarchy through the
Java extension, and warns when the project uses another JavaAsync version than the extension. It is not on the Marketplace; install
the VSIX in the repository, [vscode/dist/javaasync-0.9.0.vsix](vscode/dist/javaasync-0.9.0.vsix), with
`code --install-extension javaasync-0.9.0.vsix`, or build it with `npm run package` in `vscode/`. Setup, navigation,
tests and limits are in [docs/vscode.md](docs/vscode.md); a project to try is
[samples/vscode-sample](samples/vscode-sample/README.md).

### Eclipse

The plugin in [eclipse/](eclipse/) gives Eclipse 2026-12 the same features: errors as you type, completion, hover and
quick fixes in `.jasync` files (through LSP4E and the same language server), the generated Java on save for JDT,
generated files redirected to their `.jasync` source, and breakpoints in `.jasync` files. Maven projects are set up by
m2e, Gradle projects by Buildship. It is not on a p2 site or the Eclipse Marketplace; build the update site with
`./mvnw -f eclipse/pom.xml verify` and install the zip with **Help > Install New Software > Add > Archive**. Setup,
features, debugging and limits are in [docs/eclipse.md](docs/eclipse.md).

### Reading and debugging generated code

Each async method becomes a state machine inside the same method, with the same
signature. In stack traces, the body's frames appear as the step lambda of that
method (`lambda$<method>$N`, in the same class). A generated file
starts with a comment naming its `.jasync` source, and the marker line
`// @javaasync-generated source=<name>.jasync`, which tools use to recognize generated files.
Each state is marked
`// line N` and each suspension `// await, line N`, with line numbers referring to
the source. Local variables are fields of a local class `$Frame`, so a debugger
shows them as `$frame.name`. Breakpoints can be set in `.jasync` files; see
[docs/vscode.md](docs/vscode.md#debugging) and [docs/eclipse.md](docs/eclipse.md#debugging).

## Limitations

- See the [specification, section 11](docs/language-spec.md#11-current-implementation-state-machines)
  for the constructs that cannot contain `await` yet.
- The method body continues on the thread that completes the awaited stage. Awaiting
  a stage does not move the method to another executor; write `await e on executor`
  to continue on one ([details](docs/interop.md#threads-where-code-after-await-runs)).
- Cancelling the returned future does not stop the method body. Pass a
  cancellation signal instead ([pattern](docs/interop.md#cancellation)).
- Input syntax is Java 17. Later syntax is accepted where the grammar supports it,
  and `javac` attributes it with the language level of the JDK running the
  transpiler.
- Types named `async` or `await` are not supported.

## Development

```shell
./mvnw verify
# Also parse a large body of plain Java, e.g. java.base extracted from the JDK's lib/src.zip:
./mvnw -pl javaasync-grammar test -Dtest=PlainJavaCorpusTest -Djavaasync.corpus=<dir>
```

The tests compile the generated code with `javac` (`-Xlint:all -Werror`) and run
it. `EquivalenceTest` checks that each scenario behaves exactly like the same code
run synchronously, with futures that are already complete and with futures that
complete later. CI builds on JDK 25.

```text
JavaAsync/
├── pom.xml                  parent build (Java 25, ANTLR 4.13.2, JUnit 6)
├── javaasync-grammar/       ANTLR grammar (fork of grammars-v4 Java, see UPSTREAM.md) and generated parser
├── javaasync-compiler/      analysis, code generation, CLI (javaasync.compiler.cli.Main)
├── javaasync-smap/          writes the debug information (JSR-45 SMAP) into class files
├── javaasync-maven-plugin/  Maven goals generate, generate-test, inject-smap, inject-test-smap
├── javaasync-gradle-plugin/ the Gradle plugin dev.javaasync (a separate Gradle build, not in the Maven reactor)
├── javaasync-language-server/  language server (LSP over stdio): diagnostics as you type, Java on save
├── vscode/                  the Visual Studio Code extension (TypeScript, built with npm, not part of Maven)
├── eclipse/                 the Eclipse plugin (Tycho build: bundle, feature, p2 update site, tests; not part of the reactor)
├── examples/                sample .jasync sources, checked by the tests
└── docs/                    language-spec.md (the language contract), interop.md (JDK APIs, threads,
                             cancellation), vscode.md, eclipse.md, build-integration.md, articles/
```
