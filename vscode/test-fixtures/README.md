# Test fixtures

`maven-project` is a small Maven project with a `.jasync` file and a Java class that calls it. The extension
tests copy it to a temporary folder before they use it. The project needs `javaasync-maven-plugin` in the local
Maven repository: `./mvnw install -DskipTests` in the repository root.
