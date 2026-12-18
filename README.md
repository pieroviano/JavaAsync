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

Early development. See the [project plan](JavaAsync-Project-Plan.md) and the
[language specification](docs/language-spec.md).

| Works today | Not yet |
|---|---|
| Parsing `async` methods and `await` expressions (contextual keywords; existing code using them as names still parses) | Transformation of async methods (phase 3). Valid async methods are reported as `JA9001` |
| Semantic checks that need no type information (diagnostics `JA1001`–`JA1010`) | Type attribution of awaited expressions |
| Pass-through of files without async methods, byte for byte | |
| Command-line tool with javac-style diagnostics | |

## Building

Requires JDK 17 or later. Maven comes with the Maven Wrapper.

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
java -jar javaasync-compiler/target/javaasync-compiler-0.1.0-SNAPSHOT-cli.jar -d <output-dir> <file-or-directory>...
```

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
└── docs/language-spec.md   the language contract
```
