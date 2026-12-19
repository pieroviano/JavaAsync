# Working with Java's asynchronous APIs

JavaAsync adds no types of its own. An async method returns a `CompletableFuture`,
or is declared to return a `CompletionStage` (the generated method returns the same
`CompletableFuture`), and `await` accepts any `CompletionStage`. Declare
`async CompletionStage<T>` for an API that should not promise more than a stage to its
callers; other future types, such as subclasses of `CompletableFuture`, are rejected (JA1004). The JDK's combinators therefore work
unchanged. Each section below has a runnable example in
[`examples/interop`](../examples/interop); the tests in `ExamplesTest` run them all.

## Composition: `allOf` and `anyOf`

[`Composition.jasync`](../examples/interop/Composition.jasync)

- An operation starts when you call the method that returns its future, not when
  you await it. To run operations concurrently, start them all first, then await
  them.
- `await CompletableFuture.allOf(a, b)` waits for both. After that, `await a`
  continues immediately because `a` is already complete. There is no need for
  `join()`.
- `await CompletableFuture.anyOf(...)` returns the first result as an `Object`.
  If the first of them to complete fails, it throws that failure.

## Delays and timeouts

[`Timing.jasync`](../examples/interop/Timing.jasync) uses only JDK APIs from Java 9
or later.

| Need | Code |
|---|---|
| Non-blocking sleep | `await CompletableFuture.runAsync(() -> { }, CompletableFuture.delayedExecutor(ms, MILLISECONDS))` |
| Fail after a time limit | `await op.copy().orTimeout(ms, MILLISECONDS)`, which throws `TimeoutException` |
| Fall back to a default after a time limit | `await op.copy().completeOnTimeout(value, ms, MILLISECONDS)` |

`orTimeout` and `completeOnTimeout` complete the future they are called on.
Calling them on `copy()` leaves the caller's future alone. In neither case is the
timed-out operation stopped: it keeps running, and its result is ignored.

Code after awaiting `delayedExecutor` runs on that executor's base executor. By
default that is `ForkJoinPool.commonPool()`.

## Threads: where code after `await` runs

[`Threads.jasync`](../examples/interop/Threads.jasync)

JavaAsync chooses an executor only where you write `on` (see below):

1. The method body runs on the caller's thread until the first `await` of a stage
   that is not yet complete. The method then returns its future.
2. If the awaited stage is already complete, the method continues at once on the
   same thread.
3. Otherwise the method continues on the thread that completes the stage, inside
   that stage's completion callback.
4. Completing the method's own future runs that future's dependent actions
   synchronously, the same as `CompletableFuture.complete`.

**Awaiting a stage that completes on an executor does not move the method to that
executor.** For example, `await CompletableFuture.runAsync(() -> { }, executor)`
looks as if it should continue on `executor`. If the task finishes before the
await registers its callback, the stage is already complete, and rule 2 applies:
the method continues on the current thread. The outcome depends on timing.

To continue on a particular executor, name it with `on`:

```java
Model model = await loadModel() on uiExecutor;
render(model); // runs as a task on uiExecutor, even if loadModel() was already complete
```

`await e on x` evaluates `e`, then `x`, and always resumes the method as a task
submitted to `x`. The method suspends at that point even when the stage is
already complete, so the guarantee does not depend on timing. Each such await
costs one task. Awaits without `on` after it continue on whichever thread runs
the method then, which is the executor's thread when the awaited stage is
complete. Failures:

- A `null` executor makes the `await` throw `NullPointerException`.
- If `x.execute` throws (for example `RejectedExecutionException`), the method
  resumes on the thread that completed the stage and the `await` throws that
  exception, so `catch` and `finally` run and the future completes.
- If the stage fails, the original exception is rethrown, as for a plain `await`.

An executor that runs tasks on the calling thread (`Runnable::run`, a caller-runs
policy) is allowed, but the continuation then runs nested inside the awaited
stage's callback: a loop of many such awaits grows the stack. Use an executor
that queues the task for loops.

A prefix operator before the await takes no `on` clause: write
`-(await f() on x)`, not `-await f() on x` (JA1012).

To run a computation on a particular executor, submit that code to it and await
the result:

```java
String rendered = await CompletableFuture.supplyAsync(() -> render(model), uiExecutor);
```

Long or blocking work between awaits occupies the thread that is running the
method, which may belong to someone else's pool. Move such work onto your own
executor in the same way.

## Async lambdas as callbacks

An async lambda is a function that returns a `CompletableFuture`, so it fits where the JDK or a library
asks for one: `Stream.map`, your own `Function<A, CompletableFuture<B>>` or `Supplier<CompletableFuture<B>>`.

```java
Function<String, CompletableFuture<String>> page = async url -> await parse(await fetch(url)) + "!";
List<CompletableFuture<Integer>> sizes = urls.stream()
        .map(async u -> (await fetch(u)).length())
        .toList();
```

- The lambda body runs on the caller's thread until its first incomplete `await`, then
  continues where the awaited stage completes (as for a method, see above).
