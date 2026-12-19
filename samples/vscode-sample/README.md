# VS Code sample

A small Maven project to try the JavaAsync extension: an async class in `src/main/jasync`, a Java class that calls
it, and a JUnit test written in `src/test/jasync`.

1. Build and install the plugin (once, in the repository root, with JDK 25): `./mvnw install -DskipTests`.
   Install the extension from a VSIX (see [docs/vscode.md](../../docs/vscode.md)).
2. Open this folder in VS Code (`code samples/vscode-sample`) and wait for the Java extension to import the project.
3. Things to try:
   - Open `Greeter.jasync`: errors appear as you type; hover `await`; Ctrl+click `supplyAsync` (opens the JDK class);
     Shift+F12 on `greetAsync` (references from `Main.java`); right-click, "Show Call Hierarchy".
   - Save the file: the Java appears in `target/generated-sources/javaasync`; run **JavaAsync: Show Generated Java**.
   - Set a breakpoint on `return prefix + name;` and press F5: the program stops in the `.jasync` file.
   - Open the Testing view: `greetsTwice` is listed (under the generated Java file); run it.
4. The same build on the command line: `../../mvnw verify`.
