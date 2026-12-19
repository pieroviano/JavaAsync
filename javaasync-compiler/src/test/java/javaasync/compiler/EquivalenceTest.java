package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import javaasync.compiler.analysis.AsyncMethod;
import javaasync.compiler.analysis.AsyncValidator;
import javaasync.compiler.parse.ParsedUnit;
import javaasync.compiler.testing.JavacHarness;
import javaasync.compiler.testing.Transpile;
import javaasync.grammar.JavaAsyncParser;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.TokenStreamRewriter;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * Each scenario is an async method. It must behave exactly like the same code with every {@code await e} replaced
 * by a blocking wait for {@code e}: same log of evaluated operations, same result or exception. The async version
 * runs twice: with futures that are already complete, and with futures completed later on another thread.
 */
class EquivalenceTest {

    private static final String HEADER = """
            package t;

            import java.io.IOException;
            import java.util.ArrayList;
            import java.util.Arrays;
            import java.util.Collections;
            import java.util.Iterator;
            import java.util.List;
            import java.util.concurrent.CompletableFuture;
            import java.util.concurrent.CompletionStage;
            import java.util.concurrent.TimeUnit;
            import java.util.function.Supplier;
            import java.util.stream.Collectors;

            @SuppressWarnings({"fallthrough", "try", "static"}) // scenarios fall through, leave resources unused
            // and read a static field through an instance
            public class Case {
                public final List<String> log = Collections.synchronizedList(new ArrayList<>());
                public boolean delayed;
                public String field = "f0";
                public int[] numbers = {10, 20, 30};

                String t(String s) {
                    log.add(s);
                    return s;
                }

                int n(int i) {
                    log.add("n" + i);
                    return i;
                }

                <T> CompletableFuture<T> v(T value) {
                    log.add("v:" + (value instanceof int[] a ? Arrays.toString(a) : value));
                    return complete(value, null);
                }

                <T> CompletableFuture<T> fail(String message) {
                    log.add("fail:" + message);
                    return complete(null, new IllegalStateException(message));
                }

                async CompletionStage<String> stage(String s) {
                    String r = await v(s);
                    log.add("stage:" + r);
                    return r + "!";
                }

                async CompletionStage<String> stageFail(String s) {
                    await v(s);
                    throw new IllegalStateException("stageFail:" + s);
                }

                CompletableFuture<String> setField(String s) {
                    field = s;
                    return complete(s, null);
                }

                static String g(String a, String b, String c) {
                    return a + b + c;
                }

                List<? extends Number> nums() {
                    log.add("nums");
                    return List.of(1, 2.5);
                }

                static String sum(List<? extends Number> l, int k) {
                    return l.stream().mapToDouble(Number::doubleValue).sum() + k + "";
                }

                CompletableFuture<String> cancelled() {
                    log.add("cancelled");
                    CompletableFuture<String> f = new CompletableFuture<>();
                    f.cancel(false);
                    return f;
                }

                private <T> CompletableFuture<T> complete(T value, Throwable error) {
                    CompletableFuture<T> f = new CompletableFuture<>();
                    Runnable c = () -> {
                        if (error == null) {
                            f.complete(value);
                        } else {
                            f.completeExceptionally(error);
                        }
                    };
                    if (delayed) {
                        CompletableFuture.delayedExecutor(1, TimeUnit.MILLISECONDS).execute(c);
                    } else {
                        c.run();
                    }
                    return f;
                }

                final class Res implements AutoCloseable {
                    final String name;
                    final boolean failClose;

                    Res(String name, boolean failClose) {
                        this.name = name;
                        this.failClose = failClose;
                        log.add("open " + name);
                    }

                    @Override
                    public String toString() {
                        return "Res " + name;
                    }

                    @Override
                    public void close() {
                        log.add("close " + name);
                        if (failClose) {
                            throw new IllegalStateException("close " + name);
                        }
                    }
                }

                Res res(String name) {
                    return new Res(name, false);
                }

                Res badRes(String name) {
                    return new Res(name, true);
                }

                enum Color { RED, GREEN, BLUE }

            """;

