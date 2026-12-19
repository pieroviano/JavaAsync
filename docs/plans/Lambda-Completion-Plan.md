# Plan: the two lambda features the article still lists as unsupported

The article's "Not supported yet" list for 0.4.0 has two items. This plan implements both for 0.5.0:

1. **Async lambdas that produce streams.** Phase P.
2. **`async(cancellable)` on lambdas.** Phase Q.

Both apply rules that already exist for methods (specification sections 4a, 4c and 7) to lambdas. The principles
stay the same:

- the generated code is plain Java with no runtime library;
- `javac` decides types;
- code that cannot be transformed exactly is rejected, never miscompiled;
- the output for existing code does not change.

## Rules for every phase

- **Build:**
  - `export JAVA_HOME="/c/Program Files/Eclipse Adoptium/jdk-25.0.5.10002-hotspot"`, then
    `./mvnw -o -q install` from the repository root.
  - `cd vscode && npm run test:unit`, if the extension or its TextMate grammar changed.
- **Tests:**
  - runtime tests run with futures that are already complete and with futures completed later, comparing the full
    log;
  - diagnostics tests;
  - editor tests;
  - `SourceMapTest`;
  - an example under `examples/features` with golden files and an `ExamplesTest` test.
  - Existing golden files must not change.
- **Git:**
  - Commit at each milestone, in the repository's message style.
  - Stage only the files you changed; never `git commit -a` or `git add -A`.
  - No AI attribution lines.
  - Do not push.
  - Do not change the version, the README Status table or the article.
- **Docs:** update `docs/language-spec.md` (sections 2, 3, 4a, 4c and 7, and the diagnostic codes table) and
  `docs/interop.md` in the same phase.

## Phase P: async lambdas that produce streams

### Syntax and typing

- An async lambda whose target interface's method returns `Flow.Publisher<T>`, with a non-wildcard `T`, is a
  stream lambda:

  ```java
  Function<Flow.Publisher<Order>, Flow.Publisher<Invoice>> overdue = async orders -> {
      for (await Order o : orders) {
          if (o.isOverdue()) {
              yield return await invoiceFor(o);
          }
      }
  };
  ```

- `javac` decides which kind the lambda is, from the attributed target type, as it does for `CompletableFuture`
  targets. The text of the body does not decide it.
  - A lambda with `yield return` whose target is not a `Flow.Publisher` is an error.
  - A `Flow.Publisher` target whose body has no `yield return` is a valid empty stream, as for methods.
- **A stream lambda needs a block body.** An expression body (`async () -> e`) with a `Flow.Publisher` target is a
  new JA1xxx error. Its only meaning would be a value to return, and a stream cannot return a value.
- **Inside a stream lambda,** the rules of section 4c apply as for a stream method:
  - `yield return e;` emits an item, `return;` ends the stream, `return e;` is an error;
  - `await` and `for (await ...)` are allowed;
  - `yield return` in a nested lambda or class is still JA1017.
- **Where javac cannot decide the target:** a stream lambda passed to an overloaded or generic method is attributed
  in context, as async lambdas already are. A case where the kind cannot be decided before the body is typed is
  reported, never guessed.

### Semantics and generated code

- The same as a stream method (section 4c):
  - the stream is cold, and each subscriber runs the body from the start;
  - demand is respected, and signals are never concurrent;
  - cancel stops the body at its `yield return`, running `finally` blocks.
- Every call of the lambda returns a new publisher.
- Reuse the stream method generator for a lambda body, as phase C reused the async method generator for async
  lambdas. A stream lambda nested in an async method or a stream method has its own frame, and copies the variables
  it captures by the existing rules.

### Done when

There are tests for:

- an expression-body error;
- a wrong target type;
- `yield return` in a lambda whose target returns a future;
- an empty stream lambda;
- a stream lambda inside an async method, capturing a variable kept across `await`;
- a stream lambda as a `Function` argument;
- `for (await ...)` over a stream lambda's publisher;
- cancellation with `finally`;
- two subscribers;
- constant stack depth with `request(1)` inside `onNext`;
- editor features: hover on `await`, keyword tokens, diagnostics;
- source mapping.

## Phase Q: `async(cancellable)` on lambdas

### Syntax

- `async(cancellable)` followed by the lambda's parameters:
  - `async(cancellable) x -> ...`
  - `async(cancellable) (a, b) -> ...`
  - `async(cancellable) () -> ...`
  - `async(cancellable) (String s) -> ...`
- **Unchanged:** `async (cancellable) -> body` is still a lambda with one parameter named `cancellable`, which is
  what it means today and what a test pins. The marker form always has the lambda's own parameter list after `)`.
  Document this in the specification, with both forms side by side.
- JA1015 is no longer reported for these forms, and is retired as JA9001 was.
- **On a stream lambda,** `async(cancellable)` stays an error, as JA1018 is for stream methods: the subscription's
  `cancel()` is the way to stop a stream.

### Semantics

- The same as a cancellable method (section 7), applied to the future that this call of the lambda returns.
  - An `await` that resumes after that future was cancelled throws `CancellationException`, including awaits in
    `catch` and `finally`.
  - The awaited stage is not cancelled.
- Each call of the lambda has its own future, and cancelling one does not affect other calls.
- A plain async lambda's output does not change.

### Done when

There are tests for:

- the four parameter forms;
- `async (cancellable) -> ...` still being a lambda with a parameter;
- cancellation while suspended;
- `catch (CancellationException e)` in the body;
- `finally` running once;
- two calls of the same lambda, one cancelled;
- a cancellable lambda inside a cancellable method, each with its own future;
- the JA1018-style error on a stream lambda;
- editor features: tokens and diagnostics;
- the TextMate grammar highlighting `cancellable` in the lambda form.