- A target that does not return a `CompletableFuture`, a `CompletionStage` or a `Flow.Publisher` (see "Stream lambdas" below), such as `forEach`'s `Consumer`, is
  an error (JA1013): write `forEach(x -> { ... })` and keep the futures, or use a method
  that takes a `Function` returning a future. Nothing waits for the futures of a lambda
  that a library discards.
- A target whose method returns `CompletionStage<U>`, such as the function of `thenCompose`, is
  accepted: `stage.thenCompose(async x -> await f(x) + 1)`. The lambda still creates a `CompletableFuture`.
- `await ... on executor` works inside an async lambda too.

## Streams: `Flow.Publisher`

[`Streams.jasync`](../examples/features/Streams.jasync)

`for (await T x : source)` consumes any `java.util.concurrent.Flow.Publisher`: the JDK's `SubmissionPublisher`, or the
publisher of a library that implements the Reactive Streams interfaces of `Flow` (libraries that use the
`org.reactivestreams` interfaces offer an adapter, for example `JdkFlowAdapter` in Reactor and
`FlowAdapters` in the `reactive-streams` jar).

```java
async CompletableFuture<List<String>> fetchAll(Flow.Publisher<String> keys) {
    List<String> values = new ArrayList<>();
    for (await String key : keys) {
        values.add(await fetch(key));   // the next key is requested after this await
    }
    return values;
}
```

- **Demand.** The loop requests one item and asks for the next only when the body has finished. A slow body, also one
  that awaits, slows the publisher down instead of buffering.
- **Where the body runs.** On the thread that signalled `onNext`, or on the calling thread when the item arrives while
  the loop is still in `subscribe` or `request`. Use `await e on executor` in the body to move.
- **Errors and ending.** `onError` is thrown at the loop and can be caught around it; `onComplete` ends it.
- **Leaving early.** `break`, `return`, a labeled jump or an exception cancels the subscription, once, before the jump
  continues. A `try`/`finally` around the loop sees the subscription already cancelled. A stream that ended is not cancelled.
- **Several loops over one publisher** subscribe once per loop: a `SubmissionPublisher` delivers to every subscriber, a
  cold publisher starts again.
- **`async(cancellable)`.** Cancelling the method's future makes the next resumption throw `CancellationException`,
  which cancels the subscription. A method that is waiting for an item that never comes is not woken by the cancellation.

### Producing a stream

[`StreamProducers.jasync`](../examples/features/StreamProducers.jasync)

An async method that returns `Flow.Publisher<T>` produces a stream, with `yield return`. To the code that uses it,
it is an ordinary `Flow.Publisher<T>`: a `SubmissionPublisher.subscribe`, a library adapter such as
`JdkFlowAdapter.flowPublisherToFlux` or `FlowAdapters.toPublisher`, and `for (await ...)` all work.

```java
async Flow.Publisher<String> values(Iterable<String> keys) {
    try {
        for (String key : keys) {
            yield return await fetch(key);   // fetched when the body reaches this line
        }
    } finally {
        close();                             // also when the subscriber cancels
    }
}
```

- **Cold.** The call runs nothing; each `subscribe` runs the body again, from the start, and gives that subscriber
  its own copy of the parameters. The body starts at the first `request`.
- **Demand.** An item is sent only when the subscriber has requested one; otherwise the body waits at its
  `yield return`. After an item the body runs on to its next `yield return` and waits there, so the next item is
  computed before it is requested (one item ahead, not more).
- **Where the body runs.** On the thread that called `request` or `subscribe` the first time, then on the thread that
  completed the awaited stage, or that made the request the body was waiting for.
- **Cancelling.** `cancel()` stops the body at its next `yield return`, or when the `await` it is in resumes. It does
  so like a `return;` there: `finally` blocks and `close()` calls run, no `catch` clause can absorb it, and the subscriber
  receives nothing afterwards. A body that waits at a `yield return` is stopped at once, on the cancelling thread.
- **Errors.** An exception of the body, also a failed `await`, ends the stream with `onError`. `request(0)`
  or a negative request ends it with `onError(IllegalArgumentException)`, as the Reactive Streams rules require.
- **A subscriber that throws** from `onNext` is treated as having cancelled: the body stops, and nothing is signalled.
- **Not supported:** `return e;` (use `yield return e;`) and `async(cancellable)` (the subscription already has `cancel`).

### Stream lambdas

[`StreamLambdas.jasync`](../examples/features/StreamLambdas.jasync)

An async lambda whose target interface returns `Flow.Publisher<T>` is a stream, with the same behavior as the
method above: cold, one run of the body for each subscriber, demand respected, a cancel stops it at its
`yield return`. It fits where a library asks for a function that returns a publisher:

```java
Function<Flow.Publisher<Order>, Flow.Publisher<Invoice>> overdue = async orders -> {
    for (await Order o : orders) {
        if (o.isOverdue()) {
            yield return await invoiceFor(o);
        }
    }
};
```

- `javac` decides from the target type that the lambda is a stream. A target such as `Supplier<CompletableFuture<T>>`
  with a `yield return` in the body is an error (JA1013), as is a `Flow.Publisher<?>`.