    /**
     * Scenario name to method body; each becomes {@code public async CompletableFuture<String> name()}, or
     * {@code CompletableFuture<Void>} if the name starts with "void".
     */
    private static final Map<String, String> SCENARIOS = new LinkedHashMap<>();

    private static void scenario(String name, String body) {
        SCENARIOS.put(name, body);
    }

    static {
        // Phase 4: await anywhere in an expression, with Java's evaluation order.
        scenario("binaryOperandsLeftToRight", """
                return t("a") + await v("b") + t("c") + await v("d");
                """);
        scenario("argumentsLeftToRight", """
                return g(t("x"), await v("y"), t("z"));
                """);
        scenario("receiverBeforeArguments", """
                return t("r").concat(await v("a")).concat(t("b"));
                """);
        scenario("nestedAwaits", """
                return await v(await v("inner") + "!");
                """);
        scenario("fieldReadBeforeAwaitThatChangesIt", """
                return field + await setField("f1") + field;
                """);
        scenario("localReadBeforeAssignmentInOperand", """
                String x = "1";
                return x + await v(x = "2") + x;
                """);
        scenario("conditionalWithAwaitInBranches", """
                boolean c = await v(true);
                String a = c ? await v("yes") : t("no");
                String b = !c ? await v("yes") : t("no");
                return a + b + (t("x").isEmpty() ? t("p") : await v("q"));
                """);
        scenario("shortCircuit", """
                String s = "" + (await v(false) && await v(true));
                s += (t("").isEmpty() || await v(false));
                s += (await v(true) || await v(false));
                s += (await v(true) && t("w").isEmpty());
                return s;
                """);
        scenario("compoundAssignment", """
                int n = 1;
                n += await v(2);
                n *= await v(3);
                String s = "a";
                s += await v("b");
                char c = 'a';
                c += await v(1);
                short sh = 1;
                sh += await v(2);
                long l = 1;
                l <<= await v(3);
                double d = 1;
                d /= await v(4);
                Integer boxed = 5;
                boxed -= await v(1);
                return s + n + c + sh + l + d + boxed;
                """);
        scenario("arrayElementCompoundAssignment", """
                int[] a = {1, 2};
                int i = 0;
                a[i++] += await v(10);
                numbers[n(1)] += await v(5);
                return Arrays.toString(a) + i + Arrays.toString(numbers);
                """);
        scenario("arrayIndexAndValueAwaited", """
                int[] a = new int[3];
                a[await v(1)] = await v(5);
                int[][] m = new int[await v(2)][await v(2)];
                m[1][await v(0)] = 7;
                return Arrays.toString(a) + Arrays.deepToString(m);
                """);
        scenario("assignmentAsValue", """
                String a;
                String b = (a = await v("x")) + t("y");
                return a + b;
                """);
        scenario("objectAndArrayCreation", """
                StringBuilder sb = new StringBuilder(t("a")).append(await v("b"));
                String[] arr = {t("c"), await v("d"), t("e")};
                List<String> list = new ArrayList<>(List.of(t("f"), await v("g")));
                return sb + String.join("", arr) + list;
                """);
        scenario("castAndInstanceof", """
                Object o = await this.<Object>v("str");
                String s = (String) o + await v(1);
                if (o instanceof String str && !str.isEmpty()) {
                    await v(2);
                    s += str.length();
                }
                return s + (await this.<Object>v(3) instanceof Integer);
                """);
        scenario("lambdasCaptureEachIteration", """
                List<Supplier<String>> l = new ArrayList<>();
                for (int i = 0; i < 3; i++) {
                    String x = await v("x" + i);
                    int j = i;
                    l.add(() -> x + j);
                }
                return l.stream().map(Supplier::get).collect(Collectors.joining(","));
                """);
        scenario("methodReferencesAndLambdasAsOperands", """
                Supplier<String> s = this.field::toUpperCase;
                return g(s.get(), await v("m"), List.of(1, 2).stream().map(i -> i + 1).toList().toString());
                """);
        scenario("staticCallAndTypeNames", """
                return String.valueOf(Math.max(n(1), await v(2))) + java.lang.Math.min(3, await v(4));
                """);
        scenario("incrementsAroundAwait", """
                int i = 0;
                int j = i++ + await v(10) + ++i;
                return i + "," + j;
                """);

        // Phase 5: control flow.
        scenario("ifElse", """
                String r = "";
                if (await v(true)) {
                    r += await v("a");
                } else {
                    r += "b";
                }
                if (await v(false)) r += "c"; else if (t("d").isEmpty()) r += "e"; else r += await v("f");
                if (r.isEmpty()) {
                    return "empty";
                }
                return r;
                """);
        scenario("whileLoop", """
                int sum = 0;
                int i = 0;
                while (i < await v(5)) {
                    sum += await v(i);
                    i++;
                }
                return "" + sum;
                """);
        scenario("doWhileLoop", """
                int i = 0;
                String s = "";
                do {
                    s += await v(i);
                } while (++i < 3);
                do s += "!"; while (await v(false));
                return s;
                """);
        scenario("forLoop", """
                String s = "";
                for (int i = await v(0), k = 10; i < await v(3); i += await v(1), k--) {
                    s += i + ":" + k + " ";
                }
                for (;;) {
                    if (await v(true)) break;
                }
                return s;
                """);
        scenario("enhancedFor", """
                String s = "";
                for (String x : List.of("a", "b", "c")) {
                    s += await v(x);
                }
                for (int x : await v(new int[] {1, 2})) {
                    s += x;
                }
                for (var x : numbers) s += await v(x);
                Iterable<String> it = () -> List.of("i", "j").iterator();
                for (String x : it) s += await v(x);
                return s;
                """);
        scenario("breakAndContinue", """
                String s = "";
                for (int i = 0; i < 10; i++) {
                    if (i % 2 == 0) continue;
                    if (await v(i) > 6) break;
                    s += i;
                    while (true) {
                        if (i == 3) {
                            await v("inner");
                            break;
                        }
                        break;
                    }
                }
                return s;
                """);
        scenario("labeledBreakAndContinue", """
                String s = "";
                outer:
                for (int i = 0; i < 4; i++) {
                    for (int j = 0; j < 4; j++) {
                        if (j == 2) continue outer;
                        if (i == 3) break outer;
                        s += await v(i * 10 + j) + " ";
                    }
                }
                block: {
                    s += await v("x");
                    if (s.length() > 3) break block;
                    s += "unreachable";
                }
                return s;
                """);
        scenario("verbatimLoopsJumpOutOfLoweredLoop", """
                String s = "";
                outer:
                for (int i = 0; i < 5; i++) {
                    s += await v(i);
                    for (int j = 0; j < 3; j++) {
                        if (i == 1) continue outer;
                        if (i == 3 && j == 1) break outer;
                        if (j == 2) return s + "returned";
                        s += "-" + j;
                    }
                }
                return s;
                """);
        scenario("switchStatement", """
                String s = "";
                for (int i = 0; i < 4; i++) {
                    switch (await v(i)) {
                        case 0:
                            s += "zero";
                        case 1:
                            s += await v("one");
                            break;
                        case 2: {
                            s += "two";
                            continue;
                        }
                        default:
                            s += "other";
                    }
                    s += ";";
                }
                switch (await v("b")) {
                    case "a": s += "A"; break;
                    case "b": s += await v("B");
                }
                return s;
                """);
        scenario("arrowSwitchStatement", """
                String s = "";
                for (Color c : Color.values()) {
                    switch (c) {
                        case RED -> s += await v("r");
                        case GREEN -> {
                            if (await v(true)) {
                                s += "g";
                                break;
                            }
                            s += "never";
                        }
                        default -> s += "other";
                    }
                }
                switch (await v(2)) {
                    case 1, 2 -> s += "12";
                    default -> throw new IllegalStateException();
                }
                return s;
                """);
        scenario("nestedBlocksReuseNames", """
                String s = "";
                {
                    String x = await v("a");
                    s += x;
                }
                {
                    int x = await v(1);
                    s += x;
                }
                for (int i = 0; i < 2; i++) {
                    String x;
                    x = await v("l" + i);
                    s += x;
                }
                return s;
                """);
        scenario("returnFromLoop", """
                for (int i = 0; ; i++) {
                    if (await v(i) == 3) {
                        return "found " + i;
                    }
                }
                """);
        scenario("exceptionFromAwaitPropagates", """
                t("before");
                await fail("boom");
                return t("after");
                """);

        // Phase 6: exceptions.
        scenario("tryCatch", """
                try {
                    await fail("boom");
                    return "no";
                } catch (IllegalStateException e) {
                    return "caught " + e.getMessage() + " " + await v("x");
                }
                """);
        scenario("tryCatchVerbatimThrow", """
                String s = "";
                try {
                    s += await v("a");
                    if (s.length() == 1) throw new IOException("io");
                } catch (IOException | IllegalStateException e) {
                    s += e.getMessage();
                }
                try {
                    s += await v("b");
                    Integer.parseInt("x");
                } catch (NumberFormatException e) {
                    s += "nfe";
                    e = null;
                    s += e;
                }
                return s;
                """);
        scenario("catchOrderAndRethrow", """
                try {
                    try {
                        await fail("inner");
                    } catch (IllegalArgumentException e) {
                        return "wrong";
                    }
                } catch (RuntimeException e) {
                    return "outer " + e.getMessage();
                }
                return "none";
                """);
        scenario("finallyRunsOnReturn", """
                try {
                    return await v("r");
                } finally {
                    t("fin");
                    await v(0);
                    t("fin done");
                }
                """);
        scenario("finallyOverridesReturn", """
                try {
                    t("try");
                    return "a";
                } finally {
                    if (await v(true)) {
                        return "b";
                    }
                }
                """);
        scenario("finallyRunsOnException", """
                try {
                    await fail("boom");
                } finally {
                    t("fin " + await v(1));
                }
                return "unreachable";
                """);
        scenario("exceptionInFinallyReplacesPending", """
                try {
                    try {
                        await fail("first");
                    } finally {
                        await v(1);
                        if (field != null) throw new IllegalArgumentException("second");
                    }
                } catch (RuntimeException e) {
                    return e.getMessage();
                }
                return "none";
                """);
        scenario("exceptionInCatchGoesToFinally", """
                String s = "";
                try {
                    try {
                        await fail("a");
                    } catch (IllegalStateException e) {
                        s += "catch";
                        await fail("b");
                    } finally {
                        s += " fin";
                    }
                } catch (IllegalStateException e) {
                    s += " outer " + e.getMessage();
                }
                return s;
                """);
        scenario("jumpsThroughNestedFinally", """
                String s = "";
                for (int i = 0; i < 3; i++) {
                    try {
                        try {
                            s += await v(i);
                            if (i == 0) continue;
                            if (i == 1) break;
                        } finally {
                            s += "f1";
                        }
                    } finally {
                        s += "f2" + await v("x");
                    }
                    s += "end";
                }
                return s;
                """);
        scenario("returnThroughNestedFinallyFromVerbatimCode", """
                try {
                    try {
                        await v(1);
                        for (int i = 0; i < 3; i++) {
                            if (i == 1) return "r" + i;
                        }
                    } finally {
                        t("f1");
                    }
                } finally {
                    t("f2 " + await v(2));
                }
                return "none";
                """);
        scenario("verbatimTryInsideLoweredCode", """
                String s = await v("a");
                try {
                    s += Integer.parseInt("x");
                } catch (NumberFormatException e) {
                    s += "nfe";
                } finally {
                    s += "fin";
                }
                return s;
                """);
        scenario("tryWithResources", """
                try (Res a = res("a"); var b = res("b")) {
                    t("body " + a.name + b.name);
                    await v(1);
                }
                Res c = res("c");
                try (c) {
                    await v(2);
                }
                return "ok";
                """);
        scenario("tryWithResourcesSuppressed", """
                try (Res a = badRes("a"); Res b = badRes("b")) {
                    await fail("body");
                    return "no";
                } catch (IllegalStateException e) {
                    String s = e.getMessage();
                    for (Throwable x : e.getSuppressed()) s += "," + x.getMessage();
                    return s;
                } finally {
                    t("finally");
                }
                """);
        scenario("tryWithResourcesAwaitedResource", """
                try (Res a = await v(res("a"))) {
                    return a.name + await v("!");
                }
                """);
        scenario("throwAwaitedException", """
                try {
                    throw await v(new IllegalArgumentException("x"));
                } catch (IllegalArgumentException e) {
                    return "caught " + e.getMessage();
                }
                """);
        scenario("checkedExceptionAfterAwait", """
                await v(1);
                if (field.startsWith("f")) {
                    throw new IOException("checked");
                }
                return "no";
                """);
        scenario("cancellationRunsFinally", """
                try {
                    await cancelled();
                    return "no";
                } finally {
                    t("fin " + await v(1));
                }
                """);
        scenario("wildcardCaptureSpilled", """
                return sum(nums(), await v(3));
                """);
        scenario("anonymousClassCapturesEachIteration", """
                List<Supplier<String>> l = new ArrayList<>();
                for (String x : List.of("a", "b")) {
                    await v(x);
                    l.add(new Supplier<String>() {
                        @Override
                        public String get() {
                            return x + field;
                        }
                    });
                }
                return l.get(0).get() + l.get(1).get();
                """);
        scenario("verbatimSynchronizedAndSwitchReturn", """
                for (int i = 0; ; i++) {
                    await v(i);
                    synchronized (this) {
                        if (i == 1) return "sync " + i;
                    }
                    switch (i) {
                        case 5: return "never";
                        default: t("i" + i);
                    }
                }
                """);
        scenario("voidMethodWithLoopAndFinally", """
                for (int i = 0; i < 3; i++) {
                    try {
                        if (i == 2) return;
                        await v(i);
                    } finally {
                        t("fin" + i);
                    }
                }
                t("unreachable");
                """);
        scenario("voidMethodFallsOffTheEnd", """
                if (await v(true)) {
                    t("yes");
                }
                """);
        scenario("voidMethodFails", """
                await v(1);
                throw new UnsupportedOperationException("nope");
                """);
        // Found by review: jumps out of copied code, captures, unreachable code, types, constants.
        scenario("returnInCopiedTryFinallyIsOverridden", """
                await v(1);
                try {
                    return t("a");
                } finally {
                    if (field != null) return "b";
                }
                """);
        scenario("copiedFinallyThrowsAfterReturn", """
                await v(1);
                try {
                    try {
                        return "a";
                    } finally {
                        if (field != null) throw new IllegalStateException("fin");
                    }
                } catch (IllegalStateException e) {
                    return "caught";
                }
                """);
        scenario("copiedResourceCloseFailsOnReturn", """
                await v(1);
                try (Res r = badRes("a")) {
                    return "body";
                }
                """);
        scenario("calleeWithFinally", """
                await v(1);
                try {
                    return "x";
                } finally {
                    t("fin");
                }
                """);
        scenario("callerRunsAfterCalleeFinally", """
                return await calleeWithFinally() + t("after");
                """);
        scenario("breakThroughCopiedFinallyThatThrows", """
                out: {
                    try {
                        await v(1);
                        try {
                            if (field != null) break out;
                        } finally {
                            if (field != null) throw new IllegalStateException("fin");
                        }
                    } catch (IllegalStateException e) {
                        return "caught";
                    }
                }
                return "after";
                """);
        scenario("returnThroughCopiedFinallyThatThrowsInLoweredTry", """
                try {
                    await v(1);
                    try {
                        if (field != null) return "r";
                    } finally {
                        if (field != null) throw new IllegalStateException("fin");
                    }
                } catch (IllegalStateException e) {
                    return "caught";
                } finally {
                    t("outer fin");
                }
                return "after";
                """);
        scenario("captureOfBindingAssignedInSameStatement", """
                await v(1);
                Object o = field;
                Supplier<String> s = null;
                if (o instanceof String str) {
                    s = () -> str;
                }
                return s.get();
                """);
        scenario("captureOfBindingInLoweredLoop", """
                List<Supplier<String>> l = new ArrayList<>();
                for (Object o : List.<Object>of("a", 1, "b")) {
                    await v(o);
                    if (o instanceof String s) l.add(() -> s);
                }
                return l.stream().map(Supplier::get).collect(Collectors.joining());
                """);
        scenario("captureOfLocalAssignedInSameStatement", """
                await v(1);
                String x;
                Supplier<String> s = null;
                Supplier<String> t = null;
                if (field != null) {
                    x = "set";
                    s = () -> x;
                    t = new Supplier<String>() {
                        @Override
                        public String get() {
                            return x + "!";
                        }
                    };
                }
                return s.get() + t.get();
                """);
        scenario("captureInLoweredCondition", """
                Object o = field;
                if (o instanceof String s && List.of("f0").stream().anyMatch(e -> e.equals(s)) && await v(true)) {
                    return "yes";
                }
                return "no";
                """);
        scenario("copiedIfElseThatReturns", """
                await v(1);
                if (field == null) return "a"; else return "b";
                """);
        scenario("voidCopiedIfElseThatReturns", """
                await v(1);
                if (field == null) {
                    t("a");
                    return;
                } else return;
                """);
        scenario("copiedIfElseThatJumps", """
                String s = "";
                for (int i = 0; i < 3; i++) {
                    s += await v(i);
                    if (i == 1) break; else continue;
                }
                return s;
                """);
        scenario("elseIfBranchesThatReturn", """
                if (await v(false)) {
                    t("x");
                } else if (field == null) return "a"; else return "b";
                return "c";
                """);
        scenario("iterateWildcardCapturedIterable", """
                List<? extends List<String>> ll = List.of(List.of("p", "q"));
                String s = "";
                for (String x : ll.get(0)) s += await v(x);
                return s;
                """);
        scenario("constantExpressionsAndLocalConstants", """
                final int K = 10;
                final String C = "c";
                byte[] bs = {1 + 1, (byte) (int) await v(3)};
                byte b = K;
                String s = await v("c");
                switch (s) {
                    case C: s += K;
                }
                {
                    int K2 = 5;
                    s += K2;
                }
                return Arrays.toString(bs) + b + s;
                """);
        scenario("fBoundedWildcardCapture", """
                Enum<?> e = Color.RED;
                String n = e.getDeclaringClass().getSimpleName();
                return await v(n) + e.name();
                """);
        // Found by the second review: overridden deferred jumps, constants.
        scenario("deferredReturnOverriddenByBreakInFinally", """
                await v(1);
                inner: {
                    try {
                        if (field != null) return t("a");
                    } finally {
                        if (field != null) break inner;
                    }
                }
                return "b";
                """);
        scenario("deferredReturnAbandonedByCaughtException", """
                await v(1);
                try {
                    try {
                        if (field != null) return t("a");
                    } finally {
                        if (field != null) throw new IllegalStateException("x");
                    }
                } catch (IllegalStateException e) {
                    t("caught");
                }
                return "after";
                """);
        scenario("deferredReturnInsideFinallyAbandoned", """
                await v(1);
                try {
                    return t("a");
                } finally {
                    inner: {
                        try {
                            if (field != null) return t("b");
                        } finally {
                            if (field != null) break inner;
                        }
                    }
                }
                """);
        scenario("abandonedDeferredReturnKeepsPendingReturn", """
                try {
                    return await v("orig");
                } finally {
                    try {
                        try {
                            if (field != null) return t("a");
                        } finally {
                            if (field != null) throw new IllegalStateException("x");
                        }
                    } catch (IllegalStateException e) {
                        await v("caught");
                    }
                }
                """);
        scenario("deferredContinueOverriddenByBreak", """
                String s = "";
                for (int i = 0; i < 3; i++) {
                    s += await v(i);
                    inner: {
                        try {
                            if (i == 1) continue;
                        } finally {
                            if (i == 1) break inner;
                        }
                    }
                    s += "|";
                }
                return s;
                """);
        scenario("constantFieldThroughInstanceIsEvaluated", """
                String s = "" + Integer.valueOf(n(1)).MAX_VALUE + await v("x");
                return s;
                """);
        scenario("localConstantDoesNotShadowFieldOutsideItsBlock", """
                String s = "";
                {
                    final String field = "c";
                    s += field + await v("");
                }
                Supplier<Object> f = () -> field;
                return s + field + f.get();
                """);
        scenario("textBlocksKeepTheirLines", """
                await v(1);
                if (field != null) {
                    final String K = \"""
                  k
                  \""";
                    String s = \"""
                left
                        deeper
                \""";
                    return s + K + await v("");
                }
                if (field != null) {
                    String s = \"""
                  left
                    right
                \""";
                    return s;
                }
                return "";
                """);
        scenario("completionStageMethods", """
                String a = await stage(t("a"));
                String b = await stage(await stage(t("b")));
                return a + b + await v("end");
                """);
        scenario("completionStageFailure", """
                try {
                    await stageFail(t("x"));
                } catch (IllegalStateException e) {
                    return e.getMessage() + n(1);
                }
                return "none";
                """);
        scenario("catchThrowable", """
                try {
                    await fail("x");
                } catch (Throwable t) {
                    return t.getClass().getSimpleName();
                }
                return "none";
                """);
    }

