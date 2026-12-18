package demo;

import java.util.concurrent.ExecutionException;

/** Plain Java that calls an async method written in JavaAsync. */
public final class App {

    private App() {
    }

    public static String run(String name) throws ExecutionException, InterruptedException {
        return new Greeter().greet(name).get();
    }
}
