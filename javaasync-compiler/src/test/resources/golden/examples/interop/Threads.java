package examples.interop;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * Where code runs. JavaAsync never chooses an executor: after an {@code await}, the method continues on the thread
 * that completed the awaited stage, or on the current thread if the stage was already complete. Code that must run
 * on a given executor is submitted there, and its result awaited.
 */
public class Threads {

    static String name() {
        return Thread.currentThread().getName();
    }

    public CompletableFuture<String> trace(CompletableFuture<String> source, Executor target) {
        // JavaAsync: state machine for async method 'trace'. Variables used across 'await' are fields of $Frame.
        final class $Frame {
            int $state;
            java.lang.Runnable $step;
            java.lang.Throwable $error;
            CompletableFuture<String> source;
            Executor target;
            String caller;
            String value;
            java.lang.String $await0;
            String afterSource;
            String onTarget;
            java.lang.String $await1;
        }
        final $Frame $frame = new $Frame();
        $frame.source = source;
        $frame.target = target;
        final java.util.concurrent.CompletableFuture<String> $result = new java.util.concurrent.CompletableFuture<>();
        $frame.$step = () -> {
            $machine:
            for (;;) {
                try {
                    switch ($frame.$state) {
                        case 0: { // line 18
                            $frame.caller = name();
                            java.util.concurrent.CompletionStage<? extends java.lang.String> $stage = $frame.source;
                            java.util.concurrent.atomic.AtomicBoolean $gate = new java.util.concurrent.atomic.AtomicBoolean();
                            $frame.$state = 1; // await, line 19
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
                        case 1: { // line 19
                            if ($frame.$error != null) {
                                java.lang.Throwable $error = $frame.$error;
                                if ($error instanceof java.util.concurrent.CompletionException && $error.getCause() != null) {
                                    $error = $error.getCause();
                                }
                                throw $error;
                            }
                            $frame.value = $frame.$await0;
                            $frame.afterSource = name();
                            java.util.concurrent.CompletionStage<? extends java.lang.String> $stage = CompletableFuture.supplyAsync(Threads::name, $frame.target);
                            java.util.concurrent.atomic.AtomicBoolean $gate = new java.util.concurrent.atomic.AtomicBoolean();
                            $frame.$state = 2; // await, line 21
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
                        case 2: { // line 21
                            if ($frame.$error != null) {
                                java.lang.Throwable $error = $frame.$error;
                                if ($error instanceof java.util.concurrent.CompletionException && $error.getCause() != null) {
                                    $error = $error.getCause();
                                }
                                throw $error;
                            }
                            $frame.onTarget = $frame.$await1;
                            $result.complete($frame.value + ": " + $frame.caller + " -> " + $frame.afterSource + ", work on " + $frame.onTarget);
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
