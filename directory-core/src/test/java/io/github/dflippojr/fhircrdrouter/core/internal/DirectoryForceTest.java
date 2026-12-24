package io.github.dflippojr.fhircrdrouter.core.internal;

import io.github.dflippojr.fhircrdrouter.core.AuthType;
import io.github.dflippojr.fhircrdrouter.core.ConnectionRecord;
import io.github.dflippojr.fhircrdrouter.core.Environment;
import io.github.dflippojr.fhircrdrouter.core.FileBasedConnectionStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** #268: the directory is forced to disk after a rename, so that a power failure does not lose the new name. */
class DirectoryForceTest {

    private final AtomicFiles.DirectoryForcer original = AtomicFiles.directoryForcer;

    @AfterEach
    void restore() {
        AtomicFiles.directoryForcer = original;
    }

    @Test
    void saveForcesOnceAfterTheRename(@TempDir Path dir) {
        Path file = dir.resolve("connections.yaml");
        var store = new FileBasedConnectionStore(file);
        List<String> forced = new ArrayList<>();
        AtomicFiles.directoryForcer = parent -> forced.add(parent + " " + Files.readString(file).contains("PAYER-2"));

        store.save(record("PAYER-2"));

        assertEquals(List.of(dir.toAbsolutePath() + " true"), forced);
    }

    @Test
    void saveSurvivesAFailedForce(@TempDir Path dir) {
        var store = new FileBasedConnectionStore(dir.resolve("connections.yaml"));
        for (Exception refusal : List.of(new AccessDeniedException(dir.toString()), new UnsupportedOperationException())) {
            AtomicFiles.directoryForcer = parent -> {
                if (refusal instanceof IOException e) {
                    throw e;
                }
                throw (RuntimeException) refusal;
            };
            String payerId = "PAYER-" + refusal.getClass().getSimpleName();

            store.save(record(payerId));

            assertTrue(new FileBasedConnectionStore(dir.resolve("connections.yaml"))
                    .findByPayerIdAndEnvironment(payerId, Environment.SANDBOX).isPresent(), payerId);
        }
    }

    @Test
    void aRefusedRenameForcesNothing(@TempDir Path dir) {
        List<Path> forced = new ArrayList<>();
        AtomicFiles.directoryForcer = forced::add;

        assertThrows(IOException.class, () -> AtomicFiles.replace(dir.resolve("a.tmp"), dir.resolve("a"), (tmp, target) -> {
            throw new IOException("synthetic");
        }));

        assertEquals(List.of(), forced);
    }

    /** The real force: on Linux and macOS a directory can be opened and forced; a missing one is ignored. */
    @Test
    void theRealForceDoesNotFailTheCaller(@TempDir Path dir) {
        assertDoesNotThrow(() -> AtomicFiles.forceParent(dir.resolve("file")));
        assertDoesNotThrow(() -> AtomicFiles.forceParent(dir.resolve("missing").resolve("file")));
    }

    private static ConnectionRecord record(String payerId) {
        return ConnectionRecord.builder().payerId(payerId).environment(Environment.SANDBOX)
                .baseUrl("https://payer.example.org").authType(AuthType.NONE).build();
    }
}
