# JavaAsync language specification (draft, v0.3)

This is the contract for the first release. "Enforced" marks rules the
compiler checks today. Section 11 describes the generated state machine and lists
the temporary restrictions of the current implementation (plan phases 4–6).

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
- `async(cancellable)` is the same modifier with an option: the method, or the lambda, stops at the first await after
  its own future was cancelled (section 7). `cancellable` is the only word allowed in the parentheses (JA1014). On a
  lambda the option comes before the lambda's own parameter list, which always follows the `)`:
  `async(cancellable) x -> ...`, `async(cancellable) (a, b) -> ...`, `async(cancellable) () -> ...`,
  `async(cancellable) (String s) -> ...`. `async (cancellable) -> body`, with `->` right after the parentheses, is
  still a plain async lambda with one parameter named `cancellable`.
- `await e` is a unary prefix operator with the precedence of the other unary
  operators: `await a.b()` is `await (a.b())`, and `await f() + 1` is
  `(await f()) + 1`.
- `async` before a lambda makes it an async lambda: `async x -> ...`,
  `async (x, y) -> ...`, `async (String s) -> { ... }`, `async () -> await f()`
  (section 4a). `async(a)` is a call of a method named `async`: `async (...)` is a
  lambda only when `->` follows.
- `for (await T x : source) statement` consumes an asynchronous stream, a `java.util.concurrent.Flow.Publisher`
  (section 4b). `var` and modifiers such as `final` are allowed: `for (await final var x : source)`.
- `yield return e;` emits an item in the body of an async method that returns `Flow.Publisher<T>`, or of an async lambda
  whose target returns one (section 4c).
- `await e on x` resumes the method on the executor `x` (section 5). `on` binds
  like the operand of `await`: `await f() on pool + 1` is
  `(await f() on pool) + 1`, and `await a.b() on c.d()` takes the operands
  `a.b()` and `c.d()`.
- These are **contextual keywords**. Existing code that uses them as names keeps
  working:
  - `async` is a modifier only in a modifier position; elsewhere it is an identifier.
  - `await` is the operator, and the first word of `for (await ...)`, only inside the body of an `async` method or of an
    async lambda, including the ordinary lambdas inside them. The nearest enclosing
    async method or async lambda counts. Everywhere else, including the method's parameters and
    any class declared inside the body, it is an identifier. Inside an async
    body, `await(x)` is the operator applied to `(x)`; to call a method named
    `await` there, qualify it: `this.await(x)`.
  - `on` is a keyword only between the operand of an `await` and its executor.
    Everywhere else it is an identifier, so variables, fields and methods named
    `on` keep working. Using `on` after an expression that is not an `await`
    operand is JA1012. A prefix operator before the await does not take the
    clause: `-await f() on x` is JA1012 (`on` would apply to `-await f()`);
    write `-(await f() on x)`. A cast works: `(T) await f() on x`.
- Types named `async` or `await` are not supported.

## 3. Async methods (enforced)

| Rule | Code |
|---|---|
| `async` only on method declarations (not types, fields, constructors, local classes) | JA1001 |
| `async` at most once | JA1002 |
| `async(...)` has the word `cancellable` and nothing else (section 7) | JA1014 |
| The method has a body (not `abstract`, `native`, or an interface method without `default`/`static` body) | JA1003 |
| The return type is `CompletableFuture<T>` or `CompletionStage<T>` (simple or `java.util.concurrent.` qualified name), or `Flow.Publisher<T>` (section 4c), with a non-wildcard `T`; arrays, raw types, `void` and other types, including subclasses of `CompletableFuture` and other future types, are rejected | JA1004 |
| No `throws` clause: exceptions are reported through the returned future (section 6) | JA1005 |
| Not `synchronized`: the lock would be released at the first `await` | JA1006 |
| With `T` = `Void`, `return;` only; reaching the end completes the future with `null`. In a method that returns `Flow.Publisher<T>`, and in an async lambda with a `yield return` or a `Flow.Publisher` target, `return;` only: items are emitted with `yield return` | JA1007 |
| With any other `T`, every `return` has a value | JA1008 |
| Identifiers starting with `$` are not used in the parameters or body (they are reserved for the generated state machine) | JA1011 |

With a `CompletionStage<T>` return type the generated method keeps that declared type and
returns its `CompletableFuture<T>`, which is a `CompletionStage<T>`; callers, including
plain Java, see a `CompletionStage<T>` and nothing else changes. Other types are rejected
because the generator would have to construct them and their completion contract is unknown.

An async method may be a member of a local or anonymous class, also one declared in the body of an async
method or lambda. `this` is then the instance of that class, and the local variables of the body around
it are captured as Java requires (they are effectively final); section 11 describes how they are read.
This holds in an ordinary method, constructor, initializer or field initializer as well: there the class
is left as written and only the async method is lowered, to its own state machine. The rules of this section apply
to the method as to any other. `await` stays valid only in the body of an async method or lambda, so a
synchronous method of the same class cannot use it. There is no `async new I() { ... }` and no `async` class: the
only meaning it could have, "every method of the class is async", is expressed by marking those methods `async`
(`async` on a class is JA1001, and `async new` is rejected).

These checks are by name. Type attribution (section 10) then confirms that the
return type is `java.util.concurrent.CompletableFuture` or `java.util.concurrent.CompletionStage`, that each returned value
is assignable to `T`, and that a body with a non-`Void` `T` cannot complete
normally without returning; violations are reported as JA0002.

