import * as assert from 'assert';
import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import { listFolders } from '../../src/projectLayout';

describe('listFolders', () => {
  it('lists the root and every folder below it', () => {
    const root = path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'javaasync-folders-')), 'javaasync');
    fs.mkdirSync(path.join(root, 'demo', 'inner'), { recursive: true });
    fs.mkdirSync(path.join(root, 'other'));
    fs.writeFileSync(path.join(root, 'demo', 'Greeter.java'), '');
    assert.deepStrictEqual(listFolders(root).map((d) => path.relative(root, d)).sort(), ['', 'demo', path.join('demo', 'inner'), 'other'].sort());
  });

  it('gives nothing for a folder that does not exist', () => {
    assert.deepStrictEqual(listFolders(path.join(os.tmpdir(), 'javaasync-no-such-folder-x')), []);
  });
});
