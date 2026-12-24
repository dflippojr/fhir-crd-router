package io.github.dflippojr.fhircrdrouter.credential.local;

import io.github.dflippojr.fhircrdrouter.core.audit.AuditEvent;
import io.github.dflippojr.fhircrdrouter.core.audit.AuditSink;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.abort;

/** #266: instances that reach one directory by different paths share one mutex. */
class EncryptedLocalCredentialProviderSharedDirectoryTest {

    private static final String NESTED = "already being written by this thread";

    @Test
    void instancesOnADirectoryAndOnALinkToItLoseNoPut(@TempDir Path root) throws Exception {
        int perWriter = 200;
        Path dir = Files.createDirectory(root.resolve("store"));
        Path link = linkTo(dir, root.resolve("link"));
        List<Path> paths = List.of(dir, link);
        List<String> failures = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(paths.size());
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<List<String>>> writers = new ArrayList<>();
            for (int w = 0; w < paths.size(); w++) {
                int writer = w;
                var provider = new EncryptedLocalCredentialProvider(paths.get(w), null, Duration.ZERO);
                writers.add(pool.submit(() -> {
                    List<String> failed = new ArrayList<>();
                    start.await();
                    for (int i = 0; i < perWriter; i++) {
                        try {
                            provider.put("w" + writer + "-" + i, "secret-" + writer + "-" + i);
                        } catch (IllegalStateException e) {
                            failed.add(e.getMessage());
                        }
                    }
                    return failed;
                }));
            }
            start.countDown();
            for (Future<List<String>> writer : writers) {
                failures.addAll(writer.get(60, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(0, failures.size(), () -> failures.size() + " of 400 puts failed, first: " + failures.get(0));
        var fresh = new EncryptedLocalCredentialProvider(dir, null, Duration.ZERO);
        for (int w = 0; w < paths.size(); w++) {
            for (int i = 0; i < perWriter; i++) {
                assertEquals(Optional.of("secret-" + w + "-" + i), fresh.resolve("w" + w + "-" + i));
            }
        }
    }

    /** Another way to write the path of the store directory. */
    enum Spelling {
        SAME_PATH, DOT, PARENT_AND_BACK, LINK_TO_DIRECTORY, LINK_TO_PARENT, LINK_TO_LINK;

        Path of(Path dir) throws IOException {
            Path parent = dir.getParent();
            return switch (this) {
                case SAME_PATH -> dir;
                case DOT -> dir.resolve(".");
                case PARENT_AND_BACK -> dir.resolve("..").resolve(dir.getFileName());
                case LINK_TO_DIRECTORY -> linkTo(dir, parent.resolve("link"));
                case LINK_TO_PARENT -> linkTo(parent, parent.resolve("up")).resolve(dir.getFileName());
                case LINK_TO_LINK -> linkTo(linkTo(dir, parent.resolve("link")), parent.resolve("link-2"));
            };
        }
    }

    /** The class-level check: a second writer waits for the first, however its path to the directory is written. */
    @ParameterizedTest
    @EnumSource(Spelling.class)
    void aWriterWaitsForAnotherWhateverPathItUses(Spelling spelling, @TempDir Path root) throws Exception {
        Path dir = Files.createDirectory(root.resolve("store"));
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AuditSink blocking = (ctx, action, targetKind, targetId, environment, outcome, changedFields) -> {
            if (outcome == AuditEvent.Outcome.ATTEMPTED) {
                writing.countDown();
                awaitLatch(release);
            }
            return null;
        };
        var first = new EncryptedLocalCredentialProvider(dir, blocking, Duration.ZERO);
        var second = new EncryptedLocalCredentialProvider(spelling.of(dir), null, Duration.ZERO);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> firstPut = pool.submit(() -> first.put("first", "first-secret"));
            awaitLatch(writing);
            AtomicReference<Thread> waiter = new AtomicReference<>();
            Future<?> secondPut = pool.submit(() -> {
                waiter.set(Thread.currentThread());
                second.put("second", "second-secret");
            });
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!secondPut.isDone() && !waitsForTheMutex(waiter.get()) && System.nanoTime() < deadline) {
                LockSupport.parkNanos(100_000);
            }
            boolean endedEarly = secondPut.isDone();
            release.countDown();
            firstPut.get(10, TimeUnit.SECONDS);
            secondPut.get(10, TimeUnit.SECONDS);
            assertFalse(endedEarly, "the second writer did not wait");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        var fresh = new EncryptedLocalCredentialProvider(dir, null, Duration.ZERO);
        assertEquals(Optional.of("first-secret"), fresh.resolve("first"));
        assertEquals(Optional.of("second-secret"), fresh.resolve("second"));
    }

    private static boolean waitsForTheMutex(Thread thread) {
        return thread != null && thread.getState() == Thread.State.WAITING && Arrays.stream(thread.getStackTrace())
                .anyMatch(frame -> frame.getClassName().equals(ReentrantLock.class.getName()));
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "latch not released");
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aNestedPutThroughALinkStillFailsAtOnceAsNested(@TempDir Path root) throws Exception {
        Path dir = Files.createDirectory(root.resolve("store"));
        var inner = new EncryptedLocalCredentialProvider(linkTo(dir, root.resolve("link")), null, Duration.ZERO);
        AuditSink reentrant = (ctx, action, targetKind, targetId, environment, outcome, changedFields) -> {
            if (outcome == AuditEvent.Outcome.ATTEMPTED) {
                inner.put("nested", "nested-secret");
            }
            return null;
        };
        var outer = new EncryptedLocalCredentialProvider(dir, reentrant, Duration.ZERO);

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> outer.put("outer", "secret"));

        assertTrue(failure.getMessage().contains(NESTED), failure.getMessage());
    }

    /** The mutex cannot cover other code in this JVM that locks the file itself, so the message must not blame a nested call. */
    @Test
    void aLockHeldByOtherCodeInThisJvmIsNotReportedAsANestedWrite(@TempDir Path dir) throws Exception {
        var provider = new EncryptedLocalCredentialProvider(dir, null, Duration.ZERO);
        provider.put("before", "before-secret");
        Path lockFile = dir.resolve("secrets.lock");
        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.WRITE);
             FileLock held = channel.lock()) {
            assertTrue(held.isValid());

            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> provider.put("during", "during-secret"));

            assertFalse(failure.getMessage().contains(NESTED), failure.getMessage());
            assertTrue(failure.getMessage().contains(lockFile.toString()), failure.getMessage());
        }
        provider.put("after", "after-secret");
        assertEquals(Optional.of("after-secret"), provider.resolve("after"));
        assertEquals(Optional.empty(), provider.resolve("during"));
    }

    private static Path linkTo(Path dir, Path link) {
        try {
            return Files.createSymbolicLink(link, dir);
        } catch (IOException | UnsupportedOperationException e) {
            return abort("symbolic links cannot be created here: " + e);
        }
    }
}
