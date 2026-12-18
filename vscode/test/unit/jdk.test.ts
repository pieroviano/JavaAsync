import * as assert from 'assert';
import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import { checkJdk, describeFailure, parseMajor, readRelease, resolveJdk } from '../../src/jdk';

const exe = process.platform === 'win32' ? 'java.exe' : 'java';
const javac = process.platform === 'win32' ? 'javac.exe' : 'javac';

function fakeRuntime(root: string, name: string, release: string | undefined, withJavac = false): string {
  const home = path.join(root, name);
  fs.mkdirSync(path.join(home, 'bin'), { recursive: true });
  fs.writeFileSync(path.join(home, 'bin', exe), '');
  if (withJavac) {
    fs.writeFileSync(path.join(home, 'bin', javac), '');
  }
  if (release !== undefined) {
    fs.writeFileSync(path.join(home, 'release'), release);
  }
  return home;
}

const JDK25 = 'JAVA_VERSION="25.0.5"\nMODULES="java.base java.logging jdk.compiler jdk.jdeps"\n';

describe('jdk discovery', () => {
  let root: string;
  beforeEach(() => {
    root = fs.mkdtempSync(path.join(os.tmpdir(), 'javaasync-jdk-'));
  });
  afterEach(() => {
    fs.rmSync(root, { recursive: true, force: true });
  });

  it('parses java versions', () => {
    assert.strictEqual(parseMajor('25.0.5'), 25);
    assert.strictEqual(parseMajor('25'), 25);
    assert.strictEqual(parseMajor('17.0.21.1'), 17);
    assert.strictEqual(parseMajor('1.8.0_402'), 8);
    assert.strictEqual(parseMajor('x'), undefined);
  });

  it('reads the release file', () => {
    const home = fakeRuntime(root, 'a', JDK25);
    assert.deepStrictEqual(readRelease(home), { version: 25, modules: ['java.base', 'java.logging', 'jdk.compiler', 'jdk.jdeps'] });
    assert.deepStrictEqual(readRelease(path.join(root, 'missing')), {});
  });

  it('accepts a JDK 25 with the compiler module', () => {
    const home = fakeRuntime(root, 'jdk25', JDK25);
    const result = checkJdk(home, 'test');
    assert.ok(typeof result !== 'string');
    assert.strictEqual(result.version, 25);
  });

  it('rejects old runtimes, runtimes without jdk.compiler and folders that are not runtimes', () => {
    assert.match(String(checkJdk(fakeRuntime(root, 'old', 'JAVA_VERSION="17.0.1"\nMODULES="jdk.compiler"\n'), 't')), /too old/);
    assert.match(String(checkJdk(fakeRuntime(root, 'jre', 'JAVA_VERSION="25.0.1"\nMODULES="java.base"\n'), 't')), /jdk\.compiler/);
    assert.match(String(checkJdk(path.join(root, 'nothing'), 't')), /no bin/);
    assert.match(String(checkJdk(fakeRuntime(root, 'norelease', undefined), 't')), /release file/);
  });

  it('without a MODULES entry, needs javac', () => {
    assert.match(String(checkJdk(fakeRuntime(root, 'nomod', 'JAVA_VERSION="25.0.1"\n'), 't')), /no javac/);
    assert.ok(typeof checkJdk(fakeRuntime(root, 'nomod2', 'JAVA_VERSION="25.0.1"\n', true), 't') !== 'string');
  });

  it('uses the places in the documented order', () => {
    const configured = fakeRuntime(root, 'configured', JDK25);
    const jdtls = fakeRuntime(root, 'jdtls', JDK25);
    const redhat = path.join(root, 'redhat');
    fakeRuntime(redhat, path.join('jre', '25.0.5.1-x'), JDK25);
    const javaHome = fakeRuntime(root, 'javahome', JDK25);
    const env = { JAVA_HOME: javaHome };

    const order = (options: Partial<Parameters<typeof resolveJdk>[0]>) =>
      resolveJdk({ env, configured, jdtlsJavaHome: jdtls, redhatJavaPath: redhat, ...options });

    assert.strictEqual(order({}).jdk?.source, 'javaasync.jdk.home');
    assert.strictEqual(order({ configured: null }).jdk?.source, 'java.jdt.ls.java.home');
    assert.strictEqual(order({ configured: null, jdtlsJavaHome: '' }).jdk?.source, 'the runtime embedded in redhat.java');
    assert.strictEqual(order({ configured: null, jdtlsJavaHome: null, redhatJavaPath: null }).jdk?.source, 'JAVA_HOME');
  });

  it('skips an unusable choice and says why', () => {
    const old = fakeRuntime(root, 'old', 'JAVA_VERSION="21"\nMODULES="jdk.compiler"\n');
    const good = fakeRuntime(root, 'good', JDK25);
    const result = resolveJdk({ env: { JAVA_HOME: good }, configured: old });
    assert.strictEqual(result.jdk?.home, good);
    assert.strictEqual(result.tried.length, 1);
    assert.match(result.tried[0].reason, /too old/);
  });

  it('describes the failure when nothing is usable', () => {
    const result = resolveJdk({ env: {}, configured: path.join(root, 'nope') });
    assert.strictEqual(result.jdk, undefined);
    assert.match(describeFailure(result.tried), /javaasync\.jdk\.home/);
    assert.match(describeFailure([]), /None was configured/);
  });
});
