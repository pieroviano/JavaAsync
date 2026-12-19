# Plan: the three features that are still unsupported

The [article](../articles/async-await-in-java-with-vscode.md) lists three things JavaAsync does not support yet:

1. `await` inside switch expressions. Today this is reported as JA9001, together with `assert`, `yield`, and
   pattern or `null` labels in a `switch` statement that contains `await`.
2. Async lambdas. Today `await` inside a lambda is JA1009.
3. Continuations that switch executors. Today the rule is "JavaAsync never switches executors on its own".

Phases A to C add these three. Phases E to J then cover the rest of what the specification lists as unsupported
(section 9 and the restrictions of section 11). Phase D, documentation, runs last. It keeps the project's existing principles:

- the generated code is plain Java with no runtime library;
- `javac` decides types;
- code that cannot be transformed is reported, never miscompiled;
- evaluation order stays left to right.

The phases run one after another, because all three change
`javaasync-compiler/.../transform/StateMachineGenerator.java`.

## Rules for every phase

- **Build:**
  - `export JAVA_HOME="/c/Program Files/Eclipse Adoptium/jdk-25.0.5.10002-hotspot"`, then
    `./mvnw -o -q install` from the repository root. Add `-pl <module> -am` while iterating.
  - The VS Code extension: `cd vscode && npm run test:unit`.
  - The integration tests (`npm run test:integration`) are needed only when the extension's behavior changes.
- **Tests:**
  - **Runtime behavior:** add a scenario to `EquivalenceTest`. Each scenario runs with futures that are
    already complete, and with futures completed later on another thread.
  - **Diagnostics:** `AsyncDiagnosticsTest`.
  - **Generated shape:** a golden file under `src/test/resources/golden` where one helps.
  - **Line mapping:** `SourceMapTest`.
  - Do not weaken or delete existing tests.
- **Rejected code:** a construct inside a new feature that the generator still cannot transform gets a
  diagnostic. It is never silently miscompiled.
- **Git:**
  - Commit at each milestone, in the repository's message style.
  - Stage only the files you changed; never `git commit -a` or `git add -A`.
  - No `Co-Authored-By` or other AI attribution lines.
  - Do not push.
- **Docs**, updated in the same phase as the feature:
  - `docs/language-spec.md`: sections 4, 5, 9 and 11, and the table of diagnostic codes;
  - `docs/interop.md`, where the feature applies;
  - the code descriptions shown by the IDE, if they exist for the codes the phase touches.

## Phase A: lift JA9001

The semantics are Java's own; only the lowering is new.

### A1. Switch expressions and `yield`

- `await` may appear in the selector, in the case labels' guards, in rule bodies (expression, block or `throw`),
  and in `yield` values of colon-form or block bodies.
- A switch expression that contains `await` is lowered into states, like the existing switch statement. The value
  goes into a temporary typed by `javac`: the switch expression's type, taken from attribution. The surrounding
  expression then continues with that temporary, through the existing expression machinery. That machinery
  already saves the operands to the left in temporaries.
- **Exhaustive switches with no `default`:** an enum or sealed selector that matches no case throws what `javac`
  generates for the configured release (`MatchException` from 21 on, `IncompatibleClassChangeError` before).
  The generated `default` must do the same. Check what `javac` emits rather than assuming.

### A2. `assert` with `await`

- `assert cond : msg;` evaluates `cond` and `msg` only when assertions are enabled for the class.
- Lowering: read the class's assertion status once per run. Use the standard idiom
  `boolean $assertions = false; assert $assertions = true;`, which leaves the generated code without any runtime
  dependency. Then lower `if ($assertions && !cond) throw new AssertionError(msg);` through the existing `if`
  lowering.
- `AssertionError`'s constructor overloads must match what `assert` does for the type of `msg`. `javac` picks the
  `AssertionError(Object|boolean|char|int|long|float|double)` overload by type, so the lowering needs the static
  type of `msg`.

### A3. Pattern and `null` labels in a switch statement that contains `await`

- Lower the pattern switch to a chain of tests on a selector temporary:
  - `case null` becomes `sel == null`;
  - type and record patterns become `instanceof` with the pattern;
  - guards become `&&`;
  - `default` stays `default`.
- Behavior must match Java:
  - a `null` selector with no `case null` throws `NullPointerException`;
  - a sealed or enum selector that matches nothing throws the error from A1;
  - fallthrough rules stay as they are.
