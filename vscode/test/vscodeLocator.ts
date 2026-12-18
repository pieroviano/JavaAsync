// Finds an installed VS Code (so that the tests need no download) and the folder of its built-in extensions.
import * as fs from 'fs';
import * as path from 'path';

/** The VS Code program to run the tests with: $VSCODE_EXECUTABLE, or a normal install. undefined: download one. */
export function findVSCodeExecutable(): string | undefined {
  const candidates = [
    process.env.VSCODE_EXECUTABLE,
    process.env.LOCALAPPDATA && path.join(process.env.LOCALAPPDATA, 'Programs', 'Microsoft VS Code', 'Code.exe'),
    process.env.ProgramFiles && path.join(process.env.ProgramFiles, 'Microsoft VS Code', 'Code.exe'),
    '/usr/share/code/code',
    '/usr/bin/code',
    '/Applications/Visual Studio Code.app/Contents/MacOS/Electron',
  ];
  return candidates.find((c): c is string => !!c && fs.existsSync(c));
}

/** The built-in extensions folder of an installation, found from its program or from a downloaded copy. */
export function findBuiltinExtensions(executable: string | undefined, root: string): string | undefined {
  const bases: string[] = [];
  if (executable) {
    const dir = path.dirname(executable);
    bases.push(dir, path.join(dir, 'resources', 'app'));
    // Windows keeps the application in a folder named after the commit.
    try {
      for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
        if (e.isDirectory()) {
          bases.push(path.join(dir, e.name, 'resources', 'app'));
        }
      }
    } catch {
      // not a folder we can list
    }
  }
  const downloaded = path.join(root, '.vscode-test');
  try {
    for (const e of fs.readdirSync(downloaded, { withFileTypes: true })) {
      if (e.isDirectory()) {
        bases.push(path.join(downloaded, e.name, 'resources', 'app'), path.join(downloaded, e.name, 'Contents', 'Resources', 'app'));
      }
    }
  } catch {
    // nothing downloaded
  }
  return bases.map((b) => path.join(b, 'extensions')).find((p) => fs.existsSync(path.join(p, 'java', 'syntaxes', 'java.tmLanguage.json')));
}
