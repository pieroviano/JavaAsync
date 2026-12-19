// The messages of the JavaAsync language server beyond LSP. Keep in step with javaasync.lsp.Protocol (Java).

export interface ProjectConfig {
  root: string;
  classPath?: string[];
  sourceRoots?: string[];
  testSourceRoots?: string[];
  generatedRoot?: string;
  testGeneratedRoot?: string;
  javaSourceRoots?: string[];
  /** Class output folders of the Java build; the debugger's SMAP is written into the classes there. */
  outputFolders?: string[];
}

export interface LineParams {
  uri: string;
  /** 0-based */
  line: number;
}

export interface LineLocation {
  uri: string;
  /** 0-based */
  line: number;
  /** All matching lines, 0-based: a statement can span several generated lines (older servers omit it). */
  lines?: number[];
}

export interface GenerateAllResult {
  generated: number;
  failed: number;
  failedUris: string[];
}

export interface InjectSmapResult {
  /** Class files that got a new SMAP. */
  classes: number;
}

export const Methods = {
  configure: 'javaasync/configure',
  generateAll: 'javaasync/generateAll',
  generatedLocation: 'javaasync/generatedLocation',
  sourceLocation: 'javaasync/sourceLocation',
  injectSmap: 'javaasync/injectSmap',
} as const;

/** The first lines of a generated file carry `// @javaasync-generated source=Name.jasync`. */
export const GENERATED_MARKER = /@javaasync-generated\s+source=(\S+)/;
