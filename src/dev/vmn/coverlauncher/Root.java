package dev.vmn.coverlauncher;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** One long-lived {@code su} shell, so injected input does not pay su start-up cost each time. */
final class Root {
    private static final String END = "__COVER_END__";
    private static final int TIMEOUT_S = 15;
    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor();

    private static Process proc;
    private static BufferedWriter in;
    private static BufferedReader out;

    private Root() {}

    /** Runs {@code cmd} as root and returns its combined stdout/stderr. Blocking: never call on the main thread. */
    static synchronized String run(String cmd) throws IOException {
        if (proc == null || !proc.isAlive()) {
            proc = new ProcessBuilder("su").redirectErrorStream(true).start();
            in = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream()));
            out = new BufferedReader(new InputStreamReader(proc.getInputStream()));
        }
        Process p = proc;
        AtomicBoolean settled = new AtomicBoolean(); // set once, by whichever of the command and its timeout is first
        // magiskd owns the shell, so killing su may leave the pipe open: destroy() must also close it to free readLine().
        // Not out.close(): that waits for the lock the blocked readLine() holds.
        Future<?> timeout = TIMER.schedule(() -> {
            if (settled.compareAndSet(false, true)) p.destroy();
        }, TIMEOUT_S, TimeUnit.SECONDS);
        try {
            String result = exchange(cmd);
            if (settled.compareAndSet(false, true)) return result;
            throw new IOException("shell destroyed");
        } catch (IOException e) {
            proc = null; // a destroyed process can still look alive for a moment
            p.destroy();
            if (settled.get()) throw new IOException("root command timed out after " + TIMEOUT_S + " s: " + cmd, e);
            throw e;
        } finally {
            timeout.cancel(false);
        }
    }

    private static String exchange(String cmd) throws IOException {
        // Bare echo first: output without a trailing newline (cat of a file) would otherwise glue onto the marker.
        in.write(cmd + "\necho\necho " + END + "\n");
        in.flush();
        StringBuilder sb = new StringBuilder();
        for (String line; (line = out.readLine()) != null; ) {
            if (line.equals(END)) return sb.toString();
            sb.append(line).append('\n');
        }
        throw new IOException("su exited (root denied?)");
    }
}
