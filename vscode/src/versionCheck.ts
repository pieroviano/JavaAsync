// Compares the JavaAsync version that a project's build uses with the compiler bundled in the extension. No vscode API.

export interface BuildPluginVersion {
  kind: 'maven' | 'gradle';
  /** The declared version; undefined when the build file does not say (inherited, managed elsewhere, unresolved). */
  version: string | undefined;
}

/** The `javaasync-maven-plugin` version declared in a pom.xml, with `${property}` references resolved from its properties. */
export function mavenPluginVersion(pom: string): BuildPluginVersion | undefined {
  const text = pom.replace(/<!--[\s\S]*?-->/g, '');
  const plugin = /<plugin>(?:(?!<\/plugin>)[\s\S])*?<artifactId>\s*javaasync-maven-plugin\s*<\/artifactId>[\s\S]*?<\/plugin>/.exec(text);
  if (!plugin) {
    return undefined;
  }
  // The version element that is a direct child, not one inside <dependencies> or <executions>.
  const body = plugin[0].replace(/<(dependencies|executions|configuration)>[\s\S]*?<\/\1>/g, '');
  const raw = /<version>\s*([^<\s]+)\s*<\/version>/.exec(body)?.[1];
  return { kind: 'maven', version: raw === undefined ? undefined : resolveProperty(raw, text) };
}

function resolveProperty(value: string, pom: string): string | undefined {
  const reference = /^\$\{([^}]+)\}$/.exec(value);
  if (!reference) {
    return value;
  }
  const properties = /<properties>([\s\S]*?)<\/properties>/.exec(pom)?.[1] ?? '';
  const name = reference[1].replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const found = new RegExp(`<${name}>\\s*([^<\\s]+)\\s*</${name}>`).exec(properties)?.[1];
  return found && !found.startsWith('${') ? found : undefined;
}

/** The version of the `dev.javaasync` Gradle plugin in a build.gradle or build.gradle.kts `plugins { }` block. */
export function gradlePluginVersion(build: string): BuildPluginVersion | undefined {
  const text = build.replace(/\/\*[\s\S]*?\*\//g, '').replace(/^\s*\/\/.*$/gm, '');
  const declared = /id\s*\(?\s*['"]dev\.javaasync['"]\s*\)?(?:\s*version\s+['"]([^'"]+)['"])?/.exec(text);
  return declared ? { kind: 'gradle', version: declared[1] } : undefined;
}

export interface VersionMismatch {
  kind: 'maven' | 'gradle';
  project: string;
  declared: string;
  bundled: string;
}

/** A mismatch when both versions are known and differ. The build tool decides what the build produces. */
export function compareVersions(project: string, found: BuildPluginVersion | undefined, bundled: string | undefined): VersionMismatch | undefined {
  if (!found || !found.version || !bundled || bundled === 'dev' || found.version === bundled) {
    return undefined;
  }
  return { kind: found.kind, project, declared: found.version, bundled };
}

export function describeMismatch(m: VersionMismatch): string {
  const what = m.kind === 'maven' ? 'javaasync-maven-plugin' : 'the dev.javaasync Gradle plugin';
  return (
    `JavaAsync: ${m.project} builds with ${what} ${m.declared}, but the extension bundles compiler ${m.bundled}. ` +
    'The Java generated in the editor may differ from the Java of the build. Use the same version in both.'
  );
}
