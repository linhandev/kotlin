import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class ParallelFailureProbe {
    public static void main(String[] args) throws Exception {
        PrintStream original = System.out;
        Set<String> failures = ConcurrentHashMap.newKeySet();
        CountDownLatch ready = new CountDownLatch(2);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PrintStream gate = new PrintStream(output) {
            @Override public void println(Object text) { println(String.valueOf(text)); }
            @Override public void println(String text) {
                Thread thread = Thread.currentThread();
                if (!thread.getName().startsWith("pool-")) return;
                String marker = "failed-fragment-" + thread.getName() + ".kt";
                if (!failures.add(marker)) return;
                ready.countDown();
                try {
                    if (!ready.await(30, TimeUnit.SECONDS)) throw new AssertionError("Missing second worker");
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                throw new IllegalStateException(marker);
            }
        };
        System.setOut(gate);
        try {
            Class<?> compiler = Class.forName("org.jetbrains.kotlin.cli.bc.K2Native");
            Object result = compiler.getMethod("exec", PrintStream.class, String[].class)
                    .invoke(compiler.getConstructor().newInstance(), new PrintStream(output), args);
            original.println("COMPILER_RESULT=" + result);
        } finally {
            System.setOut(original);
        }
        String report = output.toString();
        long reported = failures.stream().filter(report::contains).count();
        original.println("FAILED_WORKERS=" + failures.size() + " REPORTED=" + reported);
        if (failures.size() < 2 || reported != failures.size()) throw new AssertionError(report);
    }
}