- The body is a block: an expression body (`async () -> e`) is JA1019, `return e;` is JA1007. A lambda with no
  `yield return` is an empty stream.
- Every call of the lambda returns a new publisher. The generated code is a lambda that returns the same kind of
  subscriber lambda as a stream method does; it needs no library.
- The parameters of the lambda cannot be assigned inside the body (`javac`: "effectively final"). Copy one to a
  local variable.
- `async(cancellable)` is JA1018 on a lambda that produces a stream.

## Callbacks written as classes

Where a callback is an interface that an anonymous or local class implements, the method may be `async`
when it returns a `CompletableFuture` or `CompletionStage`, in an ordinary method as well as inside the body of
another async method. `this` is the instance of the class, and `Outer.this` the enclosing instance:

```java
Function<String, CompletableFuture<String>> page = new Function<>() {
    @Override
    public async CompletableFuture<String> apply(String url) {
        return await parse(await fetch(url));
    }
};
```

The class captures the variables of the body around it as Java requires (they are effectively final).
A local class declared in a block that has an `await` is moved before the state machine's frame. It can use
constants, the parameters and the fields and methods of the enclosing class, and also the local variables that the
method keeps across an `await`: an instance copies their values when it is created, as in Java, so instances created
in different iterations of a loop keep their own values
([`LocalTypes.jasync`](../examples/features/LocalTypes.jasync)). Two cases are reported (`JA9004`): such a class that
extends another class, and one that is named inside a lambda or another class (an instance there would copy the value
the frame holds when it runs, not the one the lambda captured); write those as members of the enclosing class.
Local classes whose names clash with another local class or type of the method are renamed in the generated code.

## Cancellation

[`Cancellation.jasync`](../examples/interop/Cancellation.jasync)

Cancelling the future returned by an async method completes that future with a
`CancellationException`. A plain `async` method is **not** stopped (language spec,
section 7). An awaited stage that is cancelled throws `CancellationException` at
the `await`. If nothing catches it, the method's future is cancelled too:
`isCancelled()` returns true.

To stop work, pass a signal that the body checks. The example uses a
`CompletableFuture<Void>` that the caller completes. Because the signal is itself a
future, the method can await it: `await CompletableFuture.anyOf(operation, signal)`
stops waiting as soon as either one completes.

### `async(cancellable)`

A method declared `async(cancellable)` stops by itself, so the caller needs no signal. An `await` that resumes, or
would continue at once, after the method's own future was cancelled throws `CancellationException` at that
`await`; the example's `cancellableWork` shows it. This is option B below, as an opt-in.

- `catch` and `finally` run as for any exception. A `catch (RuntimeException e)` sees the cancellation, which
  is why plain `async` keeps its behavior.
- After a cancellation every later `await` throws `CancellationException`, including one in a `catch` or
  `finally`, so cleanup in a `finally` must not depend on an `await`.
- The awaited stage is not cancelled, because other callers may share it (option C below).
- Code between two awaits is never interrupted. A loop that does not await is not stopped.
- Cancelling after the future completed has no effect.
- A stream does not take the option (a method or lambda that returns a `Flow.Publisher`: the subscription's
  `cancel()` stops it); the only word allowed in the parentheses is `cancellable`.

An async lambda takes the option before its own parameters: `async(cancellable) x -> ...`,
`async(cancellable) (a, b) -> ...`, `async(cancellable) () -> ...`, `async(cancellable) (String s) -> ...`. It
stops at the first `await` after the future that this call returned was cancelled. Every call has its own future, so
cancelling one call does not affect another, and a cancellable lambda inside a cancellable method is independent of
the method. `async (cancellable) -> ...` is a lambda with one parameter named `cancellable`. The
`CancellableLambdas` example under `examples/features` shows it.

### Investigation: cancellation tokens

This section covers the plan item "investigate cancellation-token
interoperability without replacing Java's APIs". The options considered:

| Option | Assessment |
|---|---|
| A. A signal owned by the caller, such as a `CompletableFuture<Void>` or `AtomicBoolean`, passed as a parameter | Works today with plain JDK types. It can be awaited and combined. Cancellation points are explicit. **Recommended for the first release.** |
| B. The compiler checks `$result.isCancelled()` each time the method resumes and throws `CancellationException` into the body | Feasible: `catch` and `finally` would run as for any exception. However, it changes the meaning of existing code without saying so. A `catch (RuntimeException e)` would absorb the cancellation. It also cannot interrupt the operation being awaited. Any later version should be opt-in, for example as a modifier or an option. |
| C. Cancel the awaited stage when the returned future is cancelled | `CompletableFuture.cancel` does not interrupt the task that produces the stage, and other code may share that stage. This gives little benefit and risks cancelling something another caller still needs. Rejected. |
| D. A JavaAsync token type, like .NET's `CancellationToken` | Requires a runtime library, which contradicts the goal of generated code that depends only on the JDK. Rejected. |

Option B is implemented as the explicit opt-in `async(cancellable)`.
