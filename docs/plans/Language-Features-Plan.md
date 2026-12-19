# Plan: the three features that are still unsupported

The [article](../articles/async-await-in-java-with-vscode.md) lists three things JavaAsync does not support yet:

1. `await` inside switch expressions. Today this is reported as JA9001, together with `assert`, `yield`, and
   pattern or `null` labels in a `switch` statement that contains `await`.
2. Async lambdas. Today `await` inside a lambda is JA1009.
3. Continuations that switch executors. Today the rule is "JavaAsync never switches executors on its own".

This plan adds all three. It keeps the project's existing principles:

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

The specification and the interop guide are updated in phases A to C. This phase updates the rest:

- **README:** the Status table (the "Not yet" column), and the Maven and Gradle plugin row, which is outdated.
- **The article:**
  - the "Errors instead of miscompilation" bullet;
  - "Where JavaAsync stands";
  - a short `on` example in the section on where code continues;
  - an async lambda example.
- **Examples:** add an `examples/` file per feature, checked by `ExamplesTest`.

## Out of scope

- Asynchronous streams.
- `CompletionStage<T>` or other declared return types.
- Cancellation tokens.
- A virtual-thread backend.
- Async anonymous classes.
- Method references marked `async` (`async this::m` has no body to transform).
- Lifting JA9004–JA9007.
