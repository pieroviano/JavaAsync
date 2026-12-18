# JavaAsync --- Project Plan

## 1. Goal

Build a source-to-source transpiler that adds C#-style `async`/`await`
syntax to Java while generating **ordinary Java source code**.

The transpiler must use Java's existing asynchronous abstractions rather
than introducing a parallel task runtime:

-   `CompletableFuture<Void>` for asynchronous methods without a result.
-   `CompletableFuture<T>` for asynchronous methods returning a value.
-   `CompletionStage<T>` where useful for interoperability.
-   Standard Java executors and scheduling APIs for execution and
    delays.

The generated source must compile with the standard Java compiler
(`javac`). No custom runtime is required for the core language
transformation.

Working project name: **JavaAsync**.

## 2. Design principles

1.  **Java-first API:** use `CompletableFuture<T>`, not a custom
    `Task<T>` type.
2.  **Standard output:** generate readable Java source, not bytecode or
    a proprietary executable format.
3.  **Preserve Java semantics:** evaluation order, exceptions, variable
    scope, return behavior and control flow must remain correct.
4.  **No blocking for `await`:** the primary compilation target must not
    translate `await` into `join()` or `get()`.
5.  **Interoperability:** existing Java methods returning
    `CompletableFuture<T>` or `CompletionStage<T>` should be awaitable.
6.  **Incremental scope:** implement a small, well-defined language
    subset first, then expand it.
7.  **Explicit limitations:** reject unsupported constructs with useful
    diagnostics rather than silently generating incorrect code.

## 3. Proposed syntax

An asynchronous method declares a `CompletableFuture` return type and
uses the `async` modifier:

``` java
public async CompletableFuture<String> getDataAsync() {
    String data = await downloadAsync();
    String result = await processAsync(data);
    return result;
}
```

A method without a result uses `CompletableFuture<Void>`:

``` java
public async CompletableFuture<Void> refreshAsync() {
    await loadAsync();
    await updateAsync();
}
```

The `async` modifier enables `await` within the method. The method's
declared return type remains an ordinary Java type.

### Initial language rules

-   `await` is valid only inside an `async` method.
-   An awaited expression must have a supported future-like type.
-   `await` unwraps `CompletableFuture<T>` to `T`.
-   `return value` completes the returned future with that value.
-   Reaching the end of a `CompletableFuture<Void>` method completes it
    with `null`.
-   Returning a value from a `CompletableFuture<Void>` method is a
    compile-time error.
-   An `async` method must declare `CompletableFuture<T>` (or an
    explicitly supported compatible type).
-   Initially, `async` methods should not support arbitrary synchronous
    return types.

## 4. Architecture

``` text
Extended Java source
        |
        v
Lexer and parser (ANTLR)
        |
        v
AST / syntax model
        |
        v
Semantic analysis and type checking
        |
        v
Async control-flow analysis
        |
        v
State-machine / continuation generator
        |
        v
Standard Java source
        |
        v
javac
```

### 4.1 Front end: ANTLR

Use ANTLR to parse the extended Java syntax.

Two implementation approaches are possible:

-   Extend an existing Java grammar with `async` and `await`.
-   Maintain a Java grammar fork and track relevant upstream grammar
    changes.

Prefer the smallest possible grammar delta. Avoid trying to recognize
Java with regular expressions.

The parser should preserve source locations so diagnostics can point to
the original source file and line.

### 4.2 AST

Build an intermediate representation for the constructs relevant to
asynchronous transformation.

It should represent at least:

-   Method declarations and modifiers.
-   Return types and parameters.
-   Local variable declarations.
-   Expressions and assignments.
-   `await` expressions.
-   Blocks and statements.
-   `if` / `else`.
-   Loops.
-   `return`, `break` and `continue`.
-   `try` / `catch` / `finally`.
-   Method calls and nested expressions.

The AST should retain source spans and enough original syntax
information to generate useful Java output.

### 4.3 Semantic analysis

Validate the extended syntax before code generation.

Responsibilities include:

-   Confirm that `await` appears only in asynchronous methods.
-   Determine the awaited result type.
-   Validate the enclosing method's `CompletableFuture<T>` return type.
-   Check return statements against the declared result type.
-   Resolve overloads and generic types where necessary.
-   Reject unsupported await contexts.
-   Detect invalid control-flow constructs.

**Important:** Java type resolution is a substantial part of the
project. Do not assume that parsing alone is enough to determine whether
an expression returns a `CompletableFuture<T>`. Consider integrating
with the Java compiler's public APIs (JSR 199 / `javax.tools`, and
`com.sun.source.*` where appropriate) or using a Java semantic-analysis
library.

### 4.4 Async transformation

Transform each asynchronous method into a sequence of continuations or
an explicit state machine.

A simple chain is sufficient for some methods:

``` java
public CompletableFuture<String> getDataAsync() {
    return downloadAsync()
        .thenCompose(data -> processAsync(data));
}
```

However, general control flow requires more than a simple chain. The
implementation must preserve local variables, branching, loops,
exceptions and execution order across suspension points.

