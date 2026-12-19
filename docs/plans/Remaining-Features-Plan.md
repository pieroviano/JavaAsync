# Plan: what the article still lists as unsupported

The article's "Not supported yet" list for 0.3.0 has three items. This plan implements them for 0.4.0:

1. **Stopping the method body when its future is cancelled.** Phase K.
2. **The remaining JA9004, JA9005 and JA9007 restrictions:** combinations of local classes, captures and types
   that cannot be written in source. Phase L.
3. **Asynchronous streams:** consuming them in phase M, producing them in phase N.

The principles stay the same:

- the generated code is plain Java with no runtime library;
- `javac` decides types;
- code that cannot be transformed exactly is rejected with a diagnostic, never miscompiled;
- evaluation order stays left to right.

The phases run one after another, because they all change
`javaasync-compiler/.../transform/StateMachineGenerator.java`.

## Rules for every phase

- **Build:**
  - `export JAVA_HOME="/c/Program Files/Eclipse Adoptium/jdk-25.0.5.10002-hotspot"`, then
    `./mvnw -o -q install` from the repository root. Add `-pl <module> -am` while iterating.
  - The VS Code extension: `cd vscode && npm run test:unit`, if the extension or its grammar changed.
- **Tests:**
  - **Runtime behavior:** equivalence scenarios against a blocking reference, or a log of evaluated operations.
    Each scenario runs with futures that are already complete, and with futures completed later on another thread.
    Compare the full log in both modes.
  - **Diagnostics:** `AsyncDiagnosticsTest`.
  - **Editor features:** the existing editor tests.
  - **Line mapping:** `SourceMapTest`.
  - **Examples:** each feature gets an example under `examples/features`, with golden files and a test in
    `ExamplesTest`. Regenerate the source-map goldens with `-DupdateGolden=true` and review the diff.
  - Do not weaken or delete existing tests.
  - Existing golden files change only where a phase changes the generated code on purpose; say so in the commit.
- **Git:**
  - Commit at each milestone, in the repository's message style.
  - Stage only the files you changed; never `git commit -a` or `git add -A`.
  - No `Co-Authored-By` or other AI attribution lines.
  - Do not push.
  - Do not change the project version. A final documentation step changes it, the README Status table and the
    article.
- **Docs:** `docs/language-spec.md`, `docs/interop.md`, and the IDE's code descriptions, in the same phase as the
  feature.

## Phase K: opt-in cooperative cancellation

The interop guide's investigation ("Cancellation tokens", option B) concluded that throwing
`CancellationException` into the body changes the meaning of existing code, and must be opt-in. For example, a
`catch (RuntimeException e)` would absorb the cancellation. This phase implements option B as an explicit opt-in
for each method.

### Syntax

- `async(cancellable)` in place of `async` on a method declaration:

  ```java
  public async(cancellable) CompletableFuture<Report> build(List<Part> parts) { ... }
  ```

- `cancellable` is the only word allowed in the parentheses. Anything else is a new JA1xxx diagnostic.
- Async lambdas do not take it in this version. In a lambda, `async (cancellable) -> ...` already means a lambda with
  a parameter named `cancellable`.

### Semantics

- An `await` that resumes, or would continue at once, after the method's own future was cancelled throws
  `CancellationException` at that `await` instead of producing the value. This also applies to `await ... on x`,
  and in phase M to each step of `for (await ...)`.
- `catch` and `finally` run as for any exception. If the body catches it and later completes normally, the value is
  discarded: the future is already cancelled.
- The awaited stage is **not** cancelled. That is option C, rejected in the investigation: other code may share
  that stage.
- Code between awaits is never interrupted. `Thread.interrupt` is not used.
- A plain `async` method keeps today's behavior exactly. Its generated code must not change: the golden files stay
  byte for byte.

### Generated code

- The resume path checks `$result.isCancelled()` before reading the awaited value, and so does the path that
  continues at once.
- Nothing else changes.

### Done when

There are equivalence scenarios, or log-based tests, for each of these cases:

- cancelled before the first `await`;
- cancelled while suspended;
- cancelled after completion, which has no effect;
- a `catch (CancellationException e)` in the body;
- `finally` runs exactly once;
- `await ... on x` after cancellation;
- a plain async method that is cancelled and still runs to the end.

Also:

- diagnostics tests for a wrong word in the parentheses and for `async(cancellable)` on a lambda;
- specification section 7 and interop.md "Cancellation" are rewritten;
- the example `examples/interop/Cancellation.jasync` keeps the signal pattern and gains an `async(cancellable)`
  method.

## Phase L: the remaining JA9004, JA9005 and JA9007 cases

Specification section 11 lists what is still rejected. For each case: make it exact, or keep it rejected and
explain in the specification why it cannot be done exactly. "Exact" means the same observable behavior as Java,
including reflection on the classes the user declared.

