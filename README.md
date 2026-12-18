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

## Status

Early development. See the [project plan](docs/plans/JavaAsync-Project-Plan.md), the
[interop guide](docs/interop.md) and the
[language specification](docs/language-spec.md).

| Works today | Not yet |
|---|---|
| Async methods transformed into non-blocking state machines: `await` in any expression with Java's evaluation order, in `if`, loops, `switch`, labeled blocks, `try`/`catch`/`finally` and try-with-resources | `await` in switch expressions and `assert`; pattern switches around `await` |
| Type checking through `javac`, with errors reported at `.jasync` positions | |
| Awaiting any `CompletionStage`; async methods in classes, interfaces, enums, records; generic and static methods | Async lambdas |
| Pass-through of files without async methods, byte for byte | |

Unsupported constructs are reported (`JA9001`, `JA9004`–`JA9006`), never miscompiled. The
generated code for the [first example](examples/milestone1/Example.jasync) is in
[the golden test file](javaasync-compiler/src/test/resources/golden/examples/milestone1/Example.java).

## Building

Requires JDK 17 or later; the transpiler itself needs a JDK (not a JRE) at run
time, because it uses `javac` for type checking. Maven comes with the Maven
Wrapper.

```shell
# JAVA_HOME must point to a JDK
./mvnw verify          # Windows: mvnw.cmd verify
```

To check the grammar against a large body of plain Java, for example the
extracted JDK `lib/src.zip`, run:

```shell
./mvnw -pl javaasync-grammar test -Dtest=PlainJavaCorpusTest -Djavaasync.corpus=<dir>
```

## Usage

```shell
java -jar javaasync-compiler/target/javaasync-compiler-0.1.0-SNAPSHOT-cli.jar -d <output-dir> [-cp <class-path>] <file-or-directory>...
```

All inputs are compiled together. `-cp` lists the classes and jars they use.
Directories are searched for `*.jasync` files. Each file becomes
`<output-dir>/<package path>/<name>.java`. Diagnostics go to standard error as
`file:line:column: error: CODE: message`. Nothing is written if any file has
errors. Exit codes: 0 success, 1 compile errors, 2 usage error, 3 I/O error.

## Layout

```text
JavaAsync/
├── pom.xml                  parent build (Java 17, ANTLR 4.13.2, JUnit 6)
├── javaasync-grammar/       ANTLR grammar (fork of grammars-v4 Java, see UPSTREAM.md) and generated parser
├── javaasync-compiler/      analysis, code generation, CLI (javaasync.compiler.cli.Main)
├── examples/                sample .jasync sources, checked by the tests
└── docs/                    language-spec.md (the language contract), interop.md (JDK APIs, threads,
                             cancellation), plans/ (project plan)
```