The recommended long-term design is an explicit state-machine
transformation. Generate a state object or equivalent continuation
structure that stores values which must survive an asynchronous
suspension.

Do not use blocking `join()` or `get()` to implement the primary `await`
semantics.

### 4.5 Java code generation

Generate normal Java source with:

-   Standard imports.
-   Readable method and variable names.
-   Stable, deterministic output.
-   Comments or source mappings that help relate generated code to the
    original source.
-   No dependency on a custom runtime for basic `async` / `await`.

A small optional support library may be introduced later for features
that cannot be expressed conveniently using JDK APIs, such as a
cancellation abstraction.

## 5. Compilation targets

### Primary target: CompletableFuture

The first and authoritative backend should generate non-blocking
`CompletableFuture` code.

Use:

-   `thenApply` for transformations that produce a value.
-   `thenCompose` for transformations that produce another future.
-   `handle`, `exceptionally` or equivalent mechanisms for exception
    paths.
-   `CompletableFuture.completedFuture` for immediate completion where
    appropriate.
-   `CompletableFuture.allOf` and `anyOf` for coordination APIs.

The generator must choose methods based on the actual return type and
control flow, not simply replace every `await` with a fixed method call.

### Optional future target: Virtual Threads

A later backend could generate synchronous-looking methods intended to
run in Java virtual threads.

This is a different execution model: blocking operations can be used
without dedicating an operating-system thread per task, but it is not
equivalent to non-blocking `CompletableFuture` composition.

Keep this backend separate from the primary implementation. Do not let
it complicate the initial language design.

## 6. Implementation phases

### Phase 0 --- Define the language contract

-   [x] Finalize the syntax for `async` methods.
-   [x] Define allowed return types.
-   [x] Define exactly which future-like types can be awaited.
-   [x] Specify exception propagation.
-   [x] Specify execution and continuation behavior.
-   [x] Decide the minimum supported Java version.
-   [x] Document unsupported constructs for the first release.

**Deliverable:** a short language specification and representative
examples.

### Phase 1 --- Repository and toolchain

-   [x] Create the project and build structure.
-   [x] Add the ANTLR toolchain.
-   [x] Select and document the Java grammar baseline.
-   [x] Add a command-line entry point.
-   [x] Implement input-file and output-directory handling.
-   [x] Add a test harness that runs `javac` on generated output.

**Deliverable:** a working transpiler skeleton that can parse and emit
an unchanged or minimally transformed Java compilation unit.

### Phase 2 --- Minimal parser and semantic checks

-   [x] Parse `async` method declarations.
-   [x] Parse `await` expressions.
-   [x] Build the initial AST (superseded: the ANTLR parse tree plus javac attribution serve as the AST).
-   [x] Validate that `await` is inside an `async` method.
-   [x] Validate supported `CompletableFuture<T>` return types.
-   [x] Produce source-positioned diagnostics.

**Deliverable:** valid syntax is recognized; invalid initial constructs
are rejected clearly.

### Phase 3 --- Straight-line asynchronous methods

Support methods with sequential awaits and simple return statements.

-   [x] Transform `await CompletableFuture<T>` into non-blocking
    continuation logic.
-   [x] Support `CompletableFuture<Void>`.
-   [x] Support `CompletableFuture<T>`.
-   [x] Preserve the order of awaited operations.
-   [x] Support expressions and method arguments around await points,
    subject to defined evaluation rules.
-   [x] Generate compilable Java.

**Deliverable:** the basic examples compile and run without blocking.

### Phase 4 --- Local variables and expressions

-   [x] Preserve local variables across suspension points.
-   [x] Handle assignments before and after `await`.
-   [x] Handle multiple awaits in one expression, or reject them
    initially with a clear diagnostic.
-   [x] Preserve Java evaluation order.
-   [x] Handle nested expressions and method calls.
-   [x] Add tests for generic and reference types.

**Deliverable:** common asynchronous application code can be represented
safely.

### Phase 5 --- Control flow

Implement control-flow transformation using the state-machine approach.

-   [x] `if` / `else`.
-   [x] `while`, `do` and `for` loops.
-   [x] `break` and `continue`.
-   [x] Early returns.
-   [x] Nested blocks.
-   [x] Conditions containing awaited expressions, if included in the
    language specification.

**Deliverable:** asynchronous methods with ordinary structured control
flow work correctly.

### Phase 6 --- Exceptions and cleanup

-   [x] Propagate exceptions from awaited futures.
-   [x] Support `try` / `catch`.
-   [x] Support `finally`.
-   [x] Preserve cleanup behavior when an awaited operation fails.
-   [x] Define behavior for cancellation and exceptional completion.
-   [x] Test exceptions thrown before and after suspension points.

**Deliverable:** exception behavior is predictable and covered by tests.

### Phase 7 --- Interoperability and convenience APIs