### JA9004: a local class that uses a variable the frame keeps

- **Approach:** the class is still moved before the frame. Each variable it uses that the frame keeps becomes a
  synthetic `final` field of the moved class. An instance initializer fills that field from the frame when an
  instance is created (`{ x$c = $frame.x; }`).
  - Java captures at instance creation the value of a variable that is effectively final at that point. A frame
    field serves all iterations of a loop, so copying at `new` gives each instance the value of its own
    iteration.
  - Constructors of the class, its subclasses inside the body, and `this(...)` chains must all run the
    initializer exactly once, as Java's instance initializers do.
- **Name clashes:**
  - With another local class of the body: rename the moved class (as local constants are renamed, `K$k`) and
    rewrite its uses through `javac`'s symbol resolution, never by name.
  - With another type the body uses: rename it the same way.
  - Only the binary name, `getClass().getName()`, would differ. The binary name of a local class is chosen by
    `javac` (`Outer$1Name`) and is already different after the move, so this changes nothing new. Document it.

### JA9005: members that only the type that cannot be written has, and weaker types that change overloads

- **Approach to evaluate first:** turn the value's type into a type that can be written, without changing behavior.
  - For an anonymous class, the only exact way to name its type is to keep the class anonymous, so it cannot be
    named. Converting it to a local class changes `isAnonymousClass()`, `getSimpleName()` and
    `getEnclosingMethod()` behavior.
  - So for anonymous classes, see whether the uses can be rewritten instead. For example, a member reached on the
    anonymous type could be reached through a captured lambda, set up where the instance is created, that reads it
    from the original variable.
  - Only exact rewrites are allowed.
- **Intersection types and inaccessible classes:** these keep today's handling. Lift the remaining overload or
  inference cases only where the original static type can be restored by a cast that `javac` accepts and that does
  not change overload resolution.
- **Expected outcome:** some JA9005 cases remain. The specification must explain each one. The article will then
  say "rare cases are rejected, with the reason documented" instead of listing them as unsupported.

### JA9007: a capture whose copy cannot be taken where the lambda is created

- **Cases:**
  - a cast operand;
  - inside a loop of the statement;
  - an argument of an overloaded call;
  - a statement expression;
  - an anonymous class whose creation arguments assign the variable.
- **Approach:** take the copy in evaluation order without wrapping the lambda's expression in a conditional, which
  is what breaks overload selection and target typing.
  - Copy the variable through an assignment expression inside the expression that comes just before the lambda
    in evaluation order.
  - For an anonymous class, copy it in its instance initializer from the frame field. The class runs its
    initializer after its arguments, which is Java's order too.
  - Each case either becomes exact, with an equivalence scenario, or stays JA9007 with the reason in the
    specification.

### Done when

- Every lifted case has an equivalence scenario, run in both modes.
- Every remaining case has a diagnostics test and a sentence in specification section 11 explaining why.
- No golden file changes, except where a phase deliberately changes the output for code that compiled before.

## Phase M: consuming asynchronous streams, `for (await T x : source)`

The stream type is `java.util.concurrent.Flow.Publisher`, from the JDK (Java 9), so no runtime library is needed.

### Syntax

- In an async body: `for (await T x : source) statement`.
- `var` is allowed, and modifiers such as `final` too.
- Outside an async body, `await` stays an identifier, so this form is a syntax error there (JA0001).

### Typing

- `source` must be a `Flow.Publisher<? extends T>`, or any type that implements it. Otherwise a new JA1xxx
  diagnostic is reported.
- **Desugared view:** `for (T x : javaasync$.Await.each(source))`, where `each` returns `Iterable<T>` for a
  `Flow.Publisher<? extends T>`. That way `javac` types `x` and checks the loop.

### Semantics, following Reactive Streams as the JDK `Flow` documentation defines it

| When | What happens |
|---|---|
| The loop starts | It subscribes to `source` with a subscriber of its own. It waits for `onSubscribe`, then calls `request(1)`. |
| Each `onNext(item)` | The loop body runs with `x = item`. When the body completes normally, or by `continue`, the loop calls `request(1)` again. |
| `onComplete` | The loop ends normally. |
| `onError(t)` | `t` is thrown at the loop header, unwrapped like an `await`. |
| The loop is left early (`break`, `return`, an exception, or a jump out of it) | `cancel()` is called on the subscription before the jump continues, and before any `finally` outside the loop runs. |

- **The loop body may contain `await`.** No item is requested until the body has finished its iteration, so the
  loop never sees two items at once. That is the backpressure.
- **Signals from another thread** are handed over like an `await` completion. The method continues on the thread
  that signalled, or at once if the item arrived during `request`.
- **Constant stack depth** holds: a publisher that calls `onNext` synchronously inside `request` must not make the
  stack grow with each item. Use the same gate technique as `await`.
