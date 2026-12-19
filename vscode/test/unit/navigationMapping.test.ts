import * as assert from 'assert';
import { dedupeKey, findWord, shouldRedirect, wordAt } from '../../src/navigationMapping';

describe('navigationMapping', () => {
  it('finds the identifier at a column and counts earlier occurrences', () => {
    const line = '  return prefix + prefix.length();';
    assert.deepStrictEqual(wordAt(line, 9), { word: 'prefix', occurrence: 0, start: 9, end: 15 });
    assert.strictEqual(wordAt(line, 19)?.occurrence, 1);
    assert.strictEqual(wordAt(line, 15)?.word, 'prefix'); // the cursor at the end of a word
    assert.strictEqual(wordAt('a + b', 2), undefined);
  });

  it('finds the same occurrence on another line, or the first one', () => {
    assert.deepStrictEqual(findWord('x = prefix + prefix;', 'prefix', 1), { start: 13, end: 19 });
    assert.deepStrictEqual(findWord('x = prefix;', 'prefix', 1), { start: 4, end: 10 });
    assert.strictEqual(findWord('x = other;', 'prefix', 0), undefined);
    assert.strictEqual(findWord('x = prefixed;', 'prefix', 0), undefined);
  });

  it('redirects only an opened generated file with a cursor below the marker, unless suppressed or disabled', () => {
    const base = { enabled: true, isGenerated: true, selectionLine: 7, suppressed: false };
    assert.ok(shouldRedirect(base));
    assert.ok(!shouldRedirect({ ...base, selectionLine: 0 }));
    assert.ok(!shouldRedirect({ ...base, suppressed: true }));
    assert.ok(!shouldRedirect({ ...base, enabled: false }));
    assert.ok(!shouldRedirect({ ...base, isGenerated: false }));
  });

  it('builds dedupe keys', () => {
    assert.notStrictEqual(dedupeKey('file:///a', 1, 2), dedupeKey('file:///a', 1, 3));
  });
});
