import * as assert from 'assert';
import { StopWatcher, generatedSourceNameIn, mayBeGenerated, parseOpenSourceMode } from '../../src/debugMapping';

const stopped = { type: 'event', event: 'stopped', body: { reason: 'breakpoint' } };
const stack = (path: string | undefined, line = 7) => ({
  type: 'response',
  command: 'stackTrace',
  success: true,
  body: { stackFrames: [{ id: 1, name: 'f', line, source: path ? { path } : undefined }] },
});

describe('debug stop watcher', () => {
  it('reports the top frame of the first stack trace after a stop', () => {
    const w = new StopWatcher();
    assert.strictEqual(w.onMessage(stack('/p/A.java')), undefined, 'not stopped yet');
    assert.strictEqual(w.onMessage(stopped), undefined);
    assert.deepStrictEqual(w.onMessage(stack('/p/Greeter.jasync', 8)), { path: '/p/Greeter.jasync', line: 8 });
    assert.strictEqual(w.onMessage(stack('/p/Other.java')), undefined, 'only once per stop');
  });

  it('forgets the stop when the program continues', () => {
    const w = new StopWatcher();
    w.onMessage(stopped);
    w.onMessage({ type: 'event', event: 'continued' });
    assert.strictEqual(w.onMessage(stack('/p/A.java')), undefined);
    w.onMessage(stopped);
    assert.ok(w.onMessage(stack('/p/A.java')));
  });

  it('ignores failed responses, frames without a source and garbage', () => {
    const w = new StopWatcher();
    w.onMessage(stopped);
    assert.strictEqual(w.onMessage({ type: 'response', command: 'stackTrace', success: false }), undefined);
    assert.strictEqual(w.onMessage(stack(undefined)), undefined);
    assert.strictEqual(w.onMessage(undefined), undefined);
    assert.strictEqual(w.onMessage('x'), undefined);
  });
});

describe('generated file detection', () => {
  it('reads the source name from the marker', () => {
    assert.strictEqual(generatedSourceNameIn('package demo;\n// @javaasync-generated source=Greeter.jasync\n'), 'Greeter.jasync');
    assert.strictEqual(generatedSourceNameIn('package demo;\nclass A {}'), undefined);
  });

  it('only considers Java source paths', () => {
    assert.ok(mayBeGenerated('C:\\p\\Greeter.java'));
    assert.ok(!mayBeGenerated('C:\\p\\Greeter.jasync'));
    assert.ok(!mayBeGenerated('jdt://contents/rt.jar/java.lang/String.class'));
  });

  it('defaults the setting to auto', () => {
    assert.strictEqual(parseOpenSourceMode(undefined), 'auto');
    assert.strictEqual(parseOpenSourceMode('ask'), 'ask');
    assert.strictEqual(parseOpenSourceMode('never'), 'never');
    assert.strictEqual(parseOpenSourceMode('x'), 'auto');
  });
});
