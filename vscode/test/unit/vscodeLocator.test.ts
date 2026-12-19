import * as assert from 'assert';
import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import { macExecutable } from '../vscodeLocator';

describe('macExecutable', () => {
  let dir: string;
  beforeEach(() => {
    dir = path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'javaasync-locator-')), 'Contents', 'MacOS');
    fs.mkdirSync(dir, { recursive: true });
  });

  it('keeps an Electron program that exists', () => {
    fs.writeFileSync(path.join(dir, 'Electron'), '');
    assert.strictEqual(macExecutable(path.join(dir, 'Electron')), path.join(dir, 'Electron'));
  });

  it('finds the Code program of VS Code 1.110 and later', () => {
    fs.writeFileSync(path.join(dir, 'Code'), '');
    assert.strictEqual(macExecutable(path.join(dir, 'Electron')), path.join(dir, 'Code'));
  });

  it('takes the only program of the folder under another name', () => {
    fs.writeFileSync(path.join(dir, 'Code - Insiders'), '');
    assert.strictEqual(macExecutable(path.join(dir, 'Electron')), path.join(dir, 'Code - Insiders'));
  });

  it('leaves paths outside Contents/MacOS unchanged', () => {
    const other = path.join(path.dirname(dir), 'Code.exe');
    assert.strictEqual(macExecutable(other), other);
  });
});