- **A misbehaving publisher**, one that sends `onNext` without a request or after a terminal signal, is a protocol
  violation. The loop ignores extra signals after a terminal one, and treats an unrequested `onNext` as an error:
  it cancels and throws `IllegalStateException`. Document this.
- **With `async(cancellable)` (phase K)**, cancelling the method's future makes the next resume throw
  `CancellationException`. Leaving the loop that way also cancels the subscription.

### Done when

Tests cover:

- a synchronous publisher (`SubmissionPublisher` with a direct executor, or a hand-written one);
- an asynchronous publisher;
- an empty publisher;
- an error after some items;
- `break`, `return` and exceptions in the body, each cancelling the subscription exactly once;
- `await` inside the body;
- nested loops;
- 100,000 synchronous items in constant stack;
- diagnostics for a wrong source type;
- editor features: hover, semantic tokens, the TextMate grammar;
- source mapping for the loop header.

## Phase N: producing asynchronous streams, `async Flow.Publisher<T>` with `yield return`

### Syntax

- `async Flow.Publisher<T> m(...)`, by simple or qualified name.
- **In its body:**
  - `yield return e;` emits an item;
  - `return;` ends the stream;
  - `return e;` is an error;
  - `await` is allowed.
- `yield return` cannot be mistaken for the `yield` of a switch expression, because `return` cannot start an
  expression. A `yield return` inside a switch expression in such a body is still the stream statement. Document
  this, and add a test.
- Async lambdas whose target returns `Flow.Publisher<T>` are not part of this phase.

### Typing

- `e` must be assignable to `T`.
- **Desugared view:** `yield return e;` becomes `javaasync$.Await.emit(e);`, typed against the method's `T`, and the
  method is treated like a `Void` async body. The other async method rules apply: no `throws` clause, not
  `synchronized`, `$` names reserved.
- `yield return` outside such a method is a new JA1xxx diagnostic.

### Semantics

The stream is cold: each `subscribe` runs the body once, from the start, for that subscriber. Calling the method
only creates the publisher and runs nothing.

| When | What happens |
|---|---|
| `subscribe(s)` | `onSubscribe` is called first. The body starts when the first `request(n)` with `n > 0` arrives. |
| The body reaches `yield return e` | Outstanding demand greater than zero: `onNext(e)` is called and the demand goes down by one. No demand: the body suspends until a `request` arrives. |
| `yield return null` | Throws `NullPointerException` in the body, as Reactive Streams rule 2.13 requires. |
| The body ends normally | `onComplete`. |
| The body ends with an exception | `onError(t)`. |
| `request(n)` with `n <= 0` | `onError(IllegalArgumentException)` (rule 3.9), and the body stops as for a cancel. |
| `cancel()` | The body stops at its next `yield return`, or at once if it is suspended there. It stops by completing that statement abruptly, so `finally` blocks and `close()` calls run and no further signal is sent. Cancelling while suspended in an `await` stops at that `await`'s resumption, in the same way. |

- **Signals are never concurrent** (rule 1.3). `request` may be called from any thread, also from inside `onNext`
  (re-entrantly). Demand is added with overflow capped at `Long.MAX_VALUE`.
- **Constant stack depth:** a subscriber that calls `request(1)` inside `onNext` must not make the stack grow with
  each item.
- **A second `subscribe` with the same subscriber object** gets its own run. That is allowed: rule 2.12 binds the
  subscriber, not the publisher.

### Generated code

- The publisher and its subscription are local classes of the generated method, next to `$Frame`, so the method's
  class gets no new members.
- `subscribe` creates a frame and a subscription and runs the state machine. `yield return` becomes a state that
  waits for demand, using the same gate technique as `await`.

### Done when

There are tests for:

- demand of 1 at a time, and an unbounded request;
- `request` from inside `onNext`;
- cancellation at a `yield return` and while awaiting, with `finally` running once;
- `request(0)`;
- an exception in the body;
- an empty body;
- two subscribers, each getting its own run;
- `for (await ...)` over a stream produced this way (phases M and N together);
- the JDK `SubmissionPublisher` as a consumer-side counterpart;
- diagnostics: `return e;`, `yield return` outside a stream method, a wrong item type;
- editor features and source mapping.

## Not planned

- **A virtual-thread backend**, a build option that turns `await` into a blocking wait on a virtual thread.
  - It would change documented semantics: where the body starts, which thread continues after an `await`, and
    `on`.
  - The article already advises plain virtual threads for blocking code, and nobody has asked for this backend.
  - Reconsider it only for a concrete user.
- **Method references marked `async`.** A reference to an async method already returns its future.
- **Async lambdas producing streams, and `async(cancellable)` on lambdas.** These can come after phases K and N, if
  needed.
