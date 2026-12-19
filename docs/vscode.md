# JavaAsync in VS Code

This page covers debugging `.jasync` files in VS Code. Setup, settings and limits of the rest of the extension are
in [vscode/README.md](../vscode/README.md).

## Debugging

Requirements: the Java extension pack parts `redhat.java` and `vscjava.vscode-java-debug` (Debugger for Java).

### Breakpoints and stepping in `.jasync` files

Set a breakpoint in a `.jasync` file as in any file (the extension contributes the breakpoint type for the
`jasync` language), then run or debug the program as usual (Run and Debug, a `launch.json` entry of type `java`,
or the Test Explorer). The debugger stops in the `.jasync` file, and the stack frames show `Greeter.jasync:8`.

How it works: the compiler records, for every line of the generated Java, the `.jasync` line it comes from
(`Name.java.jasyncmap`). The same map is written as a JSR-45 `SourceDebugExtension` (SMAP) into the compiled
classes, with the default stratum `JavaAsync`. The Java debugger uses the default stratum, so it binds a breakpoint
of a `.jasync` line to the generated code and reports frames in the `.jasync` file.

- **Maven builds** (`mvn compile`, `mvn test`, CI): the plugin goals `inject-smap` and `inject-test-smap` write
  the SMAP into the classes (see [build-integration.md](build-integration.md)).
- **VS Code builds**: the Java server of the editor (ECJ in `redhat.java`) writes class files without an SMAP
  and writes them again whenever it recompiles. The JavaAsync language server therefore writes the SMAP
  into the classes in the build output. It does so
  - before every Java launch (the extension builds the workspace first, then asks the server, so a breakpoint
    binds when the program starts; setting `javaasync.debug.injectBeforeLaunch`), and
  - every 1.5 seconds in the background, which covers builds that run while you edit.

  Writing it again is safe and costs nothing when nothing changed.

A breakpoint set in the generated `.java` file does **not** bind, because the debugger uses the `.jasync`
line numbers of those classes. Set it in the `.jasync` file. If the program stops in a generated Java file anyway
(a class that has no SMAP yet), the extension opens the matching `.jasync` line; the setting
`javaasync.debug.openSourceWhenStoppedInGenerated` is `auto` (default), `ask` or `never`.

Stepping: every generated line is mapped, so a step always lands on a `.jasync` line. Step over a statement that
contains an `await` and you leave the method for a moment: the method suspends, the debugger continues in the
caller or in the completion code (a frame of the JDK, with no `.jasync` source), and the program stops again in
your method when something steps it back in. Put a breakpoint on the statement after the `await` to stop there
for sure.

### Variables: `$frame`

Locals and parameters that are used across an `await` are fields of a local class `$Frame`, in the variable
`$frame` (see the [language specification](language-spec.md#11-current-implementation-state-machines)). The Variables
view therefore shows them under `$frame`:

| In the source | In the Variables view |
|---|---|
| `String prefix` | `$frame` > `prefix` |
| a parameter `name` | `$frame` > `name` |
| the awaited value, before it is assigned | `$frame` > `$await0` |
| the state number | `$frame` > `$state` (0 is the start of the method; each `await` adds one) |
| the failure of an awaited stage | `$frame` > `$error` |

In the Debug Console, evaluate `$frame.prefix` (watch expressions work the same).
Flattening `$frame` into the locals is not done in this version; it would need a debug adapter proxy.

### Reading async stack frames

The body of an async method runs inside a lambda in the same class, called `lambda$<method>$N`. A stop in the
method shows frames like this (illustrative; the exact numbers and JDK frames vary):

```
Greeter.lambda$greetAsync$0()   Greeter.jasync:8     <- your code
CompletableFuture.uniWhenComplete / postComplete ... <- the completion of the awaited stage
...ForkJoinPool / thread pool frames
```

- The first frame is your code. The frames below are the thread that completed the awaited stage, not the caller of
  the async method. The caller's stack is gone once the method suspended at its first `await`; VS Code
  cannot rebuild a logical "async call stack" in this version.
- Before the first `await`, the code runs synchronously inside the call, so the caller is below it.
- To see who started the call, set a breakpoint in the caller, or log at the start of the method.
- Stack traces that the JVM prints (exceptions, `Thread.dumpStack`) do not use the SMAP: they show the generated
  `Greeter.java` and its line numbers. The `// line N` comments in the generated file give the `.jasync` line, and the
  banner of the generated file opens the source.

### What was tested and what was not

Tested automatically:
- the SMAP text, with golden files (`javaasync-compiler`);
- the debugger side with JDI, the interface the Java debugger is built on (`javaasync-language-server`,
  `SmapDebugTest`): a breakpoint set by `.jasync` line binds, the frames report `App.jasync` with its project-relative path,
  steps stay on mapped `.jasync` lines and reach the next statement, a build that drops the SMAP is repaired, and without
  the SMAP a `.jasync` breakpoint does not bind;
- in a real VS Code with `redhat.java` and the Java debugger (`vscode/test/suite`): a breakpoint in `Greeter.jasync` stops
  the program there, with the `.jasync` path and line in the stack trace;
- the logic that reads stop events and generated files (`vscode/test/unit/debugMapping.test.ts`).

Needs a manual check (not tested): stepping over and into an `await` in the VS Code UI, exception breakpoints,
hot code replace of an edited `.jasync` file, conditional breakpoints and logpoints, Linux and macOS, and Gradle
projects. Hot code replace in particular: the SMAP is written after the build, so the classes that the debugger
re-defines are the ones the server has already changed; whether a redefinition keeps or drops the map is not verified.
