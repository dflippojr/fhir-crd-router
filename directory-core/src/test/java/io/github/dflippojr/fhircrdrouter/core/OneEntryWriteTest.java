package io.github.dflippojr.fhircrdrouter.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #239: a save or a delete changes only the text of the entry it is about. Each file here is put together from
 * known pieces of text, so what must stay is known without asking the store where an entry begins or ends.
 */
class OneEntryWriteTest {

    private static final String HEAD = "# Payer connections, kept by hand\n---\n";

    /** Comments, every scalar style, blank lines inside a block scalar, characters outside the basic plane. */
    private static final String A = """
            # Payer A \uD83C\uDFE5 caf\u00e9
            - payerId: 'PAYER-A'   # single quotes
              environment: PRODUCTION
              # a comment between fields

              baseUrl: "https://a.example/r4"
              authType: NONE
              contactInfo: |
                first line

                third line
              displayName: >-
                folded
                name \uD83D\uDE00
            """;

    private static final String BETWEEN_A_AND_B = "\n# Payer B, next\n";

    private static final String B = """
            - payerId: "PAYER-B"  # to be written
              environment: "PRODUCTION"
              baseUrl: "https://b.example/r4"
              authType: "NONE"
            """;

    private static final String BETWEEN_B_AND_C = "\n\n# Payer C\n";

    /** What a rewrite from a tree could not keep: a tag, a leading zero, a type id, a duplicate key, an anchor. */
    private static final String C = """
            - {payerId: PAYER-C, environment: !!float 2, baseUrl: "https://c.example/r4", authType: NONE}
            - payerId: 007
              environment: 02
              baseUrl: "https://seven.example/r4"
              authType: "NONE"
            - payerId: "PAYER-N"
              environment: "PRODUCTION"
              futurePolicy: !<limit> {count: 010}
              futureRules: [&r 1, *r]
              status: "INACTIVE"
              status: "ACTIVE"
            """;

    private static final String TAIL = "  # trailing note\n\n# end of file\n";

    private static final String FILE = HEAD + A + BETWEEN_A_AND_B + B + BETWEEN_B_AND_C + C + TAIL;

    private static ConnectionRecord record(String payerId, String baseUrl) {
        return ConnectionRecord.builder().payerId(payerId).environment(Environment.PRODUCTION).baseUrl(baseUrl)
                .authType(AuthType.NONE).createdAt(Instant.EPOCH).updatedAt(Instant.EPOCH).build();
    }

    private static String lines(String text, String lineEnd) {
        return text.replace("\n", lineEnd);
    }

    private static Path write(Path dir, String text) throws Exception {
        Path file = dir.resolve("connections.yaml");
        Files.writeString(file, text);
        return file;
    }

    /** The text between {@code before} and {@code after}, which must still stand around it unchanged. */
    private static String between(String before, String after, String text) {
        assertTrue(text.startsWith(before), text);
        assertTrue(text.endsWith(after), text);
        return text.substring(before.length(), text.length() - after.length());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r\n"})
    void aSaveOverAnEntryKeepsTheRestOfTheFile(String lineEnd, @TempDir Path dir) throws Exception {
        Path file = write(dir, lines(FILE, lineEnd));

        new FileBasedConnectionStore(file).save(record("PAYER-B", "https://b2.example/r4"));

        String entry = between(lines(HEAD + A + BETWEEN_A_AND_B, lineEnd), lines(BETWEEN_B_AND_C + C + TAIL, lineEnd),
                Files.readString(file));
        assertTrue(entry.startsWith("- payerId: \"PAYER-B\"" + lineEnd), entry);
        assertTrue(entry.endsWith("updatedAt: \"1970-01-01T00:00:00Z\"" + lineEnd), entry);
        assertEquals("https://b2.example/r4", new PayerRouter(new FileBasedConnectionStore(file))
                .resolve("PAYER-B", Environment.PRODUCTION).baseUrl());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r\n"})
    void aDeleteKeepsTheRestOfTheFile(String lineEnd, @TempDir Path dir) throws Exception {
        Path file = write(dir, lines(FILE, lineEnd));

        new FileBasedConnectionStore(file).delete("PAYER-B", Environment.PRODUCTION);

        assertEquals(lines(HEAD + A + BETWEEN_A_AND_B + BETWEEN_B_AND_C + C + TAIL, lineEnd), Files.readString(file));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r\n"})
    void aSaveOfANewKeyAppendsToTheFile(String lineEnd, @TempDir Path dir) throws Exception {
        Path file = write(dir, lines(FILE, lineEnd));

        new FileBasedConnectionStore(file).save(record("PAYER-NEW", "https://new.example/r4"));

        String entry = between(lines(FILE, lineEnd), "", Files.readString(file));
        assertTrue(entry.startsWith("- payerId: \"PAYER-NEW\"" + lineEnd), entry);
        assertFalse(entry.replace(lineEnd, "").contains("\n"), entry);
        assertEquals(List.of("PAYER-A", "PAYER-B", "007", "PAYER-NEW"), new FileBasedConnectionStore(file).findAll()
                .stream().map(ConnectionRecord::payerId).toList());
    }

    @Test
    void theLastEntryWithNoLineEndIsKept(@TempDir Path dir) throws Exception {
        String text = (A + B).stripTrailing();
        Path file = write(dir, text);
        FileBasedConnectionStore store = new FileBasedConnectionStore(file);

        store.save(record("PAYER-NEW", "https://new.example/r4"));
        assertTrue(Files.readString(file).startsWith(text + "\n- payerId: \"PAYER-NEW\"\n"), Files.readString(file));

        store.delete("PAYER-NEW", Environment.PRODUCTION);
        assertEquals(text + "\n", Files.readString(file));
    }
}