## 4. Await expressions

- The operand must have a static type that is a subtype of
  `java.util.concurrent.CompletionStage<? extends T>`. This includes
  `CompletableFuture<T>` and any library type that implements `CompletionStage`.
  The expression has type `T` (enforced, JA0002).
- In `await e on x`, `x` must be assignable to `java.util.concurrent.Executor`
  (enforced by `javac`, JA0002). `e` is evaluated, then `x`, left to right.
- Not allowed (enforced):
  - inside an ordinary lambda, even within an async method or async lambda
    (JA1009); make the lambda async;
  - inside a `synchronized` block (JA1010).
- Positions that the current transformation does not support are rejected with a
  diagnostic, never miscompiled (section 11). Evaluation order stays left to
  right, as in Java.

## 4a. Async lambdas

`async` before the parameters of a lambda makes the lambda async. Each call of it
behaves like a call of an async method: the body runs on the caller's thread until
the first `await` of a stage that is not complete, then the call returns a
`CompletableFuture`, and an exception completes that future.

```java
Function<String, CompletableFuture<String>> load = async name -> await fetch(name) + "!";
Supplier<CompletableFuture<Void>> job = async () -> {
    for (String s : items) {
        await send(s);
    }
};
```

- **Target type.** The lambda's target must be a functional interface whose method
  returns `CompletableFuture<T>`, `CompletionStage<T>` or `Flow.Publisher<T>` with a non-wildcard `T` (a
  `Flow.Publisher<T>` makes it a stream lambda, section 4c):
  `Supplier<CompletableFuture<T>>`, `Function<A, CompletionStage<T>>` (also the function
  of `thenCompose`), a user interface. `javac` infers `T`, also
  where the target is a generic method's parameter (`<R> run(Supplier<CompletableFuture<R>>)`).
  Any other target is JA1013, for example a `Consumer` (`list.forEach(async x -> ...)`)
  or `Supplier<String>`. A lambda with a `yield return` needs a `Flow.Publisher<T>` target, also JA1013.
- **Body.** As for a method: `return v;` completes the future with `v`; the body is
  checked as if it threw `Throwable`; `await` is not allowed in a `synchronized`
  block (JA1010) or in an ordinary lambda inside it (JA1009); identifiers that start
  with `$` are reserved (JA1011). An expression body `async () -> e` means
  `async () -> { return e; }`.
- **Cancellable.** `async(cancellable) x -> ...` is an async lambda that stops when its own future is cancelled, as a
  cancellable method does (section 7). `async (cancellable) -> ...` is a lambda with a parameter named
  `cancellable`, not the option: the option is always followed by the lambda's parameters. Each call has its own
  future, so cancelling one call leaves the others alone, and a cancellable lambda in a cancellable method is
  independent of the method.

```java
Function<List<String>, CompletableFuture<Integer>> fetchAll = async(cancellable) keys -> {
    int total = 0;
    for (String key : keys) {
        total += (await fetch(key)).length();
    }
    return total;
};
```

- **Void.** With `T` = `Void` the body may `return;` or reach its end, and
  completes the future with `null`. A body that returns no value and does not end
  with `throw` is checked against `CompletableFuture<Void>`: if the target's `T` is
  another type, `javac` reports it (JA0002), as it does for a method that does not
  return a value. A `return;` where `T` is not `Void` is JA0002 too.
- **Captures.** A lambda inside an async method or async lambda captures variables
  by the rules of section 11 (a copy made where the lambda is created). An async
  lambda inside an async lambda has its own state machine. An async lambda needs no
  enclosing async method: it may be in any method, constructor, initializer or
  field initializer.
- **Not supported.** A method reference cannot be marked `async`: a reference to an
  async method already returns its future. An async method inside an async lambda's
  body (in a local or anonymous class) is an ordinary async method of that class, with a state machine of its
  own (section 11).

## 4b. Consuming asynchronous streams

```java
public async CompletableFuture<Integer> sumUntil(Flow.Publisher<Integer> numbers, int limit) {
    int total = 0;
    for (await Integer n : numbers) {
        total += n;
        if (total >= limit) {
            break;
        }
    }
    return total;
}
```

[`Streams.jasync`](../examples/features/Streams.jasync)

The stream type is `java.util.concurrent.Flow.Publisher` (Java 9), so no runtime library is needed.

- **Where.** `for (await T x : source)` is an enhanced `for` whose first word is `await`, in the body of an async
  method or async lambda. Outside one, `await` is an identifier and the form is a syntax error (JA0001). Like an
  `await`, it is not allowed inside an ordinary lambda (JA1009) or a `synchronized` block (JA1010).
- **Typing.** `source` must have a type that is a subtype of `Flow.Publisher<? extends T'>`; otherwise the error is
  JA1016. The element type `T'` must be assignable to the variable, as for any enhanced `for` (JA0002), so
  `for (await long x : publisherOfInteger)` unboxes and widens. `source` is evaluated once, and may contain
  `await`.
