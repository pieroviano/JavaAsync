import * as assert from 'assert';
import { RestartBackoff } from '../../src/backoff';

describe('restart backoff', () => {
  it('doubles the delay up to the cap and then gives up', () => {
    const b = new RestartBackoff(1000, 5000, 4, 60000);
    b.started(1);
    assert.deepStrictEqual([b.failed(2), b.failed(3), b.failed(4), b.failed(5), b.failed(6)], [1000, 2000, 4000, 5000, undefined]);
  });

  it('starts again after a healthy run', () => {
    const b = new RestartBackoff(1000, 30000, 5, 60000);
    b.started(0);
    assert.strictEqual(b.failed(10), 1000);
    assert.strictEqual(b.failed(20), 2000);
    b.started(30);
    assert.strictEqual(b.failed(30 + 61000), 1000);
  });

  it('can be reset by the user', () => {
    const b = new RestartBackoff(1000, 30000, 1, 60000);
    b.started(0);
    assert.strictEqual(b.failed(1), 1000);
    assert.strictEqual(b.failed(2), undefined);
    b.reset();
    assert.strictEqual(b.failed(3), 1000);
  });
});
