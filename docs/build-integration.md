# Build integration

How to use `.jasync` files in a Maven build. The plugin translates them to Java before `javac` runs,
so the rest of the build (compilation, tests, packaging) is the normal Maven lifecycle, and `.java`
and `.jasync` files can use each other in the same module.

For Gradle, see [Gradle](#gradle) below: the plugin `dev.javaasync` does the same for a Gradle build.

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
  <version>0.9.0-SNAPSHOT</version>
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
are ignored by m2e, because the IDE writes its own class files; the JavaAsync VS Code extension and the
JavaAsync Eclipse plugin (a builder that runs after the Java builder) add the debug information there.

## Tests of the plugin

`./mvnw verify` in this repository runs, for the plugin module:

- unit tests of the generator (incremental behavior, removal of stale outputs, errors, source path) and of
  the SMAP injector;
- integration tests with `maven-invoker-plugin` in `javaasync-maven-plugin/src/it`: `mixed` is a project with
  `.java` and `.jasync` sources in main and test, built twice with `-Xlint:all -Werror` and `mvn test`
  (its tests read the `SourceDebugExtension` of the classes); `broken` checks the error report.
  They run against the plugin that was just built, in `target/local-repo`; everything else comes from the
  normal local repository. `-Dinvoker.skip=true` skips them.

## Gradle

The Gradle plugin `dev.javaasync` (module `javaasync-gradle-plugin`, a separate Gradle build with its own wrapper, not part
of the Maven reactor) does for Gradle what the Maven plugin does:

```groovy
plugins {
    id 'java'
    id 'dev.javaasync' version '0.9.0-SNAPSHOT'
}
```

- For every source set it adds the task `generate<Set>Jasync` (`generateJasync` for `main`, `generateTestJasync` for
  `test`). It translates `src/<set>/jasync` to `build/generated-sources/javaasync` (`build/generated-test-sources/javaasync`
  for `test`) and adds that folder to the Java sources of the set, so `compileJava` runs after it. Next to each file it
  writes `Name.java.jasyncmap` and `Name.java.smap`, as the Maven plugin does.
- After `compileJava` (an action of that task) it writes the SMAP into the class files, so debuggers show `.jasync` files and
  lines. It is repeatable and runs after an incremental compile too.
- The class path of the generation is the set's `compileClasspath` (for `test`, with the main classes); the Java sources of
  the set are passed as a source path, so a `.jasync` file can use a `.java` class of the same project.
- Up to date checks are Gradle's: sources, class path and Java sources are inputs. The output folder is emptied before each run,
  so the output of a deleted source goes away. Errors fail the task with `file:line:col: error: JAxxxx: message`.
- The plugin applies the `eclipse` plugin and registers its tasks as `eclipse.synchronizationTasks`, so that Buildship (the Gradle
  import of the Java extension) runs them before it reads the source folders. **This was not run in VS Code.**
- The VS Code extension recognizes a Gradle project (no `pom.xml`, a `build.gradle[.kts]`) and sends these generated folders to
  the language server.

The plugin depends on `javaasync:javaasync-compiler` and `javaasync:javaasync-smap`, which come from the local Maven
repository until they are published (`./mvnw install -DskipTests` in the repository root). Tests: `cd javaasync-gradle-plugin
&& ./gradlew test` runs Gradle TestKit builds of a small project (generation before compile, SMAP in the classes of main and
test, up to date and regeneration, removal of a deleted source's output, the error report, a project without sources, the
Eclipse synchronization tasks). Gradle 9.9.4 on JDK 25 was used; other Gradle versions were not tried.

## Eclipse, VS Code and the generated test folder

m2e makes `target/generated-sources/javaasync` a source folder when it runs `generate`, but it does not do so for the test
folder of `generate-test` (observed with the Java extension 1.59.0). Add the folder with the build-helper plugin, as in
[samples/vscode-sample/pom.xml](../samples/vscode-sample/pom.xml):

```xml
<plugin>
    <groupId>org.codehaus.mojo</groupId>
    <artifactId>build-helper-maven-plugin</artifactId>
    <version>3.6.0</version>
    <executions>
        <execution>
            <id>add-jasync-test-source</id>
            <phase>generate-test-sources</phase>
            <goals><goal>add-test-source</goal></goals>
            <configuration>
                <sources><source>${project.build.directory}/generated-test-sources/javaasync</source></sources>
            </configuration>
        </execution>
    </executions>
</plugin>
```

Maven itself does not need it (it registers the folder, and adding it twice does nothing).

## Eclipse: m2e, Buildship and plain projects

The JavaAsync plugin for Eclipse ([eclipse.md](eclipse.md)) sends the layout of every
Java project that has `.jasync` files to the language server (`javaasync/configure`): the class path and the Java source folders from
JDT's resolved class path, the generated folders, the output folders of the project, and the release from the project's compiler
compliance. It sends it again when a class path changes. The server writes the generated Java on save; the plugin then refreshes the
generated folders and marks the files derived, so that JDT builds them at once and Eclipse warns before they are edited.

- **Maven (m2e).** m2e runs `generate` and `generate-test` on import and on incremental builds, and makes
  `target/generated-sources/javaasync` a source folder. The test folder `target/generated-test-sources/javaasync` is a source folder
  only with the `build-helper-maven-plugin` goal `add-test-source`, as described in
  [Eclipse, VS Code and the generated test folder](#eclipse-vs-code-and-the-generated-test-folder). The plugin puts a warning on the
  `pom.xml` (Problems view) when `src/test/jasync` exists and the folder is not a source folder. Run Maven > Update Project after
  adding the plugin.
- **Gradle (Buildship).** Buildship makes `build/generated-sources/javaasync` and `build/generated-test-sources/javaasync` source
  folders, with the outputs `bin/main` and `bin/test`. A JDT build does not run Gradle, so in the IDE the generated Java comes from the
  language server (generate on save); Gradle writes the same files in a Gradle build. To use a SNAPSHOT of the plugin, `settings.gradle`
  needs `pluginManagement { repositories { mavenLocal(); gradlePluginPortal() } }`.
- **A project without `pom.xml` or Gradle build file.** The plugin adds `target/generated-sources/javaasync` (and the test folder, if
  `src/test/jasync` exists) as source folders, unless the preference *Add the generated folders to the source paths* is off.
- **Warnings of the Eclipse compiler.** The generated code compiles with ECJ with no errors, but ECJ reports optional warnings ("The
  value of the field `$Frame.x` is not used"). The plugin sets the class path attribute `ignore_optional_problems` on the generated
  source folders, which hides them. m2e and Buildship rewrite the class path entries on Update Project and on synchronize; the plugin
  puts the attribute back as soon as it sees the change (both were tested).
- **Version check.** A project that builds with another version of the Maven or Gradle plugin than the bundled compiler gets a warning on
  its `pom.xml` or `build.gradle[.kts]`; the preference *Warn when the build plugin version differs from the bundled compiler* turns it off.
- **Known side effects of m2e.** m2e puts a "Failed to execute mojo" problem on the `pom.xml` when the plugin reports an error in a
  `.jasync` file; it duplicates the problem that the editor shows on the `.jasync` file, and is not filtered. On the first import with
  *Build automatically* off, the `generate-test` goal can report a transient error that goes away with the first build.
- **Regenerate All** fails for a file when it, or a file that it uses, has errors: the server generates a file only if every `.jasync` file
  it needs is free of errors. The command names those files.
