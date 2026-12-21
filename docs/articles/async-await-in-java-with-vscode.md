# Async/Await in Java: Writing Non-Blocking Code That Reads Like Blocking Code, in VS Code

*How JavaAsync brings C#-style `async`/`await` to Java on top of `CompletableFuture`, what it looks like in Visual
Studio Code, and when asynchronous code is actually worth it.*

---

Java has had a solid asynchronous foundation since Java 8: `CompletableFuture` and `CompletionStage`. The JDK's
HTTP client (`HttpClient.sendAsync`), the AWS SDK v2 async clients and many database and messaging drivers return
them. What Java never had is a way to *write* asynchronous code that looks like ordinary code. C# got `async`/`await`
in 2012, JavaScript in 2017, Kotlin has coroutines, and Java developers still chain `thenCompose`, `thenCombine` and
`exceptionally` by hand.

[JavaAsync](https://github.com/pieroviano/JavaAsync) is an open-source source-to-source compiler that fills that gap.
You write `.jasync` files, which are Java plus two keywords. They are translated into plain Java that uses only
`CompletableFuture`. There is no runtime library, no bytecode weaving and no agent. A VS Code extension makes the
`.jasync` files first-class citizens next to your `.java` files: errors as you type, completion, go to definition,
and breakpoints that stop in the `.jasync` source. An Eclipse plugin does the same for Eclipse users.

This article covers four things:

1. what the code looks like;
2. what the development experience in VS Code is;
3. the honest part: what async programming really buys you in Java today, now that virtual threads exist;
4. how the project was built: with an AI coding assistant, and with the checks that make that safe for a compiler.

## The problem: correct asynchronous code is hard to read

Take a common task: load a user and their orders from two HTTP services concurrently, fall back to an empty order list
if the order service times out, and build a dashboard. With `CompletableFuture` alone:

```java
public CompletableFuture<Dashboard> loadDashboard(String userId) {
    CompletableFuture<User> user = fetchUser(userId);
    CompletableFuture<List<Order>> orders = fetchOrders(userId)
            .exceptionally(e -> {
                Throwable cause = e instanceof CompletionException ? e.getCause() : e;
                if (cause instanceof HttpTimeoutException) {
                    return List.of();
                }
                throw new CompletionException(cause);
            });
    return user.thenCombine(orders, Dashboard::new);
}
```

It is correct, but the control flow lives in lambdas. The timeout handling is a type test on an unwrapped
exception instead of a `catch` clause. Adding a loop, say a retry, means writing recursion by hand.

The same method with JavaAsync:

```java
public async CompletableFuture<Dashboard> loadDashboard(String userId) {
    CompletableFuture<User> userCall = fetchUser(userId);          // both requests start here
    CompletableFuture<List<Order>> ordersCall = fetchOrders(userId);

    User user = await userCall;
    List<Order> orders;
    try {
        orders = await ordersCall;
    } catch (HttpTimeoutException e) {
        orders = List.of();
    }
    return new Dashboard(user, orders);
}
```

Two keywords change the meaning:

- **`async`** marks a method whose return type is `CompletableFuture<T>`. The body is written as if it returned a `T`:
  `return new Dashboard(...)` completes the future.
- **`await e`** takes any `CompletionStage<T>` and gives you the `T`. It does not block a thread. The method is
  *suspended* and resumes when the stage completes.

`try`/`catch`/`finally`, loops, `switch` and try-with-resources keep their Java meaning across `await`. When an awaited
stage fails, `await` throws the original exception, already unwrapped from `CompletionException`. That's why
`catch (HttpTimeoutException e)` works exactly as it would around a blocking call.

Loops are where the difference becomes dramatic. Here is a retry with backoff:

```java
public async CompletableFuture<String> fetchWithRetry(URI uri) {
    HttpRequest request = HttpRequest.newBuilder(uri).build();
    for (int attempt = 1; attempt <= 3; attempt++) {
        try {
            HttpResponse<String> response = await client.sendAsync(request, BodyHandlers.ofString());
            if (response.statusCode() < 500) {
                return response.body();
            }
        } catch (IOException e) {
            if (attempt == 3) {
                throw e;
            }
        }
        await delay(Duration.ofMillis(200L * attempt));
    }
    throw new IOException("server error after 3 attempts: " + uri);
}

private static CompletableFuture<Void> delay(Duration d) {
    return CompletableFuture.runAsync(() -> { },
            CompletableFuture.delayedExecutor(d.toMillis(), TimeUnit.MILLISECONDS));
}
```

Writing this with `thenCompose` chains means a recursive helper, and careful thought about which exceptions escape
where. Here it is a `for` loop. No thread sleeps during the delay, and no thread is held while the request is in
flight.

`async` also goes before a lambda. The lambda's target interface must return a `CompletableFuture<T>` or a
`CompletionStage<T>`, and its body follows the same rules as an async method body:

```java
Function<URI, CompletableFuture<Integer>> size = async uri -> {
    String body = await fetchWithRetry(uri);
    return body.length();
};

CompletableFuture<String> page = loadUser(id).thenCompose(async user -> render(user, await settingsOf(user)));
```

`await` also works where Java needs a value right away, such as a switch expression:

```java
String label = switch (await statusOf(order)) {
    case SHIPPED -> "on its way";
    case DELAYED -> "late: " + await reasonFor(order);
    default -> "processing";
};
```

Streams get the same treatment. `for (await T x : source)` consumes a `java.util.concurrent.Flow.Publisher`. It asks
for one item at a time, and the loop body may itself await before the next item is requested. An async method that
returns a `Flow.Publisher<T>` produces a stream with `yield return`. Here is one that filters and enriches another
stream:

```java
public async Flow.Publisher<Invoice> overdue(Flow.Publisher<Order> orders) {
    for (await Order order : orders) {
        if (order.isOverdue()) {
            yield return await invoiceFor(order);
        }
    }
}
```

The stream is cold: each subscriber runs the body from the start. The body waits at `yield return` until the
subscriber asks for more, and cancelling the subscription stops it there, running its `finally` blocks.
An async lambda whose target returns a `Flow.Publisher` works the same way.

## What the compiler generates

JavaAsync's output is meant to be read, so it is worth looking at once. Each async method becomes a small state machine
inside the *same* method, with the *same* signature, so callers in `.java` files see an ordinary method returning
`CompletableFuture<T>`. Here is a minimal input:

```java
public async CompletableFuture<String> loadAsync() {
    String value = await fetchAsync();
    return value.toUpperCase();
}
```

The output, slightly abridged:

```java
public CompletableFuture<String> loadAsync() {
    final class $Frame {              // the variables that live across 'await'
        int $state;
        Runnable $step;
        Throwable $error;
        String value;
        String $await0;
    }
    final $Frame $frame = new $Frame();
    final CompletableFuture<String> $result = new CompletableFuture<>();
    $frame.$step = () -> {
        $machine:
        for (;;) {
            try {
                switch ($frame.$state) {
                    case 0: { // line 8
                        CompletionStage<? extends String> $stage = fetchAsync();
                        AtomicBoolean $gate = new AtomicBoolean();
                        $frame.$state = 1; // await, line 8
                        $stage.whenComplete(($v, $e) -> {
                            $frame.$await0 = $v;
                            $frame.$error = $e;
                            if (!$gate.compareAndSet(false, true)) {
                                $frame.$step.run();      // completed later: resume from the callback
                            }
                        });
                        if (!$gate.compareAndSet(false, true)) {
                            continue $machine;           // already complete: continue right here
                        }
                        return;                          // suspended
                    }
                    case 1: { // line 8
                        if ($frame.$error != null) { /* unwrap CompletionException and rethrow */ }
                        $frame.value = $frame.$await0;
                        $result.complete($frame.value.toUpperCase());
                        return;
                    }
                    default:
                        throw new IllegalStateException("Invalid state " + $frame.$state);
                }
            } catch (Throwable $t) {
                $result.completeExceptionally($t);
                return;
            }
        }
    };
    $frame.$step.run();
    return $result;
}
```

A few properties fall out of this design:

- **No runtime dependency.** The output uses `CompletableFuture`, `CompletionStage` and `AtomicBoolean`, all JDK
  APIs that have existed since Java 8.
- **No blocking.** `await` never becomes `join()` or `get()`.
- **Constant stack depth.** An already-completed stage continues through the `for (;;)` loop instead of recursing,
  so a loop over a thousand cached results doesn't overflow the stack.
- **Type checking by `javac`.** Before generating anything, JavaAsync type-checks the source with the JDK's own
  compiler. Errors are reported at `.jasync` positions, not in generated code.
- **Errors instead of miscompilation.** Where the current version cannot transform code without changing its
  meaning, it rejects the code with a diagnostic code. For example, using a field that only an anonymous class
  declares, through a variable kept across an `await`, is JA9005. The frame that holds the variable can only use a
  type that can be written in source, and an anonymous class has no name.

## The VS Code experience

A transpiler is only pleasant if the editor understands its language. The JavaAsync extension for VS Code works
*alongside* Red Hat's Java extension instead of replacing it. Each `.jasync` file has two views:

1. **The generated Java**, written to `target/generated-sources/javaasync` on save. The Java extension compiles it like
   any other source folder, so Java callers get completion and type checking against your async methods. Run, Debug
   and Test also use it, so the editor runs exactly what the Maven build produces.
2. **A plain-Java view for analysis.** The JavaAsync language server analyzes it with `javac` while you type. Hover,
   completion and diagnostics inside the `.jasync` file come from this view.

What that gives you day to day:

- **Errors while typing**, including the async-specific ones. For example, `await` inside an ordinary lambda, one not
  marked `async`, is reported as JA1009. A `synchronized` async method is JA1006, since its lock would be released
  at the first `await`. Each code links to its explanation.
- **Hover on `await`** shows the transformation of types, for example `CompletableFuture<String> → String`.
  Completion, signature help, outline, rename of locals and semantic highlighting work as in Java.
- **Navigation in both directions.**
  - Go to definition from a `.jasync` file reaches project classes, the JDK and libraries.
  - Go to definition from a `.java` file into an async method opens the `.jasync` source, not the generated file.
  - Find references and call hierarchy combine both languages.
- **Generate on save.** Rename an async method, save, and the Java callers show the error within seconds.
- **Debugging in the source.** Breakpoints set in a `.jasync` file stop there, and stack frames show
  `Greeter.jasync:8`. This uses JSR-45, the source-mapping attribute that JSP debugging has used for two decades: the
  compiler records, for every generated line, the source line it comes from, and writes that map into the class files.

Debugging asynchronous code has its own learning curve, and the tooling can't hide all of it:

- Variables used across an `await` live in a frame object. The Variables view shows them as `$frame > prefix` rather
  than as plain locals.
- After the first `await`, the frames below your code belong to the thread that completed the awaited stage, not to
  your caller. That is the nature of asynchronous execution; C# developers know the same effect.
- Stack traces printed by the JVM name the generated `.java` file. The generated code marks each state with a
  `// line N` comment pointing back to the source.

### Setting it up

The extension isn't on the Marketplace yet. Its VSIX is in the repository,
[vscode/dist/javaasync-0.9.0.vsix](https://github.com/pieroviano/JavaAsync/blob/main/vscode/dist/javaasync-0.9.0.vsix),
and installs with `code --install-extension javaasync-0.9.0.vsix`.

The extension needs Red Hat's Java extension, and the Debugger for Java and Test Runner for Java for running and
testing (the Extension Pack for Java has all three). Its language server needs a JDK 25 or later with the
`jdk.compiler` module. The extension looks for one in its own setting, then in the Java extension's settings and its
bundled runtime, then in `JAVA_HOME`. Your project itself can target an older release.

In a Maven project, add the JavaAsync Maven plugin so that `mvn` produces the same Java as the editor, put your
`.jasync` files in `src/main/jasync`, and open the folder:

```xml
<plugin>
    <groupId>javaasync</groupId>
    <artifactId>javaasync-maven-plugin</artifactId>
    <version>${javaasync.version}</version>
    <executions>
        <execution>
            <goals>
                <goal>generate</goal>
                <goal>inject-smap</goal>
            </goals>
        </execution>
    </executions>
</plugin>
```

A Gradle plugin covers Gradle builds. The
[VS Code guide](https://github.com/pieroviano/JavaAsync/blob/main/docs/vscode.md) has the full setup, including tests
written in `.jasync`.

### Prefer Eclipse?

The same features exist for Eclipse 2026-12. The JavaAsync plugin uses the same language server through LSP4E, the
Eclipse client for the Language Server Protocol:

- errors as you type, completion, hover and quick fixes in `.jasync` files;
- the generated Java written on save, so that JDT compiles it and Java callers see the async methods;
- generated files redirected to their `.jasync` source;
- breakpoints in `.jasync` files, through JDT's support for JSR-45 strata.

Eclipse compiles Java with its own compiler, ECJ, so the project's test suite also compiles all generated code with ECJ
and runs the behavior tests against it. m2e and Buildship set up Maven and Gradle projects. The plugin is installed
from an update site zip built in the repository; the
[Eclipse guide](https://github.com/pieroviano/JavaAsync/blob/main/docs/eclipse.md) has the details.

## The real advantages of async programming, honestly

The obvious question in 2026: Java 21 shipped virtual threads. Blocking code is cheap again. Why write asynchronous
code at all?

It's a fair challenge, and the answer is not "always". Here is what asynchronous code actually gives you, and when
virtual threads are the better tool.

### 1. Waiting costs nothing, on any thread model

An async method holds no thread while it waits. A request that spends 200 ms waiting on a downstream service spends
those 200 ms as a small object on the heap: a `$Frame` and a callback.

With platform threads that is a decisive advantage: ten thousand concurrent waits means ten thousand idle threads, or
a queue.

With virtual threads, the gap narrows a lot. A blocked virtual thread is also cheap. If your stack is blocking
JDBC-style code and you're on Java 21+, virtual threads give you most of this benefit **with no code changes**. That
is usually the right call.

### 2. Concurrency you can see in the code

Look at `loadDashboard` again: both requests start, and only then does the method wait. The concurrency is written in
the code, by starting several operations and awaiting them later. A blocking version would quietly run them in
sequence unless you add an executor and futures anyway.

Fan-out with `CompletableFuture.allOf` and `anyOf` works unchanged, because `await` accepts any `CompletionStage`:

```java
CompletableFuture<Price> a = quote(supplierA);
CompletableFuture<Price> b = quote(supplierB);
await CompletableFuture.allOf(a, b);
return cheaper(await a, await b);   // both complete: these awaits continue immediately
```

### 3. Using the async APIs you already have

Much of the Java ecosystem already speaks `CompletableFuture`: `java.net.http.HttpClient.sendAsync`, the AWS SDK v2
async clients, and many messaging and database drivers. Calling them from blocking code means wrapping every call in
`join()`. Calling them from callback code means the lambda chains above. `await` lets you consume them directly, with
ordinary control flow and ordinary exception handling. The same goes for streams on the JDK's own
`Flow.Publisher` interface, such as `SubmissionPublisher`: `for (await ...)` reads them with backpressure and
no adapter library.

### 4. Where blocking is not allowed at all

Some environments forbid blocking regardless of thread model: event loops such as Vert.x or Netty handlers, and UI
threads. There, the choice is between callbacks and something like `async`/`await`, and `async`/`await` is far
easier to get right.

### 5. Libraries that must not dictate the threading model

A library that exposes `CompletableFuture<T>` lets every caller decide how to wait: block, compose, or await. The
generated code uses only Java 8-era `CompletableFuture` APIs, so the async parts of a library don't require its users
to run Java 21 or virtual threads. They only need a JDK that accepts the rest of the library's code.

### What async does not give you, and what it costs

To be fair, async isn't free:

- **It is not parallelism.** `await` doesn't make CPU-bound work faster. Long computations between awaits occupy
  whichever thread is running the method. Submit them to your own executor and await the result.
- **Where the code continues matters.** JavaAsync never switches executors behind your back. After an `await`, the
  method continues on the thread that completed the stage. That is efficient and predictable once understood, but it
  can surprise someone used to UI frameworks that resume on the original thread. When the code after an `await` must
  run on a particular executor, say so: `String data = await fetch() on uiExecutor;` always continues as a task on
  `uiExecutor`, even when the stage was already complete.
- **Cancellation is cooperative.** Cancelling the returned future completes it, but doesn't interrupt the method
  body, just as cancelling a `CompletableFuture` doesn't interrupt the task behind it. A method declared
  `async(cancellable)` stops at its next `await`, which throws `CancellationException`, so `catch` and `finally` run.
  It's opt-in, because it changes what a `catch (RuntimeException e)` in existing code would see. Without it, pass a
  cancellation signal and check or await it.
- **The "function color" problem.** An async method returns a future, so its callers must await, compose or block.
  This is the same trade-off every `async`/`await` language makes.

A reasonable rule of thumb:

- **Virtual threads:** use them when your code is mostly blocking calls to blocking APIs, and you control the JDK
  version.
- **`async`/`await`:**
  - when you consume or provide `CompletableFuture`-based APIs;
  - when you run where blocking is forbidden;
  - when you want concurrency to be written in the code;
  - when a library must not decide the caller's threading model.

## How it was built: AI-assisted development

JavaAsync was developed with an AI coding assistant, Claude Code, working in the repository next to me. A compiler,
a language server, Maven and Gradle plugins, a VS Code extension and an Eclipse plugin is a lot of surface for one
person. The assistant made that scope realistic. It also made one thing more important than ever: a compiler that
is wrong in a subtle way is worse than no compiler at all, and generated code can look right and still be wrong.

The division of work was simple:

- **I own the decisions.** The language specification is the contract: what `await` means inside `finally`, where
  the code continues after an `await`, why cancellation is opt-in, which constructs are rejected instead of
  translated. The assistant proposes, implements and points out trade-offs; the specification records what was
  decided.
- **The assistant writes most of the code, against checks it cannot talk its way past.** A claim that something
  works counts only when a test shows it.

Those checks are the real product of the process, and they are worth copying for any AI-assisted project:

- **Equivalence with synchronous code.** `EquivalenceTest` runs each scenario twice: as generated async code, with
  futures that are already complete and with futures that complete later, and as the same code run synchronously.
  The results must match. This catches the bugs that matter in a state machine: a lost exception, a `finally` that
  runs twice, a wrong evaluation order.
- **Golden files.** The generated Java of the examples is committed and compared on every build, so any change in
  the output shows up in review as a diff of readable Java.
- **Two compilers.** All generated code is compiled with `javac -Xlint:all -Werror`, and with ECJ, the Eclipse
  compiler, by `EcjCompilationTest`.
- **Fuzzing and a large corpus.** An editor mostly sees broken code, so a fuzz test deletes, duplicates and cuts
  off tokens of valid inputs and checks that the analysis never fails internally. The grammar can also be checked
  against a large body of plain Java, such as the JDK's own sources.
- **Real IDEs, not mocks.** The VS Code tests start a real VS Code with Red Hat's Java extension and stop at a
  breakpoint in a `.jasync` file. The Eclipse tests run in a real workbench under Tycho, with m2e and Buildship
  projects.
- **Errors instead of guesses.** When a construct cannot be translated without changing its meaning, the rule is to
  reject it with a diagnostic code. That rule matters even more with an assistant: an honest error is easy to review,
  a clever approximation is not.

One habit came out of this that I would keep in any project: **the documentation says what was tested and what was
not.** The VS Code and Eclipse guides each end with a section listing what is covered by automated tests and what still
needs a check by hand, such as hot code replace in a `.jasync` file or the update site installed into a clean Eclipse.
An assistant is confident by default; writing down the limits keeps both of us honest, and tells users exactly how far
to trust each feature.

The history shows the same discipline: small commits, each one built and tested, so that every change of the
assistant can be reviewed, and reverted, on its own.

## Where JavaAsync stands

JavaAsync is young and says so:

- **Version 0.9.0** is in development:
  - the VS Code extension, the Eclipse plugin, the Maven and Gradle plugins, and source-level debugging in both IDEs;
  - async lambdas, also producing streams or marked `async(cancellable)`, and async methods in local and anonymous
    classes;
  - `await` in switch expressions, `yield` and `assert`, and in pattern switches;
  - `await … on executor`, and `async(cancellable)`;
  - asynchronous streams on `Flow.Publisher`, with `for (await …)` and `yield return`;
  - `CompletionStage<T>` and `Flow.Publisher<T>` as return types.
- **Not planned:** a virtual-thread backend that would turn `await` into a blocking wait. Plain virtual threads
  already serve blocking code well, as the section above argues.
- **Rejected on purpose:** a few uses of anonymous classes and intersection types kept across an `await`. They
  can't be translated without changing their meaning, so the compiler reports them with the reason.

The design choices are deliberately conservative:

- the output is plain, readable Java;
- there is no runtime library;
- `javac` remains the authority on types;
- when in doubt, the compiler reports an error rather than guessing.

If you have wished for `await` in Java, or have a `CompletableFuture` chain that nobody dares to touch, try it on one
method. The [repository](https://github.com/pieroviano/JavaAsync) has the language specification, a guide to using
Java's asynchronous APIs with `await`, and runnable examples.