- Pattern variables that live across `await` become frame fields, as `instanceof` pattern variables do today.
  Where that is still impossible (JA9006 cases), keep JA9006.

### Done when

- JA9001 is no longer produced.
- Remove it from the specification's table of restrictions and add it to the retired codes, like JA9002 and
  JA9003. `DiagnosticCode` keeps the constant if other code needs it.
- Equivalence scenarios cover each construct, including `await` in a guard, `yield` after `await`, a `null`
  selector, assertions both on and off, and an exhaustive enum switch.

## Phase B: `await stage on executor`

### Syntax

- `await e on x`, in an async body only. `on` is a new contextual keyword, recognized only right after the
  operand of an `await`. Everywhere else `on` stays an identifier.
- `x` binds like the operand of `await`, at unary precedence. `await f() on pool + 1` means
  `(await f() on pool) + 1`.

### Typing

- `x` must be assignable to `java.util.concurrent.Executor`. Otherwise a new JA1xxx code is reported, or `javac`
  reports it as JA0002 through the desugared view.
- In the desugared view, `await e on x` becomes `javaasync$.Await.await(e, x)`, an overload with an `Executor`
  parameter. That makes `javac` check both operands.

### Semantics

- `e` is evaluated, then `x`, left to right.
- The code after the `await` always runs as a task submitted to `x`, even when the stage is already complete. This
  is the guarantee that the plain `await` cannot give.
- **Generated code:** register `whenComplete` on the stage. The callback calls `x.execute(step)`. There is no
  `AtomicBoolean` shortcut, so the method always suspends at this point. Each `on` await costs one task.
- **Exceptions:**

  | Case | Behavior |
  |---|---|
  | `x` is `null` | the `await` throws `NullPointerException` before registering |
  | `execute` throws (for example `RejectedExecutionException`) | the method resumes on the completing thread, and the `await` throws that exception, so `catch`/`finally` behave normally; without this the method would never complete |
  | the stage fails | the original exception is still unwrapped as for a plain `await` |

- A plain `await` keeps today's behavior. Update the rule in specification section 5 and in interop.md
  ("Threads"): JavaAsync switches executors only where `on` is written.
- `await ... on` inside an ordinary lambda is still JA1009.

### Tools

- **Grammar:** extend `#AwaitExpression` with an optional `ON expression` clause, using a predicate. Add `ON` to the
  contextual identifiers in `JavaAsyncParserBase.IsNotIdentifierAssign` and the `identifier` rule, so that `on`
  stays usable as a name.
- **IDE:** semantic tokens (`on` as a keyword), hover, completion after `on`, and the TextMate grammar
  `vscode/syntaxes/jasync.tmLanguage.json`.

### Done when

- Equivalence tests pass, plus tests that assert the thread: the code after `await ... on ex` runs on `ex`'s thread
  both when the stage is complete and when it is not.
- Tests cover a rejecting executor, a `null` executor, and `on` used as a variable name.

## Phase C: async lambdas

### Syntax

- `async` before a lambda expression: `async x -> ...`, `async (x, y) -> ...`, `async (String s) -> { ... }`,
  `async () -> await f()`.
- `async(a)` stays a method call: `async ( ... )` followed by `->` is a lambda, anything else is a call. ANTLR's
  lookahead decides.
- `await` is a keyword inside an async lambda body, also in a method that is not async. Extend
  `JavaAsyncParserBase.isInAsyncMethodBody`: the nearest enclosing async lambda or async method wins, an ordinary
  lambda keeps the JA1009 behavior, and a type body still resets.

### Typing

- The target type must be a functional interface whose method returns `CompletableFuture<T>`. Examples are
  `Supplier<CompletableFuture<T>>`, `Function<A, CompletableFuture<T>>` and user interfaces. Otherwise a new
  JA1xxx diagnostic is reported, worded like the method rule. For example, an async lambda passed to `forEach`
  (a `Consumer`, which returns `void`) is an error.
- The body follows the async method rules:
  - `return v` completes with `v`;
  - with `Void`, `return;` is allowed;
  - the body is checked as if it threw `Throwable`;
  - no `synchronized` blocks around `await`.
- An expression body `async () -> e` means `async () -> { return e; }`.
- **Desugared view:**
  - Remove `async`.
  - A block body is wrapped like a method body (`try { ... } catch (Throwable)`), and its returns go through
    `Await.result(...)`.
  - An expression body becomes `Await.result(e)`.
  - Overload resolution and inference then come from `javac`. A lambda whose target type is not yet known (for
    example, an argument of an overloaded or generic method) is attributed in context. Take `T` from the
    attributed type of the lambda, not from text.

