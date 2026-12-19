import * as assert from 'assert';
import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import { findProjectDir, gradleGeneratedRoots, groupByProject, isGradle, isManaged } from '../../src/projectLayout';

describe('project layout', () => {
  let root: string;
  beforeEach(() => {
    root = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'javaasync-layout-')));
  });
  afterEach(() => {
    fs.rmSync(root, { recursive: true, force: true });
  });

  it('finds the nearest folder with a build file', () => {
    const module = path.join(root, 'modules', 'a');
    fs.mkdirSync(path.join(module, 'src', 'main', 'jasync'), { recursive: true });
    fs.writeFileSync(path.join(module, 'pom.xml'), '<project/>');
    fs.writeFileSync(path.join(root, 'pom.xml'), '<project/>');
    const file = path.join(module, 'src', 'main', 'jasync', 'A.jasync');
    assert.strictEqual(findProjectDir(file, root), module);
    assert.strictEqual(findProjectDir(path.join(root, 'B.jasync'), root), root);
    assert.ok(isManaged(module));
  });

  it('uses the workspace folder when there is no build file', () => {
    fs.mkdirSync(path.join(root, 'x'));
    assert.strictEqual(findProjectDir(path.join(root, 'x', 'C.jasync'), root), root);
    assert.ok(!isManaged(root));
  });

  it('groups files by project', () => {
    const a = path.join(root, 'a');
    const b = path.join(root, 'b');
    fs.mkdirSync(a);
    fs.mkdirSync(b);
    fs.writeFileSync(path.join(a, 'pom.xml'), '');
    fs.writeFileSync(path.join(b, 'pom.xml'), '');
    const groups = groupByProject([path.join(a, 'one.jasync'), path.join(a, 'two.jasync'), path.join(b, 'three.jasync')], [root]);
    assert.deepStrictEqual([...groups.keys()].sort(), [a, b].sort());
    assert.strictEqual(groups.get(a)?.length, 2);
  });
});

describe('gradle layout', () => {
  it('recognizes Gradle projects that are not Maven ones, and names the generated folders', () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'jasync-gradle-'));
    try {
      assert.ok(!isGradle(dir));
      fs.writeFileSync(path.join(dir, 'build.gradle.kts'), '');
      assert.ok(isGradle(dir));
      fs.writeFileSync(path.join(dir, 'pom.xml'), '');
      assert.ok(!isGradle(dir));
      const roots = gradleGeneratedRoots(dir);
      assert.ok(roots.generatedRoot.replace(/\\/g, '/').endsWith('build/generated-sources/javaasync'));
      assert.ok(roots.testGeneratedRoot.replace(/\\/g, '/').endsWith('build/generated-test-sources/javaasync'));
    } finally {
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });
});