-   [x] Await methods returning `CompletableFuture<T>`.
-   [x] Consider support for `CompletionStage<T>`.
-   [x] Add examples using `CompletableFuture.allOf` and `anyOf`.
-   [x] Define delay and timeout examples using JDK scheduling APIs.
-   [x] Document executor selection and continuation execution.
-   [x] Investigate cancellation-token interoperability without
    replacing Java's APIs.

**Deliverable:** JavaAsync works naturally with existing Java
asynchronous libraries.

### Phase 8 --- Tooling and release quality

-   [x] Add command-line options and useful error reporting.
-   [x] Add deterministic generation tests.
-   [x] Add compile-and-run integration tests.
-   [x] Add negative tests for invalid syntax and unsupported
    constructs.
-   [x] Test generated code on each supported JDK.
-   [x] Add source mapping or generated-code annotations for debugging.
-   [x] Document installation, usage and limitations.
-   [x] Publish an initial release (v0.1.0).

**Deliverable:** a usable, documented transpiler.

## 7. Testing strategy

Tests must verify runtime behavior, not merely successful parsing or
generated text.

For each feature, use three levels of tests:

1.  **Parser tests:** accepted syntax produces the expected AST; invalid
    syntax is rejected.
2.  **Code-generation tests:** generated Java matches expected
    structural output and is deterministic.
3.  **Integration tests:** generated Java compiles with `javac` and
    executes with the expected result.

Important behavioral cases:

-   Sequential awaits execute in the correct order.
-   Independent futures can run concurrently when explicitly composed
    that way.
-   Exceptions propagate correctly.
-   `catch` and `finally` execute correctly.
-   Loops and early returns behave correctly.
-   Local variables retain their values across suspension.
-   No unexpected blocking occurs.
-   The generated method completes its future exactly once.
-   Null values and exceptional futures are handled correctly.

Include stress tests for many concurrent operations, but keep
timing-sensitive assertions out of ordinary unit tests where possible.

## 8. Initial scope: what not to implement

Avoid making the first release a complete reproduction of C#
asynchronous programming.

Defer:

-   `IAsyncEnumerable<T>`-style asynchronous streams.
-   `CancellationToken` compatibility beyond a basic design.
-   Custom synchronization contexts.
-   Full C# API compatibility.
-   Arbitrary suspension inside every possible Java expression.
-   A virtual-thread backend.
-   IDE integration.
-   Debugger integration beyond basic source mapping.

Add these only after the core transformation is reliable.

## 9. Risks and design questions

### Java grammar and compatibility

Java evolves. A forked grammar can become expensive to maintain. Pin a
Java language version initially and document it.

### Type resolution

Determining the generic result type of a future is not always possible
from syntax alone. Semantic analysis must account for imports, overload
resolution, inheritance and generic substitution.

### Control-flow transformation

This is the most technically challenging part. A naïve `thenCompose`
rewrite can fail for loops, `try/finally`, mutable locals and complex
expressions.

### Exception semantics

`CompletableFuture` wraps and exposes failures differently from ordinary
synchronous Java calls. Define how exceptions are unwrapped and
propagated, and test the behavior.

### Execution policy

The transpiler should not silently choose an unexpected executor.
Document the behavior of generated continuations and consider an
explicit way to select an executor.

### Cancellation

`CompletableFuture.cancel()` does not automatically provide all the
propagation semantics of .NET cancellation tokens. Avoid claiming full
equivalence.

## 10. Suggested first milestone

The first milestone should be deliberately small:

**Input**

``` java
public class Example {
    public async CompletableFuture<String> loadAsync() {
        String value = await fetchAsync();
        return value.toUpperCase();
    }

    private CompletableFuture<String> fetchAsync() {
        return CompletableFuture.completedFuture("hello");
    }
}
```

**Expected properties of the output**

-   It is valid standard Java.
-   `loadAsync()` returns `CompletableFuture<String>`.
-   No `join()` or `get()` is used to implement `await`.
-   The result is `HELLO`.
-   The generated method preserves asynchronous completion and exception
    propagation.

Once this works, add sequential awaits, then locals and expressions,
then structured control flow.

## 11. Definition of done

The project is ready for an initial stable release when:

-   The documented syntax is parsed and semantically validated.
-   Supported asynchronous methods are transformed without blocking.
-   Generated source compiles with the standard Java compiler.
-   Supported control flow and exception behavior are covered by
    integration tests.
-   Unsupported constructs fail with actionable diagnostics.
-   Existing `CompletableFuture`-based Java code can be called without
    adapters.
-   The project documents its Java version, limitations and execution
    behavior.

------------------------------------------------------------------------

**Core recommendation:** treat JavaAsync as a compiler front end plus a
carefully tested asynchronous state-machine generator. Keep
`CompletableFuture` as the public API and runtime foundation, and make
generated Java completely independent of the transpiler at execution
time.

## 12. Recommended project structure
I'd use Maven:

``` Plain text
JavaAsync/
├── pom.xml
├── javaasync-grammar/
│   └── JavaAsync.g4
├── javaasync-compiler/
│   └── src/
│       ├── main/java/
│       └── test/java/
├── examples/
└── README.md
``` 