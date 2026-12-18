package examples.interop;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/** Delays and timeouts with JDK scheduling APIs (Java 9+): no thread is blocked while waiting. */
public class Timing {

    /** A stage that completes after {@code millis}; awaiting it is a non-blocking sleep. */
    public static CompletableFuture<Void> delay(long millis) {
        return CompletableFuture.runAsync(() -> { }, CompletableFuture.delayedExecutor(millis, TimeUnit.MILLISECONDS));
    }

    /** Retries an operation that fails with IOException, waiting longer after each failure. */
    public CompletableFuture<String> retry(Supplier<CompletableFuture<String>> operation, int attempts,
                                                 long backoffMillis) {
        // JavaAsync: state machine for async method 'retry'. Variables used across 'await' are fields of $Frame.
        final class $Frame {
            int $state;
            java.lang.Runnable $step;
            java.lang.Throwable $error;
            java.lang.Throwable $exception;
            Supplier<CompletableFuture<String>> operation;
            int attempts;
            long backoffMillis;
            int attempt;
            java.lang.String $await0;
            java.io.IOException e;
            java.lang.Void $await1;
        }
        final $Frame $frame = new $Frame();
        $frame.operation = operation;
        $frame.attempts = attempts;
        $frame.backoffMillis = backoffMillis;
        final java.util.concurrent.CompletableFuture<String> $result = new java.util.concurrent.CompletableFuture<>();
        $frame.$step = () -> {
            $machine:
            for (;;) {
                try {
                    switch ($frame.$state) {
                        case 0: { // line 20
                            $frame.attempt = 1;
                            $frame.$state = 1; continue $machine;
                        }
                        case 1: case 6: { // line 22
                            java.util.concurrent.CompletionStage<? extends java.lang.String> $stage = $frame.operation.get();
                            java.util.concurrent.atomic.AtomicBoolean $gate = new java.util.concurrent.atomic.AtomicBoolean();
                            $frame.$state = 7; // await, line 22
                            $stage.whenComplete(($v, $e) -> {
                                $frame.$await0 = $v;
                                $frame.$error = $e;
                                if (!$gate.compareAndSet(false, true)) {
                                    $frame.$step.run();
                                }
                            });
                            if (!$gate.compareAndSet(false, true)) {
                                continue $machine; // already complete: run the next state now
                            }
                            return; // suspended: the callback runs the next state
                        }
                        case 7: { // line 22
                            if ($frame.$error != null) {
                                java.lang.Throwable $error = $frame.$error;
                                if ($error instanceof java.util.concurrent.CompletionException && $error.getCause() != null) {
                                    $error = $error.getCause();
                                }
                                throw $error;
                            }
                            $result.complete($frame.$await0);
                            return;
                        }
                        case 5: { // line 21
                            java.lang.Throwable $x = $frame.$exception;
                            if ($x instanceof IOException) { $frame.e = (java.io.IOException) $x; $frame.$state = 8; continue $machine; }
                            throw $x;
                        }
                        case 8: { // line 24
                            if ($frame.attempt == $frame.attempts) {
                                throw $frame.e;
                            }
                            java.util.concurrent.CompletionStage<? extends java.lang.Void> $stage = delay($frame.backoffMillis * $frame.attempt);
                            java.util.concurrent.atomic.AtomicBoolean $gate = new java.util.concurrent.atomic.AtomicBoolean();
                            $frame.$state = 9; // await, line 27
                            $stage.whenComplete(($v, $e) -> {
                                $frame.$await1 = $v;
                                $frame.$error = $e;
                                if (!$gate.compareAndSet(false, true)) {
                                    $frame.$step.run();
                                }
                            });
                            if (!$gate.compareAndSet(false, true)) {
                                continue $machine; // already complete: run the next state now
                            }
                            return; // suspended: the callback runs the next state
                        }
                        case 9: { // line 27
                            if ($frame.$error != null) {
                                java.lang.Throwable $error = $frame.$error;
                                if ($error instanceof java.util.concurrent.CompletionException && $error.getCause() != null) {
                                    $error = $error.getCause();
                                }
                                throw $error;
                            }
                            $frame.$state = 4; continue $machine;
                        }
                        case 4: case 2: { // line 20
                            $frame.attempt++;
                            $frame.$state = 1; continue $machine;
                        }
                        case 3: {
                            throw new java.lang.IllegalStateException("Missing return");
                        }
                        default:
                            throw new java.lang.IllegalStateException("Invalid state " + $frame.$state);
                    }
                } catch (java.lang.Throwable $t) {
                    switch ($frame.$state) {
                        case 1:
                        case 6:
                        case 7:
                            $frame.$exception = $t;
                            $frame.$state = 5;
                            continue $machine;
                    }
                    $result.completeExceptionally($t);
                    return;
                }
            }
        };
        $frame.$step.run();
        return $result;
    }

