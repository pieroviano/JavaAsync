// Pure helpers for navigation between .jasync sources and their generated Java (no vscode API, so they are unit tested).
// The source map is line based, so a column is found by looking for the same identifier on the mapped line.

const IDENT = /[A-Za-z_$][A-Za-z0-9_$]*/g;

export interface WordAt {
  word: string;
  /** How many times the word occurs on the line before this one (0 = the first). */
  occurrence: number;
  start: number;
  end: number;
}

/** The identifier at (or touching) `column` of `line`, and which occurrence of it on the line it is. */
export function wordAt(line: string, column: number): WordAt | undefined {
  IDENT.lastIndex = 0;
  const seen = new Map<string, number>();
  for (let m = IDENT.exec(line); m; m = IDENT.exec(line)) {
    const start = m.index;
    const end = start + m[0].length;
    const occurrence = seen.get(m[0]) ?? 0;
    if (column >= start && column <= end) {
      return { word: m[0], occurrence, start, end };
    }
    seen.set(m[0], occurrence + 1);
  }
  return undefined;
}

/**
 * The column of `word` on `line` that corresponds to the `occurrence`-th one on another line: the same occurrence if
 * it exists, otherwise the first one. undefined when the word is not on the line.
 */
export function findWord(line: string, word: string, occurrence: number): { start: number; end: number } | undefined {
  IDENT.lastIndex = 0;
  let count = 0;
  let first: { start: number; end: number } | undefined;
  for (let m = IDENT.exec(line); m; m = IDENT.exec(line)) {
    if (m[0] !== word) {
      continue;
    }
    const found = { start: m.index, end: m.index + word.length };
    if (count === occurrence) {
      return found;
    }
    first ??= found;
    count++;
  }
  return first;
}

export interface RedirectInput {
  enabled: boolean;
  isGenerated: boolean;
  /** The line of the cursor when the editor opened; 0 is the marker comment, where nothing is ever navigated to. */
  selectionLine: number;
  /** The user opened the generated file on purpose (Show Generated Java). */
  suppressed: boolean;
}

/** Should a generated Java file that was just opened be replaced by its .jasync source? */
export function shouldRedirect(input: RedirectInput): boolean {
  return input.enabled && input.isGenerated && !input.suppressed && input.selectionLine > 0;
}

/** Locations are deduplicated by file and start position. */
export function dedupeKey(uri: string, line: number, character: number): string {
  return `${uri}#${line}:${character}`;
}
