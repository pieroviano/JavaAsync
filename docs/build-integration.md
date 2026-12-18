# Build integration

How to use `.jasync` files in a Maven build. The plugin translates them to Java before `javac` runs,
so the rest of the build (compilation, tests, packaging) is the normal Maven lifecycle, and `.java`
and `.jasync` files can use each other in the same module.

Gradle is not supported yet. Run the command-line tool from a Gradle task for now (see the README).

## Requirements

- Maven 3.9 or later, running on a **JDK 25 or later**. The translator runs inside Maven's JVM, and it
  type-checks the code with `javac` (`jdk.compiler`), so a JRE does not work.
- The generated code needs nothing newer than the code you wrote: `maven.compiler.release` can be lower than 25
  (the integration tests build with `release` 17).

## Usage

```xml
<plugin>
  <groupId>javaasync</groupId>
  <artifactId>javaasync-maven-plugin</artifactId>
  <version>0.2.0-SNAPSHOT</version>
  <executions>
    <execution>
      <goals>
        <goal>generate</goal>
        <goal>generate-test</goal>
        <goal>inject-smap</goal>
        <goal>inject-test-smap</goal>
      </goals>
    </execution>
  </executions>
</plugin>
```

Put the sources in `src/main/jasync` and `src/test/jasync`, in the folders of their packages. A project with
only main sources needs only `generate` and `inject-smap`. The plugin is not published yet: install it with
`./mvnw install` in this repository.

| Goal               | Default phase           | What it does |
|--------------------|-------------------------|--------------|
| `generate`         | `generate-sources`      | Translates `src/main/jasync` to `target/generated-sources/javaasync` and adds that folder to the compile source roots. |
| `generate-test`    | `generate-test-sources` | The same for `src/test/jasync` and `target/generated-test-sources/javaasync` (test source roots). |
| `inject-smap`      | `process-classes`       | Writes the debug information of the generated files into the class files, so that debuggers show `.jasync` files and lines. |
| `inject-test-smap` | `process-test-classes`  | The same for the test classes. |

### Parameters

| Parameter                              | Goal                | Default                                                 |
|----------------------------------------|---------------------|---------------------------------------------------------|
| `sourceDirectory`                      | `generate*`         | `src/main/jasync` (`src/test/jasync` for tests)         |
| `outputDirectory`                      | `generate*`         | `target/generated-sources/javaasync` (`generated-test-sources` for tests) |
| `encoding`                             | `generate*`         | `project.build.sourceEncoding`, else UTF-8              |
| `useSourcePath` (`javaasync.useSourcePath`) | `generate*`    | `true`, see below                                       |
| `skip` (`javaasync.skip`)              | all                 | `false`                                                 |
| `generatedDirectory`, `classesDirectory` | `inject-*smap`    | the defaults of the matching `generate*` goal and of `project.build.outputDirectory` / `testOutputDirectory` |

## What the plugin does

**Class path and Java sources of the module.** A `.jasync` file is checked against the compile class path of the
project (the test class path for `generate-test`). It may also use classes of the same module that are only
`.java` files, which are not compiled yet when the sources are translated: the plugin puts the project's source
roots on `javac`'s source path, and `javac` reads a file there when a type in it is used. The files read this way
must compile with what is on the class path. If they depend on code that an annotation processor generates, set
`useSourcePath` to `false` (or avoid using them from `.jasync` files).

**Incremental.** The plugin translates again only when something it depends on changed: a `.jasync` file
(size or time), a class path entry, a `.java` file of the source path, the plugin version or the encoding. It
remembers this in `target/javaasync/generate.properties` (`generate-test.properties`). A file is rewritten only if
its content differs, so unchanged outputs keep their time and the Java compiler does not rebuild them. Outputs of
`.jasync` files that were deleted or renamed are removed, with their empty folders. All files are translated
together, because they may refer to each other.

**Errors.** Errors are printed like `javac`'s (`path:line:column: error: JA0001: message`), the goal fails,
and the Java files from the last good run stay in place. Nothing is written for a run with errors.

**Files written** next to each generated `Name.java`:

- `Name.java.jasyncmap`: the source map as JSON (generated line to `.jasync` line), for tools;
- `Name.java.smap`: the JSR-45 text that `inject-smap` writes into the class files.

Neither is compiled or packaged.

## Debugging

`inject-smap` adds a `SourceDebugExtension` attribute to every class compiled from a generated file (the
class and its nested and local classes). Its default stratum is `JavaAsync`, and the source path is relative to the
project folder (`src/main/jasync/demo/Hello.jasync`). Every generated line is mapped. A Java debugger that
supports JSR-45, such as the one in VS Code and Eclipse, then shows `.jasync` files and lines in stack frames, and
breakpoints in `.jasync` files bind. A class file that already has this exact attribute is not rewritten, so
the step is repeatable.

Without the goal the program still runs and debugs, but frames show the generated `.java` files.

## Eclipse, VS Code (m2e)

The plugin embeds `META-INF/m2e/lifecycle-mapping-metadata.xml`. With it, m2e (used by Eclipse and by the
Java extension of VS Code) runs `generate` and `generate-test` when it imports the project and on every
incremental build, and reports errors as problems on the `.jasync` file. The generated folders are source
roots of the project, so `.java` files that call async methods compile without errors. The `inject-*smap` goals
are ignored by m2e, because the IDE writes its own class files; the JavaAsync VS Code extension adds the
debug information there.

## Tests of the plugin

`./mvnw verify` in this repository runs, for the plugin module:

- unit tests of the generator (incremental behavior, removal of stale outputs, errors, source path) and of
  the SMAP injector;
- integration tests with `maven-invoker-plugin` in `javaasync-maven-plugin/src/it`: `mixed` is a project with
  `.java` and `.jasync` sources in main and test, built twice with `-Xlint:all -Werror` and `mvn test`
  (its tests read the `SourceDebugExtension` of the classes); `broken` checks the error report.
  They run against the plugin that was just built, in `target/local-repo`; everything else comes from the
  normal local repository. `-Dinvoker.skip=true` skips them.