### Semantics

- Each call of the lambda behaves like a call of an async method. Its body runs synchronously until the first
  incomplete `await`, then returns its `CompletableFuture`. Exceptions complete the future.
- A lambda nested in an async method has its own frame and its own state machine. When it captures variables of
  the enclosing method, the existing capture rules apply (a copy made where the lambda is created, JA9007).

### Generated code

- The lambda keeps its parameters. Its body becomes the same `$Frame` and step machine as a method body, ending in
  `return $result;`.
- Local classes are legal in lambda bodies, so the existing generator can be reused for "an async body". Refactor
  `AsyncMethod` and the generator to take a body (method or lambda) rather than a method, without changing the
  output for methods: the existing golden files must stay byte-for-byte equal.
- Nested async lambdas and an async lambda inside an async method must both work. Frame and temporary names must
  not collide, so number them per body.

### Debugging and IDE

- Line mapping (`SourceMapRecorder`, SMAP) covers lambda bodies, so breakpoints in async lambda bodies stop at the
  `.jasync` line. Add a `SourceMapTest` case.
- The IDE features that work for async methods also work in async lambdas: diagnostics, hover on `await`,
  completion, and generation on save. `EditorSession` must classify async lambda bodies like async method bodies.
- The TextMate grammar highlights `async` before a lambda.

### Done when

- Equivalence scenarios with async lambdas: an expression body, a block body, loops and `try` inside, a capture
  from an enclosing method, a nested async lambda, and a `Void` result.
- Diagnostics tests: the wrong target type, `forEach(async ...)`, and `await` in an ordinary lambda inside an
  async lambda.
- `async` is still usable as an identifier and as a method name (`async(x)`).

## Phase D: documentation

Phase D runs once, after the last implemented phase (C, or J if phases E to J are carried out). The
specification and the interop guide are updated in the feature phases. This phase updates the rest:

- **README:** the Status table (the "Not yet" column), and the Maven and Gradle plugin row, which is outdated.
- **The article:**
  - the "Errors instead of miscompilation" bullet;
  - "Where JavaAsync stands";
  - a short `on` example in the section on where code continues;
  - an async lambda example.
- **Examples:** add an `examples/` file per feature, checked by `ExamplesTest`.

## Phases E to J: the items the first draft left out

These phases come after phase C, in this order. They are cheapest and least risky first. Each phase follows the
same rules as A to C: implementation, tests, its own updates to the specification, and a review. Where a design
point is a real choice, the recommendation comes first and the choice is marked **Decision**. A phase does not
start until its decisions are confirmed.

### Phase E: `CompletionStage<T>` as the declared return type

- Accept `async CompletionStage<T> m()`, by simple or qualified name, next to `CompletableFuture<T>`. JA1004 keeps
  rejecting every other type.
- The generated method keeps the declared return type and returns its `CompletableFuture`, which is a
  `CompletionStage`. Nothing else changes.
- The same rule applies to async lambdas: the target interface's method may return `CompletionStage<T>`.
- Other declared types, such as user subclasses of `CompletableFuture` or third-party future types, stay
  rejected. The generator would have to construct them, and their completion contract is unknown.
- **Done when:** diagnostics tests, an equivalence scenario, and a `.java` caller compiled against a
  `CompletionStage` method.

### Phase F: cancellation

The specification today says cancelling the returned future does not stop the body.

- **Recommendation:** cooperative cancellation with no new types, and so no cancellation token.
  - Every `await` that resumes after the method's own future was cancelled throws `CancellationException` at
    that point.
  - That exception can be caught, and `finally` blocks and `close()` calls run as for any exception.
  - The body never resumes silently after cancellation, and code without awaits is never interrupted.
- **Generated code:** on resume, check `$result.isCancelled()` before reading the awaited value.
- **Decision:** should cancelling the method's future also call `cancel(false)` on the stage it is currently
  awaiting?
  - The recommendation is no, by default. That stage may be shared with other callers, and cancelling it would
    be a side effect the caller cannot see.
  - The alternative, if wanted, is an opt-in per await: `await e cancellable`. It is not part of this phase.
- **Specification:** section 7 is rewritten, and interop.md "Cancellation" is updated. The `CompletableFuture<Void>`
  signal pattern stays valid and documented.