    private static Class<?> asyncClass;
    private static Class<?> referenceClass;

    /** The source of the class that holds all scenarios as async methods. */
    static String sourceText() {
        StringBuilder source = new StringBuilder(HEADER);
        SCENARIOS.forEach((name, body) -> {
            source.append("    public async CompletableFuture<").append(name.startsWith("void") ? "Void" : "String")
                    .append("> ").append(name).append("() {\n");
            body.lines().forEach(l -> source.append("        ").append(l).append('\n'));
            source.append("    }\n\n");
        });
        source.append("}\n");
        return source.toString();
    }

    private static synchronized void compile() throws Exception {
        if (asyncClass != null) {
            return;
        }
        String text = sourceText();
        Class<?> async = Transpile.load("t.Case", text);
        referenceClass = JavacHarness.compile(Map.of("t/Case.java", reference(text), "t/Ref.java", REF))
                .loadClass("t.Case");
        asyncClass = async;
    }

    static final String REF = """
            package t;

            import java.util.concurrent.CancellationException;
            import java.util.concurrent.CompletionException;
            import java.util.concurrent.CompletionStage;

            public final class Ref {
                private Ref() {
                }

                public static <T> T await(CompletionStage<? extends T> stage, java.util.concurrent.Executor executor)
                        throws Throwable {
                    java.util.Objects.requireNonNull(executor);
                    return await(stage);
                }

                public static <T> T await(CompletionStage<? extends T> stage) throws Throwable {
                    try {
                        return stage.toCompletableFuture().join();
                    } catch (CompletionException e) {
                        throw e.getCause() != null ? e.getCause() : e;
                    } catch (CancellationException e) {
                        throw e;
                    }
                }
            }
            """;

