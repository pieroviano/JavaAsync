package examples.milestone1;

import java.util.concurrent.CompletableFuture;

/** First milestone of the project plan: one await, one return. loadAsync() completes with "HELLO". */
public class Example {
    public CompletableFuture<String> loadAsync() {
        // JavaAsync: state machine for async method 'loadAsync'. Variables used across 'await' are fields of $Frame.
        final class $Frame {
            int $state;
            java.lang.Runnable $step;
            java.lang.Throwable $error;
            String value;
            java.lang.String $await0;
        }
        final $Frame $frame = new $Frame();
        final java.util.concurrent.CompletableFuture<String> $result = new java.util.concurrent.CompletableFuture<>();
        $frame.$step = () -> {
            $machine:
            for (;;) {
                try {
                    switch ($frame.$state) {
                        case 0: { // line 8
                            java.util.concurrent.CompletionStage<? extends java.lang.String> $stage = fetchAsync();
                            java.util.concurrent.atomic.AtomicBoolean $gate = new java.util.concurrent.atomic.AtomicBoolean();
                            $frame.$state = 1; // await, line 8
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
                        case 1: { // line 8
                            if ($frame.$error != null) {
                                java.lang.Throwable $error = $frame.$error;
                                if ($error instanceof java.util.concurrent.CompletionException && $error.getCause() != null) {
                                    $error = $error.getCause();
                                }
                                throw $error;
                            }
                            $frame.value = $frame.$await0;
                            $result.complete($frame.value.toUpperCase());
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

    private CompletableFuture<String> fetchAsync() {
        return CompletableFuture.completedFuture("hello");
    }
}
