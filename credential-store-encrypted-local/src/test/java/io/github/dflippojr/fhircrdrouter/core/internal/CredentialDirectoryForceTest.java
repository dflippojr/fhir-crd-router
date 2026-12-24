package io.github.dflippojr.fhircrdrouter.core.internal;

import io.github.dflippojr.fhircrdrouter.credential.local.EncryptedLocalCredentialProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * #268 for the credential store. It is in the package of {@link AtomicFiles} to reach the recording seam,
 * which is not part of any public class.
 */
class CredentialDirectoryForceTest {

    private final AtomicFiles.DirectoryForcer original = AtomicFiles.directoryForcer;

    @AfterEach
    void restore() {
        AtomicFiles.directoryForcer = original;
    }

    @Test
    void firstPutForcesTheKeyFirst(@TempDir Path dir) {
        List<String> forced = recordForces(dir);

        new EncryptedLocalCredentialProvider(dir).put("ref", "secret");

        assertEquals(List.of(dir.toAbsolutePath() + " key=true secrets=false",
                dir.toAbsolutePath() + " key=true secrets=true"), forced);
    }

    @Test
    void aLaterPutForcesTheDirectoryOnce(@TempDir Path dir) {
        var provider = new EncryptedLocalCredentialProvider(dir);
        provider.put("ref", "secret");
        List<String> forced = recordForces(dir);

        provider.put("other", "secret-2");

        assertEquals(List.of(dir.toAbsolutePath() + " key=true secrets=true"), forced);
    }

    @Test
    void putSurvivesAFailedForce(@TempDir Path dir) {
        AtomicFiles.directoryForcer = parent -> {
            throw new AccessDeniedException(parent.toString());
        };

        new EncryptedLocalCredentialProvider(dir).put("ref", "secret");

        assertEquals(Optional.of("secret"), new EncryptedLocalCredentialProvider(dir).resolve("ref"));
    }

    /** Records each forced directory, and which files were in place at that moment. */
    private static List<String> recordForces(Path dir) {
        List<String> forced = new ArrayList<>();
        AtomicFiles.directoryForcer = parent -> forced.add(parent + " key=" + Files.exists(dir.resolve("key.bin"))
                + " secrets=" + Files.exists(dir.resolve("secrets.properties")));
        return forced;
    }
}
