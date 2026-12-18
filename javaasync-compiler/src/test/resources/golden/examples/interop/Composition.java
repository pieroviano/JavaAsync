package examples.interop;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * Composing futures with the JDK's own combinators. {@code await} suspends on any {@code CompletionStage}, so
 * {@code allOf} and {@code anyOf} need no adapter.
 */
public class Composition {
    private final Executor executor;

    public Composition(Executor executor) {
        this.executor = executor;
    }

    /** Starts both lookups before awaiting, so they run concurrently; then waits for both. */
    public CompletableFuture<String> both(String a, String b) {
        // JavaAsync: state machine for async method 'both'. Variables used across 'await' are fields of $Frame.
        final class $Frame {
            int $state;
            java.lang.Runnable $step;
            java.lang.Throwable $error;
            String a;
            String b;
            CompletableFuture<String> first;
            CompletableFuture<String> second;
            java.lang.Void $await0;
            java.lang.String $await1;
            java.lang.String $t0;
            java.lang.String $await2;
        }
        final $Frame $frame = new $Frame();
        $frame.a = a;
        $frame.b = b;
        final java.util.concurrent.CompletableFuture<String> $result = new java.util.concurrent.CompletableFuture<>();
        $frame.$step = () -> {
            $machine:
            for (;;) {
                try {
                    switch ($frame.$state) {
                        case 0: { // line 21
                            $frame.first = lookup($frame.a);
                            $frame.second = lookup($frame.b);
                            java.util.concurrent.CompletionStage<? extends java.lang.Void> $stage = CompletableFuture.allOf($frame.first, $frame.second);
                            java.util.concurrent.atomic.AtomicBoolean $gate = new java.util.concurrent.atomic.AtomicBoolean();
                            $frame.$state = 1; // await, line 23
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
                        case 1: { // line 23
                            if ($frame.$error != null) {
                                java.lang.Throwable $error = $frame.$error;
                                if ($error instanceof java.util.concurrent.CompletionException && $error.getCause() != null) {
                                    $error = $error.getCause();
                                }
                                throw $error;
                            }
                            // Both are complete: these awaits continue immediately, without blocking.
                            java.util.concurrent.CompletionStage<? extends java.lang.String> $stage = $frame.first;
                            java.util.concurrent.atomic.AtomicBoolean $gate = new java.util.concurrent.atomic.AtomicBoolean();
                            $frame.$state = 2; // await, line 25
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
                        case 2: { // line 25
                            if ($frame.$error != null) {
                                java.lang.Throwable $error = $frame.$error;
                                if ($error instanceof java.util.concurrent.CompletionException && $error.getCause() != null) {
                                    $error = $error.getCause();
                                }
                                throw $error;
                            }
                            $frame.$t0 = $frame.$await1 + " ";
                            java.util.concurrent.CompletionStage<? extends java.lang.String> $stage = $frame.second;
                            java.util.concurrent.atomic.AtomicBoolean $gate = new java.util.concurrent.atomic.AtomicBoolean();
                            $frame.$state = 3; // await, line 25
                            $stage.whenComplete(($v, $e) -> {
                                $frame.$await2 = $v;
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
                        case 3: { // line 25
                            if ($frame.$error != null) {
                                java.lang.Throwable $error = $frame.$error;
                                if ($error instanceof java.util.concurrent.CompletionException && $error.getCause() != null) {
                                    $error = $error.getCause();
                                }
                                throw $error;
                            }
                            $result.complete($frame.$t0 + $frame.$await2);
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

    /** Completes with whichever lookup finishes first. */
    public CompletableFuture<String> first(List<String> names) {
        // JavaAsync: state machine for async method 'first'. Variables used across 'await' are fields of $Frame.
        final class $Frame {
            int $state;
            java.lang.Runnable $step;
            java.lang.Throwable $error;
            List<String> names;
            CompletableFuture<?>[] lookups;
            Object winner;
            java.lang.Object $await0;
        }
        final $Frame $frame = new $Frame();
        $frame.names = names;
        final java.util.concurrent.CompletableFuture<String> $result = new java.util.concurrent.CompletableFuture<>();
        $frame.$step = () -> {
            $machine:
            for (;;) {
                try {
                    switch ($frame.$state) {
                        case 0: { // line 30
                            $frame.lookups = $frame.names.stream().map(this::lookup).toArray(n -> new CompletableFuture<?>[n]);
                            java.util.concurrent.CompletionStage<? extends java.lang.Object> $stage = CompletableFuture.anyOf($frame.lookups);
                            java.util.concurrent.atomic.AtomicBoolean $gate = new java.util.concurrent.atomic.AtomicBoolean();
                            $frame.$state = 1; // await, line 31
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
                        case 1: { // line 31
                            if ($frame.$error != null) {
                                java.lang.Throwable $error = $frame.$error;
                                if ($error instanceof java.util.concurrent.CompletionException && $error.getCause() != null) {
                                    $error = $error.getCause();
                                }
                                throw $error;
                            }
                            $frame.winner = $frame.$await0;
                            $result.complete((String) $frame.winner);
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

    /** Starts all lookups, then collects the results in order. */
    public CompletableFuture<List<String>> all(List<String> names) {
        // JavaAsync: state machine for async method 'all'. Variables used across 'await' are fields of $Frame.
        final class $Frame {
            int $state;
            java.lang.Runnable $step;
            java.lang.Throwable $error;
            List<String> names;
            List<CompletableFuture<String>> lookups;
            List<String> results;
            CompletableFuture<String> lookup;
            java.util.Iterator<? extends java.util.concurrent.CompletableFuture<java.lang.String>> $it0;
            java.lang.String $await0;
        }
        final $Frame $frame = new $Frame();
        $frame.names = names;
        final java.util.concurrent.CompletableFuture<List<String>> $result = new java.util.concurrent.CompletableFuture<>();
        $frame.$step = () -> {
            $machine:
            for (;;) {
                try {
                    switch ($frame.$state) {
                        case 0: { // line 37
                            $frame.lookups = new ArrayList<>();
                            if (true) for (String name : $frame.names) {
                                $frame.lookups.add(lookup(name));
                            }
                            $frame.results = new ArrayList<>();
                            $frame.$it0 = $frame.lookups.iterator();
                            $frame.$state = 1; continue $machine;
                        }
                        case 1: { // line 42
                            if (!$frame.$it0.hasNext()) { $frame.$state = 2; continue $machine; }
                            $frame.lookup = $frame.$it0.next();
                            java.util.concurrent.CompletionStage<? extends java.lang.String> $stage = $frame.lookup;
                            java.util.concurrent.atomic.AtomicBoolean $gate = new java.util.concurrent.atomic.AtomicBoolean();
                            $frame.$state = 3; // await, line 43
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
                        case 3: { // line 43
                            if ($frame.$error != null) {
                                java.lang.Throwable $error = $frame.$error;
                                if ($error instanceof java.util.concurrent.CompletionException && $error.getCause() != null) {
                                    $error = $error.getCause();
                                }
                                throw $error;
                            }
                            $frame.results.add($frame.$await0);
                            $frame.$state = 1; continue $machine;
                        }
                        case 2: { // line 45
                            $result.complete($frame.results);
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

    private CompletableFuture<String> lookup(String name) {
        return CompletableFuture.supplyAsync(name::toUpperCase, executor);
    }
}