    /**
     * Fails with TimeoutException if the operation takes longer than {@code millis}. {@code copy()} keeps the
     * caller's future untouched: {@code orTimeout} completes the future it is called on.
     */
    public CompletableFuture<String> withTimeout(CompletableFuture<String> operation, long millis) {
        // JavaAsync: state machine for async method 'withTimeout'. Variables used across 'await' are fields of $Frame.
        final class $Frame {
            int $state;
            java.lang.Runnable $step;
            java.lang.Throwable $error;
            java.lang.Throwable $exception;
            CompletableFuture<String> operation;
            long millis;
            java.lang.String $await0;
            java.util.concurrent.TimeoutException e;
        }
        final $Frame $frame = new $Frame();
        $frame.operation = operation;
        $frame.millis = millis;
        final java.util.concurrent.CompletableFuture<String> $result = new java.util.concurrent.CompletableFuture<>();
        $frame.$step = () -> {
            $machine:
            for (;;) {
                try {
                    switch ($frame.$state) {
                        case 0: case 3: { // line 38
                            java.util.concurrent.CompletionStage<? extends java.lang.String> $stage = $frame.operation.copy().orTimeout($frame.millis, TimeUnit.MILLISECONDS);
                            java.util.concurrent.atomic.AtomicBoolean $gate = new java.util.concurrent.atomic.AtomicBoolean();
                            $frame.$state = 4; // await, line 38
                            $stage.whenComplete(($v, $e) -> {
                                $frame.$await0 = $v;
                                $frame.$error = $e;
                                if (!$gate.compareAndSet(false, true)) {
                                    $frame.$step.run();
                                }
                            });
                            if (!$gate.compareAndSet(false, true)) {
                                continue $machine; // already complete: run the next state now
                            }
                            return; // suspended: the callback runs the next state
                        }
                        case 4: { // line 38
                            if ($frame.$error != null) {
                                java.lang.Throwable $error = $frame.$error;
                                if ($error instanceof java.util.concurrent.CompletionException && $error.getCause() != null) {
                                    $error = $error.getCause();
                                }
                                throw $error;
                            }
                            $result.complete($frame.$await0);
                            return;
                        }
                        case 2: { // line 37
                            java.lang.Throwable $x = $frame.$exception;
                            if ($x instanceof TimeoutException) { $frame.e = (java.util.concurrent.TimeoutException) $x; $frame.$state = 5; continue $machine; }
                            throw $x;
                        }
                        case 5: { // line 40
                            $result.complete("timed out after " + $frame.millis + " ms");
                            return;
                        }
                        case 1: {
                            throw new java.lang.IllegalStateException("Missing return");
                        }
                        default:
                            throw new java.lang.IllegalStateException("Invalid state " + $frame.$state);
                    }
                } catch (java.lang.Throwable $t) {
                    switch ($frame.$state) {
                        case 0:
                        case 3:
                        case 4:
                            $frame.$exception = $t;
                            $frame.$state = 2;
                            continue $machine;
                    }
                    $result.completeExceptionally($t);
                    return;
                }
            }
        };
        $frame.$step.run();
        return $result;
    }

    /** Uses a default value if the operation takes longer than {@code millis}. */
    public CompletableFuture<String> withDefault(CompletableFuture<String> operation, long millis) {
        // JavaAsync: state machine for async method 'withDefault'. Variables used across 'await' are fields of $Frame.
        final class $Frame {
            int $state;
            java.lang.Runnable $step;
            java.lang.Throwable $error;
            CompletableFuture<String> operation;
            long millis;
            java.lang.String $await0;
        }
        final $Frame $frame = new $Frame();
        $frame.operation = operation;
        $frame.millis = millis;
        final java.util.concurrent.CompletableFuture<String> $result = new java.util.concurrent.CompletableFuture<>();
        $frame.$step = () -> {
            $machine:
            for (;;) {
                try {
                    switch ($frame.$state) {
                        case 0: { // line 46
                            java.util.concurrent.CompletionStage<? extends java.lang.String> $stage = $frame.operation.copy().completeOnTimeout("default", $frame.millis, TimeUnit.MILLISECONDS);
                            java.util.concurrent.atomic.AtomicBoolean $gate = new java.util.concurrent.atomic.AtomicBoolean();
                            $frame.$state = 1; // await, line 46
                            $stage.whenComplete(($v, $e) -> {
                                $frame.$await0 = $v;
                                $frame.$error = $e;
                                if (!$gate.compareAndSet(false, true)) {
                                    $frame.$step.run();
                                }
                            });
                            if (!$gate.compareAndSet(false, true)) {
                                continue $machine; // already complete: run the next state now
                            }
                            return; // suspended: the callback runs the next state
                        }
                        case 1: { // line 46
                            if ($frame.$error != null) {
                                java.lang.Throwable $error = $frame.$error;
                                if ($error instanceof java.util.concurrent.CompletionException && $error.getCause() != null) {
                                    $error = $error.getCause();
                                }
                                throw $error;
                            }
                            $result.complete($frame.$await0);
                            return;
                        }
                        default:
                            throw new java.lang.IllegalStateException("Invalid state " + $frame.$state);
                    }
                } catch (java.lang.Throwable $t) {
                    $result.completeExceptionally($t);
                    return;
                }
            }
        };
        $frame.$step.run();
        return $result;
    }
}
