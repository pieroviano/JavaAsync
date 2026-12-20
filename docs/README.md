# JavaAsync documentation

JavaAsync adds C#-style `async`/`await` to Java: `.jasync` files are translated into plain Java built on
`CompletableFuture`, with no runtime library. Start with the [project README](../README.md) for an overview,
installation and a first example.

## Language

- [Language specification](language-spec.md): the syntax and rules of async methods, async lambdas, `await` and asynchronous streams, execution,
  exceptions and cancellation, and the supported Java versions. Also covers:
  - how the generated state machines work, and which constructs are still rejected, and why
    ([section 11](language-spec.md#11-current-implementation-state-machines));
  - every diagnostic code the compiler reports ([diagnostic codes](language-spec.md#diagnostic-codes)).
- [Working with Java's asynchronous APIs](interop.md): using the JDK's own tools with async methods:
  - [`allOf` and `anyOf`](interop.md#composition-allof-and-anyof);
  - [delays and timeouts](interop.md#delays-and-timeouts);
  - [which thread runs the code after `await`](interop.md#threads-where-code-after-await-runs);
  - [streams on `Flow.Publisher`](interop.md#streams-flowpublisher);
  - [cancellation](interop.md#cancellation), including `async(cancellable)`.

  Each section has a runnable example in [examples/interop](https://github.com/pieroviano/JavaAsync/tree/main/examples/interop)
  or, for streams, [examples/features](https://github.com/pieroviano/JavaAsync/tree/main/examples/features).

## Building

- [Build integration](build-integration.md): the Maven plugin ([usage](build-integration.md#usage),
  [what it does](build-integration.md#what-the-plugin-does), [debugging](build-integration.md#debugging)) and the
  [Gradle plugin](build-integration.md#gradle), and how m2e and Buildship set up projects in Eclipse
  ([Eclipse: m2e, Buildship and plain projects](build-integration.md#eclipse-m2e-buildship-and-plain-projects)).

## Editor

- [JavaAsync in VS Code](vscode.md): the extension guide:
  - [setup](vscode.md#setup), with the [VSIX download](../vscode/dist/javaasync-0.9.0.vsix);
  - [navigation between `.jasync` and Java](vscode.md#navigation-between-jasync-and-java);
  - [tests written in `.jasync`](vscode.md#tests-written-in-jasync);
  - [debugging](vscode.md#debugging);
  - [limitations](vscode.md#limitations).
- [Extension README](https://github.com/pieroviano/JavaAsync/blob/main/vscode/README.md): the extension's features and settings.
- [JavaAsync in Eclipse](eclipse.md): the Eclipse plugin guide:
  - [setup](eclipse.md#setup), with the update site;
  - [features](eclipse.md#features);
  - [navigation between `.jasync` and Java](eclipse.md#navigation-between-jasync-and-java);
  - [debugging](eclipse.md#debugging);
  - [tests written in `.jasync`](eclipse.md#tests-written-in-jasync);
  - [limitations](eclipse.md#limitations).

## Articles

- [Async/await in Java, in VS Code](articles/async-await-in-java-with-vscode.md): why async/await, how JavaAsync
  works, and the VS Code workflow.

## Examples

- [examples/milestone1](https://github.com/pieroviano/JavaAsync/tree/main/examples/milestone1): a first async method and its generated Java.
- [examples/interop](https://github.com/pieroviano/JavaAsync/tree/main/examples/interop): the examples of [interop.md](interop.md).
- [examples/features](https://github.com/pieroviano/JavaAsync/tree/main/examples/features): async lambdas, `await ... on executor`, `await` in switches, local classes across `await`, and streams consumed with `for (await ...)` and produced with `yield return`.
