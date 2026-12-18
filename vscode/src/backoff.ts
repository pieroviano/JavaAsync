/** Delays between restarts of a crashed server: doubling, capped, with a limit of consecutive failures. */
export class RestartBackoff {
  private failures = 0;
  private lastStart = 0;

  constructor(
    private readonly baseMs = 1000,
    private readonly maxMs = 30000,
    private readonly maxFailures = 5,
    /** A server that ran this long was healthy: the failure count starts again. */
    private readonly healthyMs = 60000,
  ) {}

  /** Call when the server starts. */
  started(now: number): void {
    this.lastStart = now;
  }

  /** Call when the server died unexpectedly. Returns the delay before the next start, or undefined to give up. */
  failed(now: number): number | undefined {
    if (this.lastStart > 0 && now - this.lastStart >= this.healthyMs) {
      this.failures = 0;
    }
    this.failures++;
    if (this.failures > this.maxFailures) {
      return undefined;
    }
    return Math.min(this.maxMs, this.baseMs * 2 ** (this.failures - 1));
  }

  reset(): void {
    this.failures = 0;
  }
}