    /** The synchronous reference: await waits, return completes, any exception fails the result. */
    static String reference(String text) {
        ParsedUnit unit = ParsedUnit.parse(new SourceFile("Case.jasync", text));
        TokenStreamRewriter w = new TokenStreamRewriter(unit.tokens());
        for (AsyncMethod m : AsyncValidator.validate(unit).methods()) {
            for (Token t : m.asyncModifiers()) {
                w.delete(t);
            }
            w.insertAfter(m.body().getStart(), " try { if (true) {");
            w.insertBefore(m.body().getStop(), "} return java.util.concurrent.CompletableFuture.completedFuture(null);"
                    + " } catch (java.lang.Throwable $t) {"
                    + " return java.util.concurrent.CompletableFuture.failedFuture($t); } ");
            for (JavaAsyncParser.StatementContext r : m.returns()) {
                if (r.expression().isEmpty()) {
                    w.insertBefore(r.getStop(), " java.util.concurrent.CompletableFuture.completedFuture(null)");
                } else {
                    w.insertBefore(r.expression(0).getStart(), "java.util.concurrent.CompletableFuture.completedFuture(");
                    w.insertAfter(r.expression(0).getStop(), ")");
                }
            }
            for (JavaAsyncParser.AwaitExpressionContext a : m.awaits()) {
                w.replace(a.AWAIT().getSymbol(), "Ref.await(");
                var on = javaasync.grammar.JavaAsyncParserBase.onClauseOf(a);
                if (on == null) {
                    w.insertAfter(a.expression().getStop(), ")");
                } else {
                    w.replace(on.ON().getSymbol(), ",");
                    w.insertAfter(on.expression(1).getStop(), ")");
                }
            }
        }
        return w.getText();
    }