- **Done when:** tests cancel before the first `await`, while suspended, and after completion. They check that
  `finally` runs once, that a `catch (CancellationException)` inside the body works, and that the thread behavior
  is unchanged.

### Phase G: lift JA9004 to JA9007

| Code | Change | Still rejected |
|---|---|---|
| JA9004 | Local classes in a block with `await`: when a local class captures no frame variable, or captures only variables that are never reassigned, hoist its declaration before the frame, renamed like local constants (`K$k`). An async method inside a local or anonymous class within an async body is a separate body with its own state machine, numbered per body as in phase C. | local classes that capture a variable kept across `await` and assigned after the class declaration |
| JA9005 | A value of a type that cannot be written in source is kept in a frame field of the nearest type that can be written (for intersection types, the first bound), with a cast back where it is used. This works only if `javac` accepts the cast. For an anonymous class, members that are not on the written type cannot be reached after the cast. | the anonymous-class case where a member that only the anonymous type has is used after the `await` |
| JA9006 | Record-pattern and `switch`-pattern variables become frame fields, as `instanceof` pattern variables already do. | nothing, if this works for every case |
| JA9007 | The lambda's copy of a captured variable is taken at the point where the lambda is created, also when the same expression assigns the variable earlier. This means snapshotting in evaluation order. | cases where the snapshot point cannot be determined; they keep the code |

- **Done when:** each lifted case has an equivalence scenario, and each code that remains keeps its diagnostics
  test.

### Phase H: async anonymous classes

- Before this phase, check what happens today with an `async` method declared inside an anonymous class body or
  a local class body, both in an ordinary method and in an async method. Phase G covers the second case.
- Make the first case work: an async method member of an anonymous class is an ordinary async method of that
  class. Its `this` is the anonymous instance, and outer locals are captured as Java requires (effectively final).
- "Async anonymous class" as a construct of its own, an `async new I() { ... }`, is **not** added. Its meaning
  would only be "every method is async", which async methods in the class body already express.

### Phase I: asynchronous streams

This is the largest phase, and it needs decisions first. Its own design section is written and confirmed before
any code.

- **Consumer, recommended:** `for (await T x : source) { ... }` in an async body, where `source` is a
  `java.util.concurrent.Flow.Publisher<? extends T>`, a JDK type since Java 9.
  - The loop subscribes and requests one element at a time.
  - Each element is awaited without blocking.
  - `break`, `return` and exceptions cancel the subscription.
  - `onError` is thrown at the loop.
- **Producer, recommended:** an `async Flow.Publisher<T> m()` method with a `yield return e;` statement.
  - `yield return e;` waits for demand before emitting, so backpressure is respected.
  - The body starts when someone subscribes, and runs once per subscription.
- **Decision:** confirm both syntaxes.
  - Alternatives to `yield return`: `emit e;` or `yield e;`. The plain `yield` clashes with `yield` in switch
    expressions.
  - Confirm `Flow.Publisher` as the stream type, rather than an `Iterator` of futures or a new interface. A new
    interface would need a runtime library.
- The specification must also define:
  - the Reactive Streams rules the generated publisher follows: no concurrent signals, and `request(n)` with
    `n <= 0` signals `IllegalArgumentException`;
  - a cancelled subscription, which stops the producer at its next `yield return`.

### Phase J: virtual-thread backend

- A build option, not syntax. The Maven and Gradle parameter is `backend` = `state-machine` (the default) or
  `virtual-threads`; the CLI option is `--backend`.
- With `virtual-threads`, an async method is generated as a task on a virtual thread. `await e` becomes a
  blocking wait on `e` that unwraps exceptions, which blocks only the virtual thread. The task's result completes
  the returned future.
- This changes documented semantics, so each difference must be specified and tested:
  - the body no longer runs on the caller's thread until the first incomplete `await`;
  - code after an `await` no longer runs on the thread that completed the stage;
  - `await ... on executor` hands the continuation back to the executor;
  - the generated code needs Java 21 instead of Java 8 APIs.
- **Decision:**
  - Is a second backend worth maintaining at all? The article already advises plain virtual threads for blocking
    code.
  - The recommendation is to implement it only if there is a concrete user. Until then, document it as
    rejected, with the reasons.
- **Done when (if implemented):** the existing equivalence suite runs against both backends, except for tests
  marked as specific to the state-machine backend, with reasons.

## Not planned

- Method references marked `async` (`async this::m`). A method reference to an async method already returns its
  `CompletableFuture`, so the marker would add nothing. There is no body to transform.
