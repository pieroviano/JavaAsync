# JavaAsync documentation

JavaAsync adds C#-style `async`/`await` to Java: `.jasync` files are translated into plain Java built on
`CompletableFuture`, with no runtime library. Start with the [project README](../README.md) for an overview,
installation and a first example.

## Language

- [Language specification](language-spec.md): the syntax and rules of async methods and `await`, execution,
  exceptions and cancellation, and the supported Java versions. Also covers:
  - how the generated state machines work, and which constructs cannot contain `await` yet
    ([section 11](language-spec.md#11-current-implementation-state-machines));
  - every diagnostic code the compiler reports ([diagnostic codes](language-spec.md#diagnostic-codes)).
- [Working with Java's asynchronous APIs](interop.md): using the JDK's own tools with async methods:
  - [`allOf` and `anyOf`](interop.md#composition-allof-and-anyof);
  - [delays and timeouts](interop.md#delays-and-timeouts);
  - [which thread runs the code after `await`](interop.md#threads-where-code-after-await-runs);
  - [cancellation](interop.md#cancellation).

  Each section has a runnable example in [examples/interop](https://github.com/pieroviano/JavaAsync/tree/main/examples/interop).

## Building

- [Build integration](build-integration.md): the Maven plugin ([usage](build-integration.md#usage),
  [what it does](build-integration.md#what-the-plugin-does), [debugging](build-integration.md#debugging)) and the
  [Gradle plugin](build-integration.md#gradle).

## Editor

- [JavaAsync in VS Code](vscode.md): the extension guide:
  - [setup](vscode.md#setup);
  - [navigation between `.jasync` and Java](vscode.md#navigation-between-jasync-and-java);
  - [tests written in `.jasync`](vscode.md#tests-written-in-jasync);
  - [debugging](vscode.md#debugging);
  - [limitations](vscode.md#limitations).
- [Extension README](https://github.com/pieroviano/JavaAsync/blob/main/vscode/README.md): the extension's features and settings.

## Articles

- [Async/await in Java, in VS Code](articles/async-await-in-java-with-vscode.md): why async/await, how JavaAsync
  works, and the VS Code workflow.

## Examples

- [examples/milestone1](https://github.com/pieroviano/JavaAsync/tree/main/examples/milestone1): a first async method and its generated Java.
- [examples/interop](https://github.com/pieroviano/JavaAsync/tree/main/examples/interop): the examples of [interop.md](interop.md).
- [examples/features](https://github.com/pieroviano/JavaAsync/tree/main/examples/features): async lambdas, `await ... on executor`, and `await` in switches.
