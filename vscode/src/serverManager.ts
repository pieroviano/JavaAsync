import * as fs from 'fs';
import * as path from 'path';
import * as vscode from 'vscode';
import {
  CloseAction,
  ErrorAction,
  LanguageClient,
  LanguageClientOptions,
  ServerOptions,
} from 'vscode-languageclient/node';
import { RestartBackoff } from './backoff';
import { describeFailure, JdkInfo, resolveJdk } from './jdk';

export type ServerState = 'stopped' | 'starting' | 'running' | 'failed';

/** Starts the language server process, and starts it again, with backoff, if it dies. */
export class ServerManager implements vscode.Disposable {
  private client: LanguageClient | undefined;
  private state: ServerState = 'stopped';
  private restartTimer: NodeJS.Timeout | undefined;
  private stopping = false;
  private readonly backoff = new RestartBackoff();
  private readonly listeners: ((client: LanguageClient) => void)[] = [];
  private generation = 0;
  jdk: JdkInfo | undefined;
  /** Answers go to definition when the server has none (set by the extension). */
  definitionFallback: ((document: vscode.TextDocument, position: vscode.Position) => Promise<vscode.Location[]>) | undefined;

  constructor(
    private readonly context: vscode.ExtensionContext,
    private readonly output: vscode.OutputChannel,
  ) {}

  getState(): ServerState {
    return this.state;
  }

  getClient(): LanguageClient | undefined {
    return this.state === 'running' ? this.client : undefined;
  }

  /** Calls the listener each time a server has started (also after a restart). */
  onStarted(listener: (client: LanguageClient) => void): void {
    this.listeners.push(listener);
  }

  /** The server jar: the one bundled in the extension, or in development the one of the Maven build. */
  serverJar(): string | undefined {
    const bundled = this.context.asAbsolutePath(path.join('server', 'javaasync-language-server.jar'));
    if (fs.existsSync(bundled)) {
      return bundled;
    }
    const target = this.context.asAbsolutePath(path.join('..', 'javaasync-language-server', 'target'));
    try {
      const jar = fs.readdirSync(target).find((f) => f.endsWith('-all.jar'));
      return jar ? path.join(target, jar) : undefined;
    } catch {
      return undefined;
    }
  }

  async start(): Promise<void> {
    if (this.state === 'starting' || this.state === 'running') {
      return;
    }
    this.stopping = false;
    const jar = this.serverJar();
    if (!jar) {
      this.fail('The language server jar is missing from the extension (server/javaasync-language-server.jar). Build it with "npm run build-server".');
      return;
    }
    const config = vscode.workspace.getConfiguration('javaasync');
    const javaConfig = vscode.workspace.getConfiguration('java');
    const redhat = vscode.extensions.getExtension('redhat.java');
    const { jdk, tried } = resolveJdk({
      configured: config.get<string | null>('jdk.home'),
      jdtlsJavaHome: javaConfig.get<string | null>('jdt.ls.java.home'),
      redhatJavaPath: redhat?.extensionPath,
      env: process.env,
    });
    if (!jdk) {
      this.fail(describeFailure(tried));
      return;
    }
    this.jdk = jdk;
    this.output.appendLine(`Language server: ${jar}`);
    this.output.appendLine(`Runtime: ${jdk.java} (Java ${jdk.version}, from ${jdk.source})`);

    const args = [
      ...config.get<string[]>('server.vmargs', []),
      '-jar',
      jar,
      `--debounce=${config.get<number>('server.debounce', 300)}`,
    ];
    const serverOptions: ServerOptions = { command: jdk.java, args };
    const generation = ++this.generation;
    const clientOptions: LanguageClientOptions = {
      documentSelector: [{ scheme: 'file', language: 'jasync' }],
      outputChannel: this.output,
      traceOutputChannel: this.output,
      middleware: {
        // The server answers within the project's sources; for JDK and library classes it has no answer: ask Java.
        provideDefinition: async (document, position, token, next) => {
          const own = await next(document, position, token);
          const empty = !own || (Array.isArray(own) && own.length === 0);
          return empty && this.definitionFallback ? this.definitionFallback(document, position) : own;
        },
      },
      synchronize: { fileEvents: vscode.workspace.createFileSystemWatcher('**/*.{jasync,java,class}') },
      errorHandler: {
        error: () => ({ action: ErrorAction.Continue }),
        closed: () => {
          if (generation === this.generation && !this.stopping) {
            this.scheduleRestart();
          }
          return { action: CloseAction.DoNotRestart, handled: true };
        },
      },
    };
    const client = new LanguageClient('javaasync', 'JavaAsync', serverOptions, clientOptions);
    this.client = client;
    this.state = 'starting';
    this.backoff.started(Date.now());
    try {
      await client.start();
      if (generation !== this.generation) {
        return;
      }
      this.state = 'running';
      for (const l of this.listeners) {
        l(client);
      }
    } catch (e) {
      if (generation === this.generation && !this.stopping) {
        this.output.appendLine(`The language server did not start: ${e}`);
        this.scheduleRestart();
      }
    }
  }

  private scheduleRestart(): void {
    this.state = 'failed';
    const delay = this.backoff.failed(Date.now());
    if (delay === undefined) {
      this.fail('The JavaAsync language server keeps crashing. See the JavaAsync output, then run "JavaAsync: Restart Language Server".');
      return;
    }
    this.output.appendLine(`The language server stopped. Starting it again in ${delay} ms.`);
    this.restartTimer = setTimeout(() => {
      this.restartTimer = undefined;
      this.state = 'stopped';
      void this.start();
    }, delay);
  }

  private fail(message: string): void {
    this.state = 'failed';
    this.output.appendLine(message);
    void vscode.window.showErrorMessage(message, 'Show Output', 'Open Settings').then((choice) => {
      if (choice === 'Show Output') {
        this.output.show();
      } else if (choice === 'Open Settings') {
        void vscode.commands.executeCommand('workbench.action.openSettings', 'javaasync.jdk.home');
      }
    });
  }

  /** The command: stops the server, if running, and starts a new one, with a fresh failure count. */
  async restart(): Promise<void> {
    await this.stop();
    this.backoff.reset();
    await this.start();
  }

  async stop(): Promise<void> {
    this.stopping = true;
    this.generation++;
    if (this.restartTimer) {
      clearTimeout(this.restartTimer);
      this.restartTimer = undefined;
    }
    const client = this.client;
    this.client = undefined;
    this.state = 'stopped';
    if (client) {
      try {
        await client.stop(3000);
      } catch {
        // The process is gone or hanging; dispose kills it.
      }
      try {
        await client.dispose(1000);
      } catch {
        // Nothing more to do.
      }
    }
  }

  dispose(): void {
    void this.stop();
  }
}
