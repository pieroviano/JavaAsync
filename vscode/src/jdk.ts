// Finds a Java runtime for the language server (plan, spike S5). No dependency on the VS Code API.
import * as fs from 'fs';
import * as path from 'path';

export const MIN_JAVA_VERSION = 25;

export interface JdkInfo {
  home: string;
  java: string;
  version: number;
  /** Which of the places (setting, embedded runtime, ...) it came from. */
  source: string;
}

export interface Rejected {
  source: string;
  home: string;
  reason: string;
}

export interface ResolveOptions {
  /** javaasync.jdk.home */
  configured?: string | null;
  /** java.jdt.ls.java.home */
  jdtlsJavaHome?: string | null;
  /** The install folder of redhat.java, whose runtime may be embedded in it. */
  redhatJavaPath?: string | null;
  env: NodeJS.ProcessEnv;
  minVersion?: number;
}

export interface Release {
  version?: number;
  modules?: string[];
}

/** The major version in a JAVA_VERSION value: "25.0.5" gives 25, "1.8.0_402" gives 8. */
export function parseMajor(value: string): number | undefined {
  const m = /^(\d+)(?:\.(\d+))?/.exec(value.trim());
  if (!m) {
    return undefined;
  }
  const first = Number(m[1]);
  return first === 1 && m[2] !== undefined ? Number(m[2]) : first;
}

/** Reads the `release` file of a runtime; the fields that it lacks are undefined. */
export function readRelease(home: string): Release {
  let text: string;
  try {
    text = fs.readFileSync(path.join(home, 'release'), 'utf8');
  } catch {
    return {};
  }
  const field = (name: string): string | undefined => {
    const m = new RegExp(`^${name}=(?:"([^"]*)"|(.*))$`, 'm').exec(text);
    return m ? (m[1] ?? m[2]).trim() : undefined;
  };
  const version = field('JAVA_VERSION');
  const modules = field('MODULES');
  return {
    version: version === undefined ? undefined : parseMajor(version),
    modules: modules === undefined ? undefined : modules.split(/\s+/).filter(Boolean),
  };
}

function javaExecutable(home: string): string {
  return path.join(home, 'bin', process.platform === 'win32' ? 'java.exe' : 'java');
}

/** Checks that a folder is a runtime that can run the server: new enough, and with the compiler module. */
export function checkJdk(home: string, source: string, minVersion = MIN_JAVA_VERSION): JdkInfo | string {
  const java = javaExecutable(home);
  if (!fs.existsSync(java)) {
    return `no ${path.join('bin', path.basename(java))} in it`;
  }
  const release = readRelease(home);
  if (release.version === undefined) {
    return 'no readable release file, so the Java version is unknown';
  }
  if (release.version < minVersion) {
    return `Java ${release.version} is too old, the server needs Java ${minVersion} or later`;
  }
  if (release.modules !== undefined) {
    if (!release.modules.includes('jdk.compiler')) {
      return 'it is a runtime without the jdk.compiler module (a JRE, not a JDK)';
    }
  } else if (!fs.existsSync(path.join(home, 'bin', process.platform === 'win32' ? 'javac.exe' : 'javac'))) {
    return 'no javac in it: it is not a JDK';
  }
  return { home, java, version: release.version, source };
}

/** The runtimes embedded in redhat.java: `<extension>/jre/<name>`. Only the platform-specific packages have one. */
export function embeddedRuntimes(redhatJavaPath: string): string[] {
  const jre = path.join(redhatJavaPath, 'jre');
  try {
    return fs
      .readdirSync(jre, { withFileTypes: true })
      .filter((e) => e.isDirectory())
      .map((e) => path.join(jre, e.name))
      .sort()
      .reverse();
  } catch {
    return [];
  }
}

/**
 * The first usable runtime, in this order: the setting `javaasync.jdk.home`, `java.jdt.ls.java.home`, the runtime
 * embedded in redhat.java, `JAVA_HOME`. `tried` tells why each of the others was not used.
 */
export function resolveJdk(options: ResolveOptions): { jdk?: JdkInfo; tried: Rejected[] } {
  const candidates: { source: string; home: string }[] = [];
  const add = (source: string, home?: string | null) => {
    if (home && home.trim()) {
      candidates.push({ source, home: home.trim() });
    }
  };
  add('javaasync.jdk.home', options.configured);
  add('java.jdt.ls.java.home', options.jdtlsJavaHome);
  if (options.redhatJavaPath) {
    for (const home of embeddedRuntimes(options.redhatJavaPath)) {
      add('the runtime embedded in redhat.java', home);
    }
  }
  add('JAVA_HOME', options.env.JAVA_HOME);

  const tried: Rejected[] = [];
  for (const c of candidates) {
    const result = checkJdk(c.home, c.source, options.minVersion);
    if (typeof result === 'string') {
      tried.push({ ...c, reason: result });
    } else {
      return { jdk: result, tried };
    }
  }
  return { tried };
}

export function describeFailure(tried: Rejected[], minVersion = MIN_JAVA_VERSION): string {
  const list = tried.map((t) => `${t.source} (${t.home}): ${t.reason}`).join('; ');
  return (
    `JavaAsync needs a JDK ${minVersion} or later to run its language server.` +
    (list ? ` Tried: ${list}.` : ' None was configured or found.') +
    ' Set "javaasync.jdk.home".'
  );
}
