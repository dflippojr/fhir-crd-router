package io.github.dflippojr.fhircrdrouter.credential.local;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #99: a writer killed with SIGKILL at a random point never costs an acknowledged secret, never
 * replaces {@code key.bin} and never leaves a store that fails to load.
 *
 * <p>Four lanes run at once, each with its own directory and at most one child JVM at a time. A
 * child loops {@code put}, {@code remove} and first-use key creation in a new store, logging each
 * operation to a side log before it starts and again once it returns. After two acknowledged puts,
 * the lane kills it after a random delay with {@link Process#destroyForcibly()} and checks the
 * directory with fresh instances, then starts the next child on the same directory. On POSIX the child runs with umask
 * 000, so a file that is not owner-only from creation shows up in the permissions check.
 *
 * <p>The seed is printed; {@code -Dcrash.seed=<seed>} repeats the same operations and kill delays
 * (where a kill lands still depends on timing).
 *
 * <p>Each child has its own time limit, {@link #CHILD_LIMIT}, so a busy computer makes the run longer but does
 * not fail it (#285). The limit on the whole test only ends a hang in this JVM.
 */
@Timeout(value = 30, unit = TimeUnit.MINUTES)
class CrashDurabilityIT {

    private static final int LANES = 4;
    private static final int ITERATIONS_PER_LANE = 25;
    private static final int MAX_KILL_DELAY_MS = 250;
    /**
     * How long one child may take to acknowledge its first writes, and to be gone once killed. It takes a
     * second or two, and a few on a busy computer.
     */
    private static final Duration CHILD_LIMIT = Duration.ofSeconds(60);
    private static final boolean POSIX = FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    /** The reference the parent's probe write puts and removes; children name theirs {@code i<n>-<m>}. */
    private static final String PROBE = "probe-120";

    @Test
    void aKilledWriterNeverLosesAnAcknowledgedSecretOrReplacesTheKey(@TempDir Path root) throws Exception {
        long seed = Long.getLong("crash.seed", System.nanoTime());
        System.out.println("CrashDurabilityIT (credential store): seed " + seed + ", " + LANES + " lanes x "
                + ITERATIONS_PER_LANE + " kills; rerun with -Dcrash.seed=" + seed);
        long started = System.nanoTime();
        Random seeds = new Random(seed);
        ExecutorService pool = Executors.newFixedThreadPool(LANES);
        List<LaneResult> results = new ArrayList<>();
        try {
            CompletionService<LaneResult> lanes = new ExecutorCompletionService<>(pool);
            for (int lane = 0; lane < LANES; lane++) {
                Lane task = new Lane(lane, root.resolve("lane-" + lane), seeds.nextLong());
                lanes.submit(task::run);
            }
            // The first lane to fail ends the run, whatever the others are doing.
            for (int lane = 0; lane < LANES; lane++) {
                results.add(lanes.take().get());
            }
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(CHILD_LIMIT.toSeconds(), TimeUnit.SECONDS);
        }
        results.sort(Comparator.comparingInt(LaneResult::lane));

        int kills = results.stream().mapToInt(LaneResult::kills).sum();
        int acknowledged = results.stream().mapToInt(LaneResult::acknowledged).sum();
        int inFlight = results.stream().mapToInt(LaneResult::killedMidOperation).sum();
        int keysCreated = results.stream().mapToInt(LaneResult::keysCreated).sum();
        int temporaryFiles = results.stream().mapToInt(LaneResult::temporaryFilesLeft).sum();
        System.out.printf("CrashDurabilityIT (credential store): seed %d, %d kills (%d mid-operation), "
                        + "%d acknowledged operations, %d first-use keys, %d temporary files left, %d ms%n",
                seed, kills, inFlight, acknowledged, keysCreated, temporaryFiles,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        results.forEach(r -> System.out.println("  " + r));
        assertEquals(LANES * ITERATIONS_PER_LANE, kills);
        assertTrue(acknowledged > kills, "the children barely ran; the kills tested little");
    }

    /** #135: startup slower than the entire kill window must still leave acknowledged saves. */
    @Test
    void aSlowWriterStillAcknowledgesSavesBeforeItIsKilled(@TempDir Path root) throws Exception {
        long seed = 135;
        Lane lane = new Lane(0, root, seed);
        Files.createDirectories(root);
        Process child = lane.start(0, seed, MAX_KILL_DELAY_MS + 50);
        Lane.killAfterReady(child, seed, CHILD_LIMIT);
        Operations operations = Operations.read(root.resolve("operations.log"));
        assertTrue(operations.acknowledgedOf("put").size() >= 2,
                "a slow child was killed before two saves were acknowledged: " + operations.acknowledged);
        lane.check(operations, 0, "slow child seed " + seed);
    }

    /** #285: a child that never gets to work fails the run once its limit is over, and does not outlive it. */
    @Test
    void aHungWriterFailsAtItsLimit(@TempDir Path root) throws Exception {
        Process child = new Lane(0, root, 285).start(0, 285, Integer.MAX_VALUE);

        AssertionError failure = assertThrows(AssertionError.class,
                () -> Lane.killAfterReady(child, 285, Duration.ofSeconds(2)));

        assertTrue(failure.getMessage().startsWith("child was not ready within PT2S"), failure.getMessage());
        assertFalse(child.isAlive());
    }

    record LaneResult(int lane, long seed, int kills, int acknowledged, int killedMidOperation, int keysCreated,
                      int temporaryFilesLeft, List<Long> iterationSeeds) {
        @Override
        public String toString() {
            return "lane " + lane + " seed " + seed + ": " + kills + " kills, " + acknowledged + " acknowledged, "
                    + killedMidOperation + " mid-operation, " + keysCreated + " first-use keys, "
                    + temporaryFilesLeft + " temporary files left; iteration seeds " + iterationSeeds;
        }
    }

    /** One directory, killed and checked {@link #ITERATIONS_PER_LANE} times. */
    private static final class Lane {
        private final int lane;
        private final Path dir;
        private final long seed;
        private final Path log;
        private byte[] firstKey;
        private int leftovers;

        Lane(int lane, Path dir, long seed) {
            this.lane = lane;
            this.dir = dir;
            this.seed = seed;
            this.log = dir.resolve("operations.log");
        }

        LaneResult run() throws Exception {
            Files.createDirectories(dir);
            Random random = new Random(seed);
            List<Long> iterationSeeds = new ArrayList<>();
            int midOperation = 0;
            for (int iteration = 0; iteration < ITERATIONS_PER_LANE; iteration++) {
                long iterationSeed = random.nextLong();
                iterationSeeds.add(iterationSeed);
                Process child = start(iteration, iterationSeed);
                killAfterReady(child, iterationSeed, CHILD_LIMIT);
                String where = "lane " + lane + " iteration " + iteration + " seed " + iterationSeed;
                Operations operations = Operations.read(log);
                check(operations, iteration, where);
                if (operations.lastIsInFlight()) {
                    midOperation++;
                }
            }
            Operations operations = Operations.read(log);
            return new LaneResult(lane, seed, ITERATIONS_PER_LANE, operations.acknowledged.size(), midOperation,
                    operations.acknowledgedOf("create").size(), leftovers, iterationSeeds);
        }

        private static void killAfterReady(Process child, long iterationSeed, Duration limit) throws Exception {
            boolean gone;
            try {
                awaitReady(child, limit);
                Thread.sleep(new Random(iterationSeed).nextInt(MAX_KILL_DELAY_MS));
            } finally {
                child.destroyForcibly();
                gone = child.waitFor(limit.toMillis(), TimeUnit.MILLISECONDS);
            }
            assertTrue(gone, "child was not gone within " + limit + " of being killed");
        }

        private Process start(int iteration, long iterationSeed) throws IOException {
            return start(iteration, iterationSeed, 0);
        }

        private Process start(int iteration, long iterationSeed, int startupDelayMs) throws IOException {
            List<String> command = new ArrayList<>();
            if (POSIX) {
                command.addAll(List.of("/bin/sh", "-c", "umask 000 && exec \"$@\"", "sh"));
            }
            command.addAll(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Xmx48m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1",
                    "-cp", System.getProperty("java.class.path"), WriterProcess.class.getName(),
                    dir.toString(), log.toString(), String.valueOf(iteration), String.valueOf(iterationSeed),
                    String.valueOf(startupDelayMs)));
            return new ProcessBuilder(command).redirectErrorStream(true).start();
        }

        /** Reads on a thread of its own: a read from a child that hangs ends only when the child is killed. */
        private static void awaitReady(Process child, Duration limit) throws Exception {
            CompletableFuture<Void> ready = new CompletableFuture<>();
            Thread reader = new Thread(() -> {
                try {
                    readUntilReady(child);
                    ready.complete(null);
                } catch (Throwable t) {
                    ready.completeExceptionally(t);
                }
            }, "crash-child-output");
            reader.setDaemon(true);
            reader.start();
            try {
                ready.get(limit.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                throw new AssertionError("child was not ready within " + limit, e);
            } catch (ExecutionException e) {
                throw new IllegalStateException("child failed before it was ready", e.getCause());
            }
        }

        private static void readUntilReady(Process child) throws IOException {
            BufferedReader out = new BufferedReader(new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8));
            String line;
            StringBuilder seen = new StringBuilder();
            while ((line = out.readLine()) != null) {
                if (line.equals(WriterProcess.READY)) {
                    return;
                }
                seen.append(line).append('\n');
            }
            throw new IllegalStateException("child exited before it was ready:\n" + seen);
        }

        private void check(Operations operations, int iteration, String where) throws IOException {
            Path main = dir.resolve("main");
            var fresh = new EncryptedLocalCredentialProvider(main, null, Duration.ZERO);
            for (String ref : operations.started("put")) {
                Optional<String> resolved = fresh.resolve(ref);
                if (operations.isAcknowledged("remove", ref)) {
                    assertEquals(Optional.empty(), resolved, where + ": acknowledged remove of " + ref + " was lost");
                } else if (operations.isAcknowledged("put", ref) && !operations.wasStarted("remove", ref)) {
                    assertEquals(Optional.of(secret(ref)), resolved, where + ": acknowledged put of " + ref + " was lost");
                } else {
                    assertTrue(resolved.isEmpty() || resolved.get().equals(secret(ref)),
                            where + ": in-flight operation on " + ref + " left a wrong value");
                }
            }
            Set<String> known = new HashSet<>(operations.started("put"));
            Set<String> stored = entries(main.resolve("secrets.properties"));
            stored.removeAll(known);
            assertEquals(Set.of(), stored, where + ": the store holds references nobody put");

            Path keyFile = main.resolve("key.bin");
            if (Files.exists(keyFile)) {
                byte[] current = Files.readAllBytes(keyFile);
                if (firstKey == null) {
                    firstKey = current;
                }
                assertArrayEquals(firstKey, current, where + ": key.bin is not the first key ever created");
            }
            // Checked and counted before any probe write sweeps the temporary files that kills left.
            checkPermissions(where);
            leftovers += temporaryFiles().size();
            for (String name : operations.started("create")) {
                if (name.startsWith("i" + iteration + "-")) {
                    checkFirstUse(dir.resolve("first-use").resolve(name), name,
                            operations.isAcknowledged("create", name), where);
                }
            }
            // One completed write to main/, which removes the temporary files that killed writers left
            // (#120); the first-use stores already had theirs in checkFirstUse. A put and a remove of a
            // reserved reference no child ever puts, so the store's references are as they were.
            Set<String> beforeProbe = entries(main.resolve("secrets.properties"));
            fresh.put(PROBE, secret(PROBE));
            fresh.remove(PROBE);
            assertEquals(beforeProbe, entries(main.resolve("secrets.properties")),
                    where + ": the probe write changed the references in main");
            checkPermissions(where);
            assertEquals(List.of(), temporaryFiles(), where + ": a write left another writer's temporary file behind");
        }

        private List<Path> temporaryFiles() throws IOException {
            try (Stream<Path> files = Files.walk(dir)) {
                return files.filter(f -> f.getFileName().toString().endsWith(".tmp")).map(dir::relativize).toList();
            }
        }

        /**
         * A store whose first {@code put} was acknowledged resolves it; one whose first {@code put}
         * was killed may hold it or not. Either way the next {@code put} keeps any key on disk.
         */
        private static void checkFirstUse(Path store, String name, boolean acknowledged, String where) throws IOException {
            Path keyFile = store.resolve("key.bin");
            var fresh = new EncryptedLocalCredentialProvider(store, null, Duration.ZERO);
            Optional<String> resolved = fresh.resolve("first");
            if (acknowledged) {
                assertEquals(Optional.of(secret(name)), resolved, where + ": acknowledged first put in " + name + " was lost");
            } else {
                assertTrue(resolved.isEmpty() || resolved.get().equals(secret(name)), where + ": " + name);
            }
            byte[] before = Files.exists(keyFile) ? Files.readAllBytes(keyFile) : null;
            fresh.put("probe", secret(name + "-probe"));
            if (before != null) {
                assertArrayEquals(before, Files.readAllBytes(keyFile), where + ": a put replaced key.bin in " + name);
            }
            var again = new EncryptedLocalCredentialProvider(store, null, Duration.ZERO);
            assertEquals(Optional.of(secret(name + "-probe")), again.resolve("probe"), where + ": " + name);
            assertEquals(resolved, again.resolve("first"), where + ": " + name);
        }

        /** Every file in the lane is owner-only where POSIX applies, including temporary files a kill left. */
        private void checkPermissions(String where) throws IOException {
            if (!POSIX) {
                return;
            }
            try (Stream<Path> files = Files.walk(dir)) {
                for (Path file : files.filter(Files::isRegularFile).toList()) {
                    String name = file.getFileName().toString();
                    if (file.equals(log)) {
                        continue;
                    }
                    assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)),
                            where + ": " + dir.relativize(file) + " is not owner-only");
                    assertTrue(name.equals("key.bin") || name.equals("secrets.properties") || name.equals("secrets.lock")
                            || name.endsWith(".tmp"), where + ": unexpected file " + dir.relativize(file));
                }
            }
        }

        private static Set<String> entries(Path secretsFile) throws IOException {
            if (Files.notExists(secretsFile)) {
                return new HashSet<>();
            }
            Properties properties = new Properties();
            try (InputStream in = Files.newInputStream(secretsFile)) {
                properties.load(in);
            }
            return new HashSet<>(properties.stringPropertyNames());
        }
    }

    static String secret(String ref) {
        return "synthetic-secret-" + ref;
    }

    /**
     * The side log: {@code begin <op> <name>} before an operation and {@code ack <op> <name>} once
     * it returned. The child that wrote a {@code begin} without an {@code ack} was killed during it.
     */
    private record Operations(Map<String, Set<String>> started, Map<String, Set<String>> acknowledgedByOp,
                              List<String> acknowledged, boolean lastIsInFlight) {

        static Operations read(Path log) throws IOException {
            Map<String, Set<String>> started = new HashMap<>();
            Map<String, Set<String>> acknowledgedByOp = new HashMap<>();
            List<String> acknowledged = new ArrayList<>();
            String last = "";
            if (Files.exists(log)) {
                String content = Files.readString(log, StandardCharsets.UTF_8);
                for (String line : content.substring(0, content.lastIndexOf('\n') + 1).split("\n")) {
                    String[] parts = line.split(" ");
                    if (parts.length != 3) {
                        continue;
                    }
                    Map<String, Set<String>> target = parts[0].equals("begin") ? started : acknowledgedByOp;
                    target.computeIfAbsent(parts[1], ignored -> new HashSet<>()).add(parts[2]);
                    if (parts[0].equals("ack")) {
                        acknowledged.add(line);
                    }
                    last = parts[0];
                }
            }
            return new Operations(started, acknowledgedByOp, acknowledged, last.equals("begin"));
        }

        Set<String> started(String op) {
            return started.getOrDefault(op, Set.of());
        }

        Set<String> acknowledgedOf(String op) {
            return acknowledgedByOp.getOrDefault(op, Set.of());
        }

        boolean wasStarted(String op, String name) {
            return started(op).contains(name);
        }

        boolean isAcknowledged(String op, String name) {
            return acknowledgedOf(op).contains(name);
        }
    }

    /**
     * Child process: loops writes on {@code <dir>/main} and first-use key creation in new stores
     * under {@code <dir>/first-use} until it is killed, or until its parent goes away and its
     * standard input closes.
     */
    public static final class WriterProcess {
        /** Emitted once, after two saves returned and their acknowledgements reached the side log. */
        static final String READY = "READY";

        public static void main(String[] args) throws IOException, InterruptedException {
            Path dir = Path.of(args[0]);
            int iteration = Integer.parseInt(args[2]);
            Random random = new Random(Long.parseLong(args[3]));
            Thread watchdog = new Thread(() -> {
                try {
                    while (System.in.read() >= 0) {
                        // Wait for the parent to close the pipe.
                    }
                } catch (IOException ignored) {
                    // Treated as the parent going away.
                }
                Runtime.getRuntime().halt(2);
            });
            watchdog.setDaemon(true);
            watchdog.start();
            try (FileOutputStream log = new FileOutputStream(args[1], true)) {
                var provider = new EncryptedLocalCredentialProvider(dir.resolve("main"), null, Duration.ZERO);
                List<String> mine = new ArrayList<>();
                // Test hook: emulate a host whose first durable write outlasts the kill window.
                Thread.sleep(Integer.parseInt(args[4]));
                int saves = 0;
                for (int n = 0; ; n++) {
                    String name = "i" + iteration + "-" + n;
                    int choice = random.nextInt(10);
                    if (choice < 6 || mine.isEmpty()) {
                        logLine(log, "begin put " + name);
                        provider.put(name, secret(name));
                        logLine(log, "ack put " + name);
                        mine.add(name);
                        // #135: start the random kill window only after this child has durable work.
                        // Two acknowledged saves per child keep acknowledged > kills independent of host speed.
                        if (++saves == 2) {
                            System.out.println(READY);
                            System.out.flush();
                        }
                    } else if (choice < 9) {
                        String ref = mine.remove(random.nextInt(mine.size()));
                        logLine(log, "begin remove " + ref);
                        provider.remove(ref);
                        logLine(log, "ack remove " + ref);
                    } else {
                        logLine(log, "begin create " + name);
                        new EncryptedLocalCredentialProvider(dir.resolve("first-use").resolve(name), null, Duration.ZERO)
                                .put("first", secret(name));
                        logLine(log, "ack create " + name);
                    }
                }
            }
        }

        /** One unbuffered write per line, so a kill can only cut the log between lines. */
        private static void logLine(FileOutputStream log, String line) {
            try {
                log.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
