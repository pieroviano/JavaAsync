import * as assert from 'assert';
import { compareVersions, describeMismatch, gradlePluginVersion, mavenPluginVersion } from '../../src/versionCheck';

const pom = (plugin: string, properties = '') => `<project>${properties}<build><plugins>${plugin}</plugins></build></project>`;

describe('version check', () => {
  it('reads the Maven plugin version, also from a property', () => {
    assert.deepStrictEqual(
      mavenPluginVersion(pom('<plugin><groupId>javaasync</groupId><artifactId>javaasync-maven-plugin</artifactId><version>0.1.0</version></plugin>')),
      { kind: 'maven', version: '0.1.0' },
    );
    assert.strictEqual(
      mavenPluginVersion(
        pom(
          '<plugin><artifactId>javaasync-maven-plugin</artifactId><version>${javaasync.version}</version></plugin>',
          '<properties><javaasync.version>0.3.0</javaasync.version></properties>',
        ),
      )?.version,
      '0.3.0',
    );
  });

  it('knows when the version is not stated', () => {
    assert.strictEqual(mavenPluginVersion(pom('<plugin><artifactId>javaasync-maven-plugin</artifactId></plugin>'))?.version, undefined);
    assert.strictEqual(mavenPluginVersion(pom('<plugin><artifactId>javaasync-maven-plugin</artifactId><version>${missing}</version></plugin>'))?.version, undefined);
    assert.strictEqual(mavenPluginVersion(pom('<plugin><artifactId>other</artifactId><version>1</version></plugin>')), undefined);
  });

  it('ignores versions of dependencies and comments inside the plugin', () => {
    const text = pom(
      '<plugin><artifactId>javaasync-maven-plugin</artifactId><dependencies><dependency><version>9.9</version></dependency></dependencies></plugin>' +
        '<!-- <plugin><artifactId>javaasync-maven-plugin</artifactId><version>8.8</version></plugin> -->',
    );
    assert.strictEqual(mavenPluginVersion(text)?.version, undefined);
  });

  it('does not take the version of another plugin as the one of ours', () => {
    const text = pom('<plugin><artifactId>a</artifactId><version>1</version></plugin><plugin><artifactId>javaasync-maven-plugin</artifactId><version>0.2.0</version></plugin>');
    assert.strictEqual(mavenPluginVersion(text)?.version, '0.2.0');
  });

  it('reads the Gradle plugin version from Groovy and Kotlin builds', () => {
    assert.strictEqual(gradlePluginVersion("plugins {\n  id 'java'\n  id 'dev.javaasync' version '0.1.0'\n}")?.version, '0.1.0');
    assert.strictEqual(gradlePluginVersion('plugins {\n  id("dev.javaasync") version "0.4.0"\n}')?.version, '0.4.0');
    assert.strictEqual(gradlePluginVersion("plugins { id 'dev.javaasync' }")?.version, undefined);
    assert.strictEqual(gradlePluginVersion("// id 'dev.javaasync' version '1'\nplugins { id 'java' }"), undefined);
  });

  it('reports only differing, known versions', () => {
    const maven = { kind: 'maven' as const, version: '0.1.0' };
    const mismatch = compareVersions('demo', maven, '0.2.0');
    assert.deepStrictEqual(mismatch, { kind: 'maven', project: 'demo', declared: '0.1.0', bundled: '0.2.0' });
    assert.ok(describeMismatch(mismatch!).includes('0.1.0') && describeMismatch(mismatch!).includes('0.2.0'));
    assert.strictEqual(compareVersions('demo', maven, '0.1.0'), undefined);
    assert.strictEqual(compareVersions('demo', { kind: 'gradle', version: undefined }, '0.2.0'), undefined);
    assert.strictEqual(compareVersions('demo', maven, undefined), undefined);
    assert.strictEqual(compareVersions('demo', maven, 'dev'), undefined);
    assert.strictEqual(compareVersions('demo', undefined, '0.2.0'), undefined);
  });
});
