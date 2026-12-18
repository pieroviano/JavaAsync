package examples.interop;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

/**
 * Cooperative cancellation with plain JDK types. Cancelling the future returned by an async method completes it
 * but does not stop the method body; to stop work, pass a signal the body can observe. Here the signal is a
 * {@code CompletableFuture<Void>} the caller completes, so it can also be awaited and combined.
 */
public class Cancellation {

    /** Does up to {@code steps} steps, checking the signal between them. */
    public CompletableFuture<Integer> work(int steps, CompletableFuture<Void> cancelled) {
        // JavaAsync: state machine for async method 'work'. Variables used across 'await' are fields of $Frame.
        final class $Frame {
            int $state;
            java.lang.Runnable $step;
            java.lang.Throwable $error;
            int steps;
            CompletableFuture<Void> cancelled;
            int done;
            java.lang.Void $await0;
        }
        final $Frame $frame = new $Frame();
        $frame.steps = steps;
        $frame.cancelled = cancelled;
        final java.util.concurrent.CompletableFuture<Integer> $result = new java.util.concurrent.CompletableFuture<>();
        $frame.$step = () -> {
            $machine:
            for (;;) {
                try {
                    switch ($frame.$state) {
                        case 0: { // line 15
                            $frame.done = 0;
                            $frame.$state = 1; continue $machine;
                        }
                        case 1: { // line 16
                            if (!($frame.done < $frame.steps)) { $frame.$state = 2; continue $machine; }
                            if ($frame.cancelled.isDone()) {
                                throw new CancellationException("cancelled after " + $frame.done + " steps");
                            }
                            java.util.concurrent.CompletionStage<? extends java.lang.Void> $stage = Timing.delay(1);
                            java.util.concurrent.atomic.AtomicBoolean $gate = new java.util.concurrent.atomic.AtomicBoolean();
                            $frame.$state = 3; // await, line 20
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
                        case 3: { // line 20
                            if ($frame.$error != null) {
                                java.lang.Throwable $error = $frame.$error;
                                if ($error instanceof java.util.concurrent.CompletionException && $error.getCause() != null) {
                                    $error = $error.getCause();
                                }
                                throw $error;
                            }
                            $frame.done++;
                            $frame.$state = 1; continue $machine;
                        }
                        case 2: { // line 23
                            $result.complete($frame.done);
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

    /** Stops waiting for {@code operation} as soon as the signal completes. */
    public CompletableFuture<String> awaitUnlessCancelled(CompletableFuture<String> operation,
                                                                CompletableFuture<Void> cancelled) {
        // JavaAsync: state machine for async method 'awaitUnlessCancelled'. Variables used across 'await' are fields of $Frame.
        final class $Frame {
            int $state;
            java.lang.Runnable $step;
            java.lang.Throwable $error;
            CompletableFuture<String> operation;
            CompletableFuture<Void> cancelled;
            java.lang.Object $await0;
            java.lang.String $await1;
        }
        final $Frame $frame = new $Frame();
        $frame.operation = operation;
        $frame.cancelled = cancelled;
        final java.util.concurrent.CompletableFuture<String> $result = new java.util.concurrent.CompletableFuture<>();
        $frame.$step = () -> {
            $machine:
            for (;;) {
                try {
                    switch ($frame.$state) {
                        case 0: { // line 29
                            java.util.concurrent.CompletionStage<? extends java.lang.Object> $stage = CompletableFuture.anyOf($frame.operation, $frame.cancelled);
                            java.util.concurrent.atomic.AtomicBoolean $gate = new java.util.concurrent.atomic.AtomicBoolean();
                            $frame.$state = 1; // await, line 29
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
                        case 1: { // line 29
                            if ($frame.$error != null) {
                                java.lang.Throwable $error = $frame.$error;
                                if ($error instanceof java.util.concurrent.CompletionException && $error.getCause() != null) {
                                    $error = $error.getCause();
                                }
                                throw $error;
                            }
                            if (!$frame.operation.isDone()) {
                                throw new CancellationException("cancelled while waiting");
                            }
                            java.util.concurrent.CompletionStage<? extends java.lang.String> $stage = $frame.operation;
                            java.util.concurrent.atomic.AtomicBoolean $gate = new java.util.concurrent.atomic.AtomicBoolean();
                            $frame.$state = 2; // await, line 33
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
                        case 2: { // line 33
                            if ($frame.$error != null) {
                                java.lang.Throwable $error = $frame.$error;
                                if ($error instanceof java.util.concurrent.CompletionException && $error.getCause() != null) {
                                    $error = $error.getCause();
                                }
                                throw $error;
                            }
                            $result.complete($frame.$await1);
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
