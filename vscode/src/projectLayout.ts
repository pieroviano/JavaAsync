// Where the project of a .jasync file starts. No dependency on the VS Code API.
import * as fs from 'fs';
import * as path from 'path';

const BUILD_FILES = ['pom.xml', 'build.gradle', 'build.gradle.kts', 'settings.gradle', 'settings.gradle.kts', '.classpath'];

export function hasBuildFile(dir: string): boolean {
  return BUILD_FILES.some((f) => fs.existsSync(path.join(dir, f)));
}

/** True for a folder with a Maven or Gradle build or an Eclipse project: Java builds it, not us. */
export function isManaged(dir: string): boolean {
  return hasBuildFile(dir);
}

/** The nearest folder above the file, up to `stop`, that has a build file; `stop` if there is none. */
export function findProjectDir(file: string, stop: string): string {
  const top = path.resolve(stop);
  let dir = path.dirname(path.resolve(file));
  while (dir.startsWith(top)) {
    if (hasBuildFile(dir)) {
      return dir;
    }
    const parent = path.dirname(dir);
    if (parent === dir) {
      break;
    }
    dir = parent;
  }
  return top;
}

/** Groups files by project folder; the first file of each group stands for it. */
export function groupByProject(files: string[], stops: string[]): Map<string, string[]> {
  const groups = new Map<string, string[]>();
  for (const file of files) {
    const stop = stops.filter((s) => path.resolve(file).startsWith(path.resolve(s))).sort((a, b) => b.length - a.length)[0];
    if (!stop) {
      continue;
    }
    const dir = findProjectDir(file, stop);
    const list = groups.get(dir) ?? [];
    list.push(file);
    groups.set(dir, list);
  }
  return groups;
}

/** True for a Gradle project that is not also a Maven one. */
export function isGradle(dir: string): boolean {
  return !fs.existsSync(path.join(dir, 'pom.xml')) && ['build.gradle', 'build.gradle.kts', 'settings.gradle', 'settings.gradle.kts'].some((f) => fs.existsSync(path.join(dir, f)));
}

/** Where the Gradle plugin writes the generated Java (the Maven plugin writes to target/): main and test. */
export function gradleGeneratedRoots(dir: string): { generatedRoot: string; testGeneratedRoot: string } {
  return {
    generatedRoot: path.join(dir, 'build', 'generated-sources', 'javaasync'),
    testGeneratedRoot: path.join(dir, 'build', 'generated-test-sources', 'javaasync'),
  };
}

/** The folders below `root` (itself included) that exist, depth first. */
export function listFolders(root: string): string[] {
  const result: string[] = [];
  const visit = (dir: string) => {
    let entries: fs.Dirent[];
    try {
      entries = fs.readdirSync(dir, { withFileTypes: true });
    } catch {
      return;
    }
    result.push(dir);
    for (const e of entries) {
      if (e.isDirectory()) {
        visit(path.join(dir, e.name));
      }
    }
  };
  visit(root);
  return result;
}