    static String outcome(Class<?> type, String scenario, boolean delayed) throws Exception {
        Object instance = type.getConstructor().newInstance();
        type.getField("delayed").setBoolean(instance, delayed);
        Method method = type.getMethod(scenario);
        CompletableFuture<?> result;
        try {
            result = (CompletableFuture<?>) method.invoke(instance);
        } catch (InvocationTargetException e) {
            return "threw synchronously: " + e.getCause();
        }
        String value;
        try {
            value = "returned " + result.get(10, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            value = "failed " + e.getCause();
        } catch (CancellationException e) {
            value = "cancelled";
        }
        @SuppressWarnings("unchecked")
        List<String> log = (List<String>) type.getField("log").get(instance);
        synchronized (log) {
            return new ArrayList<>(log) + " => " + value;
        }
    }

    @TestFactory
    Stream<DynamicTest> asyncMethodsBehaveLikeTheirSynchronousReference() {
        return SCENARIOS.keySet().stream().map(name -> DynamicTest.dynamicTest(name, () -> {
            compile();
            String expected = outcome(referenceClass, name, false);
            assertEquals(expected, outcome(asyncClass, name, false), "already complete futures");
            assertEquals(expected, outcome(asyncClass, name, true), "futures completed later");
        }));
    }

    /** The reference must itself be sensible: spot-check a few expected outcomes. */
    @TestFactory
    Stream<DynamicTest> referenceOutcomes() {
        Map<String, String> expected = Map.of(
                "binaryOperandsLeftToRight", "[a, v:b, c, v:d] => returned abcd",
                "fieldReadBeforeAwaitThatChangesIt", "[] => returned f0f1f1",
                "localReadBeforeAssignmentInOperand", "[v:2] => returned 122",
                "lambdasCaptureEachIteration", "[v:x0, v:x1, v:x2] => returned x00,x11,x22",
                "finallyOverridesReturn", "[try, v:true] => returned b",
                "tryWithResourcesSuppressed",
                "[open a, open b, fail:body, close b, close a, finally] => returned body,close b,close a");
        return expected.entrySet().stream().map(e -> DynamicTest.dynamicTest(e.getKey(), () -> {
            compile();
            assertEquals(e.getValue(), outcome(referenceClass, e.getKey(), false));
        }));
    }
}