- **Semantics** (Reactive Streams, as the JDK's `Flow` documents it):

| When | What happens |
|---|---|
| The loop starts | It subscribes with a subscriber of its own, waits for `onSubscribe`, then requests one item. |
| `onNext(item)` | The body runs with `x = item`. When the body ends normally, or by `continue`, the loop requests one more item. |
| `onComplete` | The loop ends normally. |
| `onError(t)` | `t` is thrown at the loop, unwrapped like the exception of an `await` (a `CompletionException` with a cause is replaced by the cause). |
| The loop is left early (`break`, `return`, a labeled jump, an exception from the body or from the stream machinery) | `cancel()` is called on the subscription once, before the jump goes on, so before a `finally` outside the loop runs. A stream that has ended (`onComplete` or `onError`) is not cancelled. |

- **Backpressure.** The body may contain `await`. No item is requested until the body has finished, so the loop
  never holds two items.
- **Threads.** A signal from another thread continues the method on that thread, as the completion of an awaited
  stage does. A signal that arrives while the loop is still inside `subscribe` or `request` (a synchronous
  publisher) is handled inline, and the generated code iterates: 100,000 synchronous items run in constant stack.
- **Misbehaving publishers.** Signals after `onComplete` or `onError`, or after the loop cancelled, are ignored.
  An `onNext` that was not requested (a second item for one request) cancels the subscription and makes the
  loop throw `IllegalStateException` at its next request; `onNext(null)` cancels and throws
  `NullPointerException`; a second `onSubscribe` is cancelled.
- **With `async(cancellable)`** (section 7), the state that resumes after a signal throws `CancellationException`
  when the method's future was cancelled, and leaving the loop that way cancels the subscription.

## 4c. Producing asynchronous streams

```java
public async Flow.Publisher<String> values(Iterable<String> keys) {
    try {
        for (String key : keys) {
            yield return await fetch.apply(key);
        }
    } finally {
        log.append("closed\n");
    }
}
```

[`StreamProducers.jasync`](../examples/features/StreamProducers.jasync)

An async method whose return type is `Flow.Publisher<T>` produces an asynchronous stream. The type is written
`Flow.Publisher<T>` or `java.util.concurrent.Flow.Publisher<T>`; the simple name `Publisher<T>` is accepted
when the file imports `java.util.concurrent.Flow.Publisher` or `java.util.concurrent.Flow.*`. `T` is not a
wildcard (JA1004). No runtime library is needed.

- **Syntax.** `yield return e;` emits an item, `return;` ends the stream, and so does the end of the body. `await`
  is allowed, also in `e`. `return e;` is an error (JA1007), and so is `async(cancellable)` (JA1018: the
  subscription's `cancel()` is the way to stop a stream). `yield return` anywhere else, including a lambda or
  a class inside a stream method, is JA1017. The rules of section 3 apply (no `throws`, not `synchronized`,
  no `$` names). `return` cannot start an expression, so `yield return` is never the `yield` of a switch
  expression: `yield 1;` stays that, and a `yield return` inside a rule block of a switch expression is the stream
  statement. The block still has to provide a value or throw, as `javac` requires (JA0002 otherwise: "switch rule
  completes without providing a value"). A `yield return` inside a `synchronized` block is JA1010.
- **Typing.** `e` must be assignable to `T` (JA0002 otherwise). The desugared view of `yield return e;` is
  `javaasync$.Await.<T>emit(e);`.
- **Cold.** Calling the method creates the publisher and runs nothing. Each `subscribe` runs the body, from
  its start, with the parameters as they were passed, for that subscriber only. Subscribing the same
  subscriber object twice gives two runs (rule 2.12 binds the subscriber, not the publisher). `subscribe(null)`
  throws `NullPointerException`.
- **Semantics** (Reactive Streams, as the JDK's `Flow` documents it):

| When | What happens |
|---|---|
| `subscribe(s)` | `s.onSubscribe(subscription)` is called, on the calling thread. The body does not start yet. |
| The first `request(n)` with `n > 0` | The body starts, on the thread that called `request`. |
| The body reaches `yield return e` | If the demand is above zero, `onNext(e)` is called and the demand goes down by one (it stays at `Long.MAX_VALUE`, which is unbounded). Otherwise the body waits there, with the item, until a `request` arrives; that `request` sends the item and continues the body on its thread. |
| After an item | The body continues at once, up to its next `yield return`: code between two of them may run before the subscriber asks for the next item. |
| `yield return null` | `NullPointerException` in the body (rule 2.13), which ends the stream with `onError`. |
| The body ends normally | `onComplete`. |
| The body ends with an exception | `onError(t)`, with the exception as it was thrown (a failed `await` throws the cause of the `CompletionException`, as everywhere). |
| `request(n)` with `n <= 0` | `onError(IllegalArgumentException)` (rule 3.9), and the body stops as for a cancel. If the body has not started, the error is signalled by that `request`; otherwise the body stops at its next `yield return` or `await` and the error is signalled when it has ended. |
| `cancel()` | The body stops at its next `yield return`, or at once, on the thread that cancelled, if it waits at one. Cancelling while the body awaits stops it when that `await` resumes. It stops like a `return;` at that point: `finally` blocks and `close()` calls run, no `catch` clause of the body can see or absorb the stop, and no signal is sent after the cancel. Cancelling before the first `request` runs nothing. |
| `request` after `cancel`, or after the end | Ignored. |

- **Signals are serial** (rule 1.3). `request` and `cancel` may be called from any thread, and from inside `onNext`
  (re-entrantly). Demand is added with overflow capped at `Long.MAX_VALUE`. Whichever of the body and
  the requester arrives second continues the body, as for the gate of an `await`; they never run it together.
- **Stack depth.** A subscriber that requests one item inside `onNext`, or one that requests everything, does not make
  the stack grow: 100,000 items run in constant stack.
- **A subscriber that throws** from `onNext` is considered to have cancelled (rule 2.13): the body stops at
  its `yield return` as for a cancel (the body never sees the exception, whichever thread delivered the item),
  `finally` blocks run, and nothing more is signalled, the exception included.
- **With `for (await ...)`** (section 4b) the stream composes with other streams: leaving the loop cancels the
  producer, which runs its `finally` blocks.
- **Lambdas.** An async lambda whose target returns a `Flow.Publisher<T>` is a stream too (section 4d).

## 4d. Async lambdas that produce streams

```java
Function<Flow.Publisher<Order>, Flow.Publisher<Invoice>> overdue = async orders -> {
    for (await Order o : orders) {
        if (o.isOverdue()) {
            yield return await invoiceFor(o);
        }
    }
};
```

[`StreamLambdas.jasync`](../examples/features/StreamLambdas.jasync)

An async lambda whose target interface returns `Flow.Publisher<T>`, with a non-wildcard `T`, is a stream lambda.
Each call of the lambda returns a new publisher, and each subscriber of it runs the body, from the start, as for a
stream method (section 4c): the stream is cold, demand is respected, signals are never concurrent, and a cancel stops
the body at its `yield return`, running `finally` blocks.

- **How the kind is decided.** `javac` decides it, from the target type of the lambda, as it does for a lambda that
  returns a `CompletableFuture`; the text of the body does not decide it. A lambda with a `yield return` needs a
  `Flow.Publisher<T>` target (JA1013 otherwise: for example `Supplier<CompletableFuture<T>>`, `Supplier<String>`,
  `Runnable`, or a `Flow.Publisher<?>`). A lambda with a `Flow.Publisher<T>` target and no `yield return` is a valid
  empty stream: it completes at the first request.
- **Overloads and generic calls.** A lambda with no value and no `yield return` is attributed as a
  `CompletableFuture<Void>` first, as before streams: in `run(Supplier<T>)` it infers `T = CompletableFuture<Void>`, and
  with `m(Supplier<CompletableFuture<Void>>)` and `m(Gen)` (`Gen` returns a `Flow.Publisher`) it calls the first. Only
  if that has errors is it attributed as an empty stream. A lambda with `yield return` passed to such an overloaded
  pair is ambiguous for `javac` (JA0002): name the target type with a cast or a variable.
- **A block body.** The body of a stream lambda is a block. An expression body (`async () -> e`) whose target
  returns a `Flow.Publisher` is JA1019: a stream cannot return a value, and an expression body would mean one.
- **Inside the body.** The rules of section 4c apply: `yield return e;` emits an item (`e` must be assignable to `T`,
  JA0002 otherwise), `return;` ends the stream, `return e;` is JA1007. `await`, `for (await ...)` and the other
  statements work as in an async lambda. `yield return` in an ordinary lambda or a class inside the body is JA1017,
  and `async(cancellable)` is JA1018, as on a stream method (the subscription's `cancel()` is the way to stop a stream).
- **The item type `T`** is the one of the target type, as `javac` attributed it, not a type that `javac` would
  infer from the items. Where the target is a generic method's parameter (`<R> make(Supplier<Flow.Publisher<R>>)`), `R` comes
  from the call, as for any lambda; with nothing else to infer it from, it is `Object`.
- **Parameters.** The parameters of a stream lambda are read as effectively final inside the body: assigning to one
  (`async n -> { while (n > 0) { yield return n--; } }`) is rejected by `javac` (JA0002, "local variables referenced from
  a lambda expression must be final or effectively final"). Copy it to a local variable first.
- **Captures and nesting.** A stream lambda inside an async method, a stream method or another async lambda has a
  frame of its own, and reads the variables it captures by the rules of section 11. A stream lambda needs no enclosing
  async body.


## 5. Execution

An async lambda follows the rules of this section and sections 6 and 7 as an async method does.

- Calling an async method runs its body synchronously on the caller's thread
  until the first `await` of a stage that is not yet complete. The method then
  returns its `CompletableFuture`.
- `await` never blocks: the generated code never calls `join()` or `get()` to
  implement it.
- If the awaited stage is already complete, execution continues immediately on
  the same thread.
- Otherwise the rest of the method runs on the thread that completes the stage, as
  a non-`Async` completion callback. JavaAsync switches executors only where `on`
  is written. Awaiting a stage that completes on an executor does not guarantee
  that the method continues there: the stage may already be complete when it is
  awaited ([interop guide](interop.md#threads-where-code-after-await-runs)).
- `await e on x` always resumes as a task submitted to `x` (`x.execute(step)`), also
  when the stage is already complete, so the method always suspends at that
  point and each such await costs one task. Special cases:
  - `x` is `null`: the `await` throws `NullPointerException` before it registers
    anything, so `catch` and `finally` see it;
  - `x.execute` throws, for example `RejectedExecutionException`: the method
    resumes on the thread that completed the stage and the `await` throws that
    exception, so `catch` and `finally` behave normally and the method's future
    still completes;
  - the stage fails: the original exception is unwrapped as for a plain `await`,
    and is thrown on the executor's thread.
- Loops whose awaits complete immediately must run in constant stack depth: the
  state machine iterates rather than recursing on completed stages.
  This holds for `await ... on x` when `x` queues the task (a thread pool) and when
  `x.execute` throws. An executor that runs the task on the calling thread
  (`Runnable::run`, caller-runs policies) runs the continuation inside the
  completing callback, so a loop of such awaits grows the stack with each
  iteration and can overflow.
- The returned future completes exactly once.

## 6. Exceptions

- Any exception from the body, thrown before or after an `await`, completes the
  returned future exceptionally. It is never thrown to the caller of the async
  method.
- When the awaited stage completes exceptionally, `await` throws the original
  exception. A `CompletionException` wrapper with a non-null cause is removed, so
  `catch (IOException e)` works as it would around a synchronous call. A cancelled
  stage throws `CancellationException`; if nothing catches it, the async method's
  future completes with it, so `isCancelled()` is true on that future as well.
- Checked exceptions: the body is checked as if the method declared
  `throws Throwable`, and `await` counts as able to throw any exception. Code in
  the body may call methods that throw checked exceptions, and may catch any
  exception type around an `await`, without wrapping.
- `try`/`catch`/`finally` and try-with-resources keep their Java meaning across
  `await`. `finally` blocks and `close()` calls run once, on whichever thread is
  executing at that point; a `return`, `break` or `continue` that leaves a
  `finally` runs it first, and an exception from `close()` is suppressed by the
  primary exception (JLS 14.20.3).

## 7. Cancellation

Cancelling the returned future (`cancel(true)` or `cancel(false)`) completes it
with a `CancellationException`, as for any `CompletableFuture`.

**A plain `async` method is not stopped.** It runs to completion and its result is
discarded. To stop work, pass a cancellation signal that the body checks or awaits.
The [interop guide](interop.md#cancellation) shows the pattern.

**`async(cancellable)` is the opt-in that stops the body:**

```java
public async(cancellable) CompletableFuture<Report> build(List<Part> parts) { ... }
```

- An `await` that resumes, or would continue at once, after the method's own future
  was cancelled throws `CancellationException` at that `await` instead of producing the
  value. The check comes before the failure of the awaited stage is looked at. It
  applies to `await ... on x` too.
- The exception is an ordinary exception for the body: `catch` and `finally` run as for
  any other, and a `catch (RuntimeException e)` sees it. If the body catches it and
  completes normally, the value is discarded, because the future is already cancelled.
  This is why the behavior is opt-in.
- After a cancellation, every later `await` throws `CancellationException`, including one
  in a `catch` or `finally`. Cleanup in a `finally` must not depend on an `await`.
- The awaited stage is **not** cancelled: other code may share it.
- Code between awaits is never interrupted, and `Thread.interrupt` is not used. The
  method's own future reaches the caller only at the first suspension, so a cancellation
  takes effect at the first await that follows it.
- A cancellation after the future completed has no effect, as for any `CompletableFuture`.
- **On a lambda.** `async(cancellable) x -> ...` (section 4a) has the same behavior, applied to the future that this
  call of the lambda returned: each call has its own future, so cancelling one does not affect another, and a
  cancellable lambda in a cancellable method has its own future, separate from the method's. A plain async lambda is
  not changed, also inside a cancellable method. `async (cancellable) -> ...` is a lambda with a parameter named
  `cancellable`, and not cancellable.
- A stream, a method or a lambda that returns a `Flow.Publisher`, does not take the option: the subscription's
  `cancel()` stops it (JA1018, for a method and for a lambda).
- Generated code: the state that resumes after an await first tests
  `$result.isCancelled()`. A plain `async` method has no such test, so its generated code
  is unchanged.

## 8. Java versions

- The transpiler runs on Java 25 or later.
- Input syntax: Java 17, per the grammar baseline.
- Generated code uses only `CompletableFuture`/`CompletionStage` APIs available
  since Java 8, plus whatever the input itself uses. It needs no JavaAsync
  runtime library.

## 9. Not in this version

Other return types than `CompletableFuture<T>`, `CompletionStage<T>` and `Flow.Publisher<T>`, and a virtual-thread
backend. Consuming a stream is `for (await T x : source)` (section 4b), producing one is `yield return` in a method
(section 4c) or a lambda (section 4d).
Continuations that switch executors are written with `await e on x`
(section 5).

## 10. Implementation note: type attribution

The compiler resolves types through `javac` rather than reimplementing Java's type
system. It builds a *desugared view* of all input files in which:

- `async` is removed;
- each `await e` becomes a call to a generic helper
  `static <T> T await(CompletionStage<? extends T> s) throws Throwable`, and each
  `await e on x` a call to its overload with an `Executor` parameter, so that
  `javac` checks both operands;
- each `return e;` becomes `return result(e);` with a helper
  `static <T> CompletableFuture<T> result(T value)`, and in a `Void` method
  `return;` becomes `return null;`;
- the body is wrapped in `try { ... } catch (Throwable t)`, which allows any
  exception (section 6) without changing the method signature, so async methods
  may override methods that declare no `throws` clause.
- in an async lambda the body is wrapped in the same way, and `return e;` becomes
  `return result(e);`. Whether the result is `Void` is not known before `javac`
  has inferred the lambda's target, so `return;` becomes `return done();`, with a
  helper `static CompletableFuture<Void> done()`, and a body that returns no value
  ends with `return done();`: `javac` rejects it where `T` is not `Void`. A body whose last
  statement is a `throw`, or an endless loop (`while (true)`, `for (;;)`) with no `break` in
  it, gets no such return, as in a method that does not return a value. An
  expression body `e` becomes `{ try { return result(e); } catch (Throwable t) ... }`.
  Whether a lambda is a stream lambda is decided by its target, which `javac` attributes (section 4d). A lambda with a
  `yield return` becomes `{ return stream(sink -> { try BODY catch ... }); }`, with helpers
  `static <T> Flow.Publisher<T> stream(Body<T>)` and `Sink<T>` whose `emit(T)` stands for `yield return`: `javac`
  infers the item type from the lambda's target, and checks each item against it. This is why the parameters of such a
  lambda are effectively final in the body. The helpers `done()` and `probe()` return a type that is both a
  `CompletableFuture` and a `Flow.Publisher`, so that a lambda without `yield return` is accepted for either target
  (an empty stream); a `return e;` or an expression body with a `Flow.Publisher` target is then reported as JA1007 or JA1019.
  When `javac` rejects a lambda, the sources are attributed again with each async
  lambda body replaced by `return probe();` (`static <T> CompletableFuture<T> probe()`),
  one nesting level at a time, so that the target of a lambda inside another one is checked
  with the enclosing body intact; an error left inside a lambda, but not in its parameter
  list, is about its target type and is reported as JA1013
  instead of the errors that follow from it in the body. A target that `javac` accepts but
  that does not return `CompletableFuture<T>` or `CompletionStage<T>` (`Supplier<Object>`) is reported as JA1013 by
  the editor analysis too. The result type `T` is taken
  from the target type that `javac` attributed to the lambda.

It then attributes this view with the JDK compiler API (`javax.tools` and
`com.sun.source.util.JavacTask`). This yields each awaited expression's type `T`,
checks that operands are `CompletionStage`s, and reuses `javac`'s overload
resolution, generic inference and flow analysis (for example, a missing `return`).
Diagnostics are mapped back to the `.jasync` source positions. The helper exists
only in this in-memory view, never in the generated output. All inputs are
attributed together, with the class path given to the compiler (`-cp`).

## 11. Current implementation: state machines

Each async method, and each async lambda, becomes a state machine inside the method
or lambda itself (an async lambda: inside its body, which becomes a block). A local class
`$Frame` holds the state number, the parameters, the locals of the transformed code
and temporaries; a step lambda runs
`$machine: for (;;) try { switch (state) ... } catch (Throwable)` from the current
state. Lambdas keep the enclosing `this`, so the user's code is copied unchanged
apart from variable names, which are rewritten by `javac`'s symbol resolution, not
by name.

- **Statements.** A statement that contains no `await` is copied. One that does is
  lowered into states: `if`, `while`, `do`, `for`, enhanced `for` (arrays and
  `Iterable`s), `for (await ...)` over a `Flow.Publisher`, labeled statements, `break`/`continue`, `switch` statements (colon
  and arrow forms, with fallthrough, pattern and `null` labels), `assert`, blocks,
  `try`/`catch`/`finally` and try-with-resources. A `return`, `break` or `continue` inside copied code that
  leaves it becomes a jump.
- **Switch.** A `switch` with `await` is lowered into states. If its labels are constants, a Java
  `switch` picks the state: for a switch expression it is itself a switch expression, so
  that `javac` adds what an exhaustive switch without `default` throws. A switch with
  pattern or `null` labels or guards copies the selector to a frame field and tests the
  labels in order (`instanceof` for patterns, `&&` for guards, which may contain
  `await`). Without `case null`, a `null` selector throws `NullPointerException`; a switch
  that matches nothing throws `MatchException`. A switch expression keeps its value in a
  temporary typed by `javac`; `yield` stores into it, leaving through the `finally`
  blocks it crosses. `await` may be in the selector, the guards, the rule bodies and the
  `yield` values.
- **`for (await T x : source)`.** The loop is a lowered try-finally. A local class `$Stream<T>`, declared in front of
  the frame once per async body that has such a loop, is the subscriber: it holds the subscription, the pending item
  or the end signal, and the two flags that decide who resumes the machine (the signal or the state that waits,
  whichever comes second, as the gate of an `await`). A new `$Stream` is made each time the loop is entered, so
  late signals of an earlier run cannot reach a later one. The states are: subscribe, request (the target of
  `continue`), and resume (take the item or end the loop, then the body). The finally block calls `close()`, which
  cancels the subscription unless the stream ended; `break`, `return` and labeled jumps go through it like through
  any lowered finally. The desugared view that `javac` attributes is `for (T x : javaasync$.Await.each(source))`.
- **`async Flow.Publisher<T>`.** The generated method returns a lambda `$subscriber -> { ... }`, so that `this` keeps
  its meaning. Its body is the machine of a `Void` body, made for each subscriber: a local class `$Emitter<T>`
  (the subscription, declared in front of the frame) holds the subscriber, the demand (an `AtomicLong`), the item
  that waits and two flags, `started` and `parked`. `yield return e` stores `e` in the field `$item` and sets the
  state that follows, then calls `$out.emit($frame.$item)`: true means the body goes on (the item was sent, or the
  subscription was stopped), false means it waits, and `request`, `cancel` or an invalid request continues it.
  The state that follows clears `$item` and tests `$out.stopped()`, which throws `CancellationException`. The
  result future of the body is completed as always; `whenComplete` passes its outcome to `$out.end`, which signals
  `onComplete` or `onError`, unless the subscription was cancelled. `emit` and the requests use the
  `parked` flag to decide who continues the body, like the gate of an `await`, and a continuing
  request that finds the demand used already waits again, so that no item is lost or sent twice. The
  desugared view that `javac` attributes is `javaasync$.Await.<T>emit(e);`, and a `Void`-style body.
- **Assert.** `assert c : m;` with `await` reads the assertion status of the class once
  (`assert flag = true;`), then evaluates `c`, and `m` only if `c` is false.
- **Expressions (evaluation order).** `await` may appear in any operand. Operands
  evaluated before an `await` are saved in temporaries typed by `javac`, unless
  evaluating them later cannot be observed (literals, `this`, type names, lambdas,
  locals that are never reassigned). The variable of an assignment is located
  before its right operand is evaluated, and a compound assignment reads its old
  value first (JLS 15.26). `&&`, `||` and `?:` with an `await` in a conditionally
  evaluated operand become control flow.
- **Await.** The operand is evaluated, then a `whenComplete` callback is
  registered. An `AtomicBoolean` decides whether the registering thread continues
  (the stage was already complete: the loop runs the next state, in constant stack
  depth) or the callback resumes, so exactly one of them continues.
  `await e on x` evaluates the operand and the executor, checks the executor for
  `null`, and registers a callback that calls `x.execute(step)`. There is no
  `AtomicBoolean`: the method always returns at that point. If `execute` throws,
  the callback stores the exception as the failure of the await and runs the
  step itself.
- **Exceptions.** Every state belongs to a region. The catch clause of the step
  sends an exception to its region's handler: a state that tests the `catch`
  clauses in order, or the entry of a `finally` with a pending completion (normal,
  exception, or jump to a target). Without a handler, the result completes
  exceptionally.
- **Captures.** A lambda or anonymous class that uses a frame variable reads a copy
  made where it is created, because one field serves all iterations of a loop.
- **Async lambdas.** The body of an async lambda is lowered like a method body, with
  the parameters, locals and temporaries in a `$Frame` of its own. A lambda inside an
  async body is generated as part of it, where it appears, and reads the variables of
  the body around it through the copies described under captures; its generated names
  get a suffix (`$frame$1`, `$step$1`) so that they do not collide with those of
  the body around it. The generated lines keep the `.jasync` line of the code they
  come from, for stack traces and breakpoints.
- **Pattern variables** of `x instanceof T v`, of record patterns (`x instanceof P(String s, int n)`, `var` components too,
  nested ones too) and of the patterns of a lowered `switch` become frame fields like other
  locals. A pattern variable of a `switch` that contains no `await` stays a local of that statement, where all of
  its uses are.
- **Local classes.** A local class, record, enum or interface declared in a block that is lowered
  cannot stay there, because the states are separate blocks. Its declaration is moved before the frame, in the
  order of the source and after the constants, where the frame's fields and every state can use it. The frame holds
  a variable of that type as it does any other. Because it is declared there, it can use what is in scope there:
  fields and methods of the class, constants (`K$k`), the parameters of the method or lambda, and, in an async lambda,
  the variables of the body around it (read through the copies of that body). A local class declared in a block
  without `await` stays where it is.
  - **Variables that the frame keeps.** A local class may use them too. Such a class gets a blank `final` field
    for each variable, with the name `x$fN`, and an instance initializer, placed first in the class body, that fills
    it from the frame when an instance is created. The frame does not exist where the class is declared, so the
    initializer reads the variable through an `AtomicReference<Supplier<T>>` (`x$gN`) declared before the class,
    which is set to read the frame field as soon as the frame is created. Java too copies the value at the
    creation of the instance, so instances created in different iterations of a loop keep the values of their own
    iteration. The initializer runs once per instance, for every constructor, also those that begin with
    `this(...)`. Reflection sees extra fields `x$fN`, as it sees the `val$x` fields that javac adds.
  - **Reported (JA9004), because the copy would not be exact.** (a) The class extends a class: javac copies the
    variables before the constructor of the superclass runs, so a method that the class overrides and the superclass
    constructor calls sees them; the initializer runs after it. (b) A variable is used in the arguments of
    `this(...)` or `super(...)`, which run before the initializer. (c) The name of the class (or of a class that
    extends it, also with type arguments) appears inside a lambda or a class body of the async body, or in a
    constructor reference `Name::new`: javac copies there the value that the
    lambda or class captured, and the initializer would read the frame, which may hold the value of a later
    iteration.
  - **Names.** A local class whose simple name is also that of another local class of the body, or of another
    type that the body uses (a member class, an import), is renamed to `Name$N` (`N` numbers the local classes of
    the file). Every place that names it is rewritten using `javac`'s resolution of the name, never by text, so
    the other types keep their meaning. The binary name and `getSimpleName()` of a renamed class differ from what
    `javac` would give it (and `javac` chooses another binary name, `Outer$1Name`, for a moved class anyway), so
    the output of code that prints them differs. A local record that would have to be renamed is rejected
    (JA9004): its generated `toString()` contains the simple name.
- **Async methods of local and anonymous classes.** An async method in a class body inside an async body (method,
  lambda or another such method) is generated like an async lambda: as a body of its own, where it appears, with a
  `$Frame` of its own and suffixed names, reading the variables of the body around the class through the
  copies of that body. An async method of a class declared in an ordinary method needs nothing of this.
- **Types that cannot be written.** A variable, temporary or await result whose type cannot be written in the
  method (an anonymous class, a local class that the frame cannot name, a class that is not
  accessible there, an intersection type) is kept in a field of the nearest type that can: the nearest
  supertype that can be written, or the first bound of an intersection type; type arguments that cannot
  be written become wildcards bounded in the same way. An intersection type is cast back where
  the value is read (`((A & B) $frame.x)`), which makes the generated method suppress the unchecked-cast warning
  that javac gives for a parameterized bound. The value keeps its own class; only the static type seen by the code
  that reads it is the nearest one. A member that only the unwritable type has, and that is not a
  member of the type it is kept as, cannot be reached: the use is JA9005. A value kept as a weaker type (with no
  intersection cast) is used only where that changes nothing: as a statement, in an assignment or initializer that
  the weaker type fits, in a cast, `instanceof`, comparison with `null` or string concatenation, as the receiver of
  a member whose result has the same type, or as the argument of a call that has no overload, generic or variable
  arity method that the weaker type would choose differently. Any other use (an argument of an overloaded or
  generic method, `id(o).f`, `x.get(0).compareTo(y)` on an inferred element) is JA9005.
- **Captures after an assignment.** A lambda or anonymous class gets its copy of a frame variable where it is
  created. A variable that a lambda captures is effectively final, so when the same statement assigns it before the
  lambda (`(x = f()) == null ? null : () -> x`, `call(x = f(), () -> x)`, `new Base(x = f()) { ... x ... }`), the
  assignment is that of its value, and it takes the copy itself: `x = e` becomes `(x$c = $frame.x = e)`, with
  `final T x$c;` declared before the statement, and the lambda reads `x$c`. Nothing around the lambda changes, so
  its target type and the overload that `javac` selects are those of the source, whether it is the operand of a
  cast, an argument of an overloaded call, inside a loop of the statement, or in an anonymous class that is a
  statement expression or whose creation arguments assign the variable. Each assignment of the variable in the
  statement gets the copy, as each would in the source, so `javac` checks the definite assignment of `x$c` as it
  checks that of `x`. Where a copy is made by an inner statement of the same text (a block of a switch expression, a
  rule), that statement declares it. No case is reported any more (JA9007 is kept as a code but not used).

Restrictions that remain, each reported rather than miscompiled:

| Restriction | Code |
|---|---|
| A local class that uses a variable that the frame keeps, and extends a class, uses it in the arguments of `this(...)` or `super(...)`, or is named inside a lambda or a class body of the async body (reasons in "Local classes" above) | JA9004 |
| A member that only the anonymous type of a variable or value has (`var o = new Object() { int n; }` and then `o.n`) | JA9005 |
| A value of an intersection type or of a class that is not accessible, kept as a weaker type, used where that could change an overload or an inferred type (an argument of an overloaded or generic method, `id(o).f`, `x.get(0).compareTo(y)` on an inferred element) | JA9005 |
| A type with no writable approximation, which cannot be kept (none is known: every class has `Object` as a supertype) | JA9005 |

Why the JA9005 cases cannot be made exact. The frame is a class, so it can hold only a type that can be written.
An anonymous class cannot be named: converting it to a local class would change `isAnonymousClass()`,
`getSimpleName()` and `getEnclosingMethod()`, and the other ways to reach its members (a lambda created where it is
created, which reads them from the original variable) cannot give the code that reads the variable its static type
back, which is what selects members, overloads and inferred types. A cast restores the type only when the type can be
written, and an intersection used as a type argument (`List<A & B>`) cannot be. So these uses stay reported; the
message names the variable and the use.

JA9006 is no longer reported for the supported patterns; the code is kept for a pattern variable of a
`switch` that would be used where it is not in scope after the transformation, which no source reaches.

A local constant variable (`final int K = 1;`) stays a constant: it is declared
before the frame under a name of its own (`K$k`), and can be used as a `case`
label or in a narrowing assignment (`byte b = K;`). Jumps out of copied code that
must first run that code's `finally` blocks, resource closes or monitor exits wait
for them, as in Java.

## Diagnostic codes

| Code | Meaning |
|---|---|
| JA0001 | Syntax error |
| JA0002 | Java error reported by `javac` during type attribution |
| JA0003 | Internal error of JavaAsync while handling the input (a bug; reported by the IDE API only) |
| JA1001–JA1019 | Async/await rules, sections 3–4d (JA1019: an async lambda with an expression body whose target returns a `Flow.Publisher`; JA1018: `async(cancellable)` on a method that returns a `Flow.Publisher`; JA1017: `yield return` outside the body of a method that returns a `Flow.Publisher`; JA1016: the source of `for (await ...)` is not a `Flow.Publisher`; JA1012: `on` that does not follow the operand of an `await`; JA1013: the target type of an async lambda does not return `CompletableFuture<T>`, `CompletionStage<T>` or `Flow.Publisher<T>` (`Flow.Publisher<T>` only, for a lambda with a `yield return`); JA1014: a word other than `cancellable` in `async(...)`; JA1015 is retired: `async(cancellable)` is accepted on a lambda; JA1018 is also `async(cancellable)` on a lambda whose target returns a `Flow.Publisher`) |
| JA9004–JA9007 | Restrictions of the current implementation, section 11 (JA9001, JA9002 and JA9003 are retired; JA9006 and JA9007 are not reported for any supported source) |
