// Pure logic of the debugging glue (no `vscode` import, so that unit tests can load it).

/** A source file and 1-based line, as the Debug Adapter Protocol reports a stack frame. */
export interface FrameInfo {
  path: string;
  line: number;
}

interface DapMessage {
  type?: string;
  event?: string;
  command?: string;
  success?: boolean;
  body?: { stackFrames?: Array<{ line?: number; source?: { path?: string } }> };
}

/**
 * Watches the messages a debug adapter sends. After a `stopped` event, the first successful `stackTrace` response
 * yields the top frame (the place where the program stopped); later stack traces (scrolling, other threads) do not.
 */
export class StopWatcher {
  private stopped = false;

  /** Feed every message the adapter sends; returns the top frame once per stop. */
  onMessage(message: unknown): FrameInfo | undefined {
    const m = message as DapMessage | undefined;
    if (!m) {
      return undefined;
    }
    if (m.type === 'event' && m.event === 'stopped') {
      this.stopped = true;
      return undefined;
    }
    if (m.type === 'event' && (m.event === 'continued' || m.event === 'terminated')) {
      this.stopped = false;
      return undefined;
    }
    if (this.stopped && m.type === 'response' && m.command === 'stackTrace' && m.success) {
      this.stopped = false;
      const top = m.body?.stackFrames?.[0];
      const path = top?.source?.path;
      if (path && typeof top?.line === 'number') {
        return { path, line: top.line };
      }
    }
    return undefined;
  }
}

/** The name of the `.jasync` file in the marker of the first lines of a generated file, or undefined. */
export function generatedSourceNameIn(firstLines: string): string | undefined {
  const m = /@javaasync-generated\s+source=(\S+)/.exec(firstLines);
  return m ? m[1] : undefined;
}

/** True for a path that can be a generated file: a Java source. Class-file and jdt:// frames are not. */
export function mayBeGenerated(path: string): boolean {
  return /\.java$/i.test(path) && !path.startsWith('jdt:');
}

export type OpenSourceMode = 'auto' | 'ask' | 'never';

export function parseOpenSourceMode(value: unknown): OpenSourceMode {
  return value === 'ask' || value === 'never' ? value : 'auto';
}
