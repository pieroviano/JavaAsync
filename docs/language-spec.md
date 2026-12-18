# JavaAsync language specification (draft, v0.1)

This is the contract for the first release. "Enforced" marks rules the
compiler checks today; the rest describe what the transformation (phase 3
onwards) must implement.

## 1. Source files

- JavaAsync sources use the extension `.jasync`, so that `javac` and IDEs never
  mistake them for Java.
- Each `.jasync` file produces one `.java` file at
  `<output>/<package path>/<file name>.java`.
- Apart from the additions below, the input is Java 17 syntax, as covered by the
  pinned grammar (`javaasync-grammar/UPSTREAM.md`).

## 2. Syntax

```java
public async CompletableFuture<String> getDataAsync() {
    String data = await downloadAsync();
    return await processAsync(data);
}
```

- `async` is a method modifier. It may appear in any order among the other
  modifiers, on class, enum, record and interface methods (generic or not).
- `await e` is a unary prefix operator with the precedence of the other unary
  operators: `await a.b()` is `await (a.b())`, and `await f() + 1` is
  `(await f()) + 1`.
- Both are **contextual keywords**. Existing code that uses them as names keeps
  working:
  - `async` is a modifier only in a modifier position; elsewhere it is an identifier.
  - `await` is the operator only inside the body of an `async` method, including
    the lambdas inside it. Everywhere else, including the method's parameters and
    any class declared inside the body, it is an identifier. Inside an async
    body, `await(x)` is the operator applied to `(x)`; to call a method named
    `await` there, qualify it: `this.await(x)`.
- Types named `async` or `await` are not supported.

## 3. Async methods (enforced)

| Rule | Code |
|---|---|
| `async` only on method declarations (not types, fields, constructors, local classes) | JA1001 |
| `async` at most once | JA1002 |
| The method has a body (not `abstract`, `native`, or an interface method without `default`/`static` body) | JA1003 |
| The return type is `CompletableFuture<T>` (simple or `java.util.concurrent.` qualified name) with a non-wildcard `T`; arrays, raw types, `void` and other types are rejected | JA1004 |
| No `throws` clause: exceptions are reported through the returned future (section 6) | JA1005 |
| Not `synchronized`: the lock would be released at the first `await` | JA1006 |
| With `T` = `Void`, `return;` only; reaching the end completes the future with `null` | JA1007 |
| With any other `T`, every `return` has a value | JA1008 |

The return type check is by name. Phase 3 confirms through type attribution that
the name refers to `java.util.concurrent.CompletableFuture`. It also reports an
async method whose body can complete normally without a value (non-`Void` `T`).

## 4. Await expressions

- The operand must have a static type that is a subtype of
  `java.util.concurrent.CompletionStage<T>`. This includes `CompletableFuture<T>`
  and any library type that implements `CompletionStage`. The expression has type
  `T`. *(Phase 3, needs type attribution.)*
- Not allowed (enforced):
  - inside a lambda, even within an async method (JA1009); async lambdas are not
    supported;
  - inside a `synchronized` block (JA1010).
- Positions that the first transformation does not support are rejected with a
  diagnostic, never miscompiled. Phase 4 decides on await in conditions, in
  operands of `&&`, `||` and `?:`, and multiple awaits in one expression.
  Evaluation order stays left to right, as in Java.

## 5. Execution

- Calling an async method runs its body synchronously on the caller's thread
  until the first `await` of a stage that is not yet complete. The method then
  returns its `CompletableFuture`.
- `await` never blocks: the generated code never calls `join()` or `get()` to
  implement it.
- If the awaited stage is already complete, execution continues immediately on
  the same thread.
- Otherwise the rest of the method runs on the thread that completes the stage, as
  a non-`Async` completion callback. JavaAsync never switches executors on its
  own. To continue on a given executor, await a stage that hops, for example
  `await stage.thenApplyAsync(x -> x, executor)`.
- Loops whose awaits complete immediately must run in constant stack depth: the
  state machine iterates rather than recursing on completed stages.
- The returned future completes exactly once.

## 6. Exceptions

- Any exception from the body, thrown before or after an `await`, completes the
  returned future exceptionally. It is never thrown to the caller of the async
  method.
- When the awaited stage completes exceptionally, `await` throws the original
  exception. A `CompletionException` wrapper with a non-null cause is removed, so
  `catch (IOException e)` works as it would around a synchronous call. A cancelled
  stage throws `CancellationException`.
- Checked exceptions: the body is checked as if the method declared
  `throws Throwable`, and `await` counts as able to throw any exception. Code in
  the body may call methods that throw checked exceptions, and may catch any
  exception type around an `await`, without wrapping.
- `try`/`catch`/`finally` and try-with-resources keep their Java meaning across
  `await` (phase 6). `finally` blocks and `close()` calls run once, on whichever
  thread is executing at that point.

## 7. Cancellation

Cancelling the returned future (`cancel(true)` or `cancel(false)`) completes it
with a `CancellationException`, as for any `CompletableFuture`. In this version
the method body is **not** interrupted or stopped: it runs to completion and its
result is discarded. Cooperative cancellation is a later design (plan, phase 7).

## 8. Java versions

- The transpiler runs on Java 17 or later.
- Input syntax: Java 17, per the grammar baseline.
- Generated code uses only `CompletableFuture`/`CompletionStage` APIs available
  since Java 8, plus whatever the input itself uses. It needs no JavaAsync
  runtime library.

## 9. Not in the first release

Async lambdas, asynchronous streams, `CompletionStage<T>` or other types as the
declared return type, custom continuation executors, cancellation tokens, and a
virtual-thread backend.

## 10. Implementation note: type attribution

The compiler resolves types through `javac` rather than reimplementing Java's type
system. It builds a *desugared view* of each file in which:

- `async` is removed;
- the body is checked as if it declared `throws Throwable`;
- each `await e` becomes a call to a generic helper
  `static <T> T await(CompletionStage<T> s) throws Throwable`.

It then attributes this view with the JDK compiler API (`javax.tools` and
`com.sun.source.util.JavacTask`). This yields each awaited expression's type `T`,
checks that operands are `CompletionStage`s, and reuses `javac`'s overload
resolution, generic inference and flow analysis (for example, a missing `return`).
Diagnostics are mapped back to the `.jasync` source positions. The helper exists
only in this in-memory view, never in the generated output.

## Diagnostic codes

| Code | Meaning |
|---|---|
| JA0001 | Syntax error |
| JA1001–JA1010 | Async/await rules, sections 3–4 |
| JA9001 | Valid async method, but the transformation is not implemented yet (temporary) |
