package io.github.dflippojr.fhircrdrouter.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #239: a save or a delete changes only the text of the entry it is about. Each file here is put together from
 * known pieces of text, so what must stay is known without asking the store where an entry begins or ends.
 */
class OneEntryTest {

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
    void saveOverKeepsTheRest(String lineEnd, @TempDir Path dir) throws Exception {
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
    void deleteKeepsTheRest(String lineEnd, @TempDir Path dir) throws Exception {
        Path file = write(dir, lines(FILE, lineEnd));

        new FileBasedConnectionStore(file).delete("PAYER-B", Environment.PRODUCTION);

        assertEquals(lines(HEAD + A + BETWEEN_A_AND_B + BETWEEN_B_AND_C + C + TAIL, lineEnd), Files.readString(file));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r\n"})
    void newKeyIsAppended(String lineEnd, @TempDir Path dir) throws Exception {
        Path file = write(dir, lines(FILE, lineEnd));

        new FileBasedConnectionStore(file).save(record("PAYER-NEW", "https://new.example/r4"));

        String entry = between(lines(FILE, lineEnd), "", Files.readString(file));
        assertTrue(entry.startsWith("- payerId: \"PAYER-NEW\"" + lineEnd), entry);
        assertFalse(entry.replace(lineEnd, "").contains("\n"), entry);
        assertEquals(List.of("PAYER-A", "PAYER-B", "007", "PAYER-NEW"), new FileBasedConnectionStore(file).findAll()
                .stream().map(ConnectionRecord::payerId).toList());
    }

    @Test
    void noLineEndAtTheEnd(@TempDir Path dir) throws Exception {
        String text = (A + B).stripTrailing();
        Path file = write(dir, text);
        FileBasedConnectionStore store = new FileBasedConnectionStore(file);

        store.save(record("PAYER-NEW", "https://new.example/r4"));
        assertTrue(Files.readString(file).startsWith(text + "\n- payerId: \"PAYER-NEW\"\n"), Files.readString(file));

        store.delete("PAYER-NEW", Environment.PRODUCTION);
        assertEquals(text + "\n", Files.readString(file));
    }

    private static final String OK_ENTRY = InvalidEntryIsolationTest.OK_ENTRY;

    /** The write must refuse, naming {@code part}, and leave the file as it was with no temporary file next to it. */
    private static void assertRefuses(Path file, Consumer<FileBasedConnectionStore> write, String part) throws Exception {
        String text = Files.readString(file);
        FileBasedConnectionStore store = new FileBasedConnectionStore(file);
        RouterException e = assertThrows(RouterException.class, () -> write.accept(store));
        assertTrue(e.getMessage().contains(part), e.getMessage());
        assertUnchanged(file, text);
    }

    private static void assertUnchanged(Path file, String text) throws Exception {
        assertEquals(text, Files.readString(file));
        try (Stream<Path> files = Files.list(file.getParent())) {
            assertEquals(List.of(file), files.toList());
        }
    }

    /**
     * An alias stands for the last anchor of its name before it. Only the entry with that anchor is held in place: with
     * it gone, the alias would silently take the earlier entry's value, and no parser would report it.
     */
    @Test
    void onlyTheUsedAnchorIsHeld(@TempDir Path dir) throws Exception {
        String one = entryWith("PAYER-1", "futureRule: &x 1");
        String two = entryWith("PAYER-2", "futureRule: &x 2");
        String three = entryWith("PAYER-3", "futureRule: *x");
        Path file = write(dir, one + two + three);

        assertRefuses(file, store -> store.delete("PAYER-2", Environment.PRODUCTION),
                "entry 1 (payerId=PAYER-2 environment=PRODUCTION), the entry itself (its YAML anchor is used by entry 2"
                        + " (payerId=PAYER-3 environment=PRODUCTION))");
        FileBasedConnectionStore store = new FileBasedConnectionStore(file);
        store.delete("PAYER-1", Environment.PRODUCTION);
        assertEquals(two + three, Files.readString(file));
        store.delete("PAYER-3", Environment.PRODUCTION);
        assertEquals(two, Files.readString(file));
    }

    private static String entryWith(String payerId, String field) {
        return OK_ENTRY.replace("PAYER-OK", payerId) + "  " + field + "\n";
    }

    /** With no line end after it, a block scalar ends without one; a new entry's line would add it to the value. */
    @ParameterizedTest
    @ValueSource(strings = {"|", ">", "|+"})
    void appendToOpenScalar(String style, @TempDir Path dir) throws Exception {
        Path file = write(dir, OK_ENTRY + "  contactInfo: " + style + "\n    SENTINEL");

        assertRefuses(file, store -> store.save(record("PAYER-NEW", "https://new.example/r4")),
                "entry 0 (payerId=PAYER-OK environment=PRODUCTION) would not read back as it was");
    }

    /** A second document is refused before the text is looked at, even one that is no YAML. */
    @Test
    void brokenSecondDocument(@TempDir Path dir) throws Exception {
        Path file = write(dir, OK_ENTRY + "---\n- [\n");

        assertRefuses(file, store -> store.save(record("PAYER-NEW", "https://new.example/r4")),
                "the document itself (a second YAML document)");
    }

    /** What follows a deleted entry must not become part of the block scalar before it. */
    @ParameterizedTest
    @ValueSource(strings = {"|+\n    kept\n@\n# next\n", "|\n    clipped\n@    # as deep as the scalar\n"})
    void deleteBesideScalar(String text, @TempDir Path dir) throws Exception {
        String scalar = OK_ENTRY + "  contactInfo: " + text;
        Path file = write(dir, scalar.replace("@", entryWith("PAYER-B", "tenant: t")));

        assertRefuses(file, store -> store.delete("PAYER-B", Environment.PRODUCTION),
                "entry 0 (payerId=PAYER-OK environment=PRODUCTION) would not read back as it was");
    }

    @Test
    void emptiedListStaysAList(@TempDir Path dir) throws Exception {
        Path file = write(dir, "# head\n---\n" + OK_ENTRY + "\n# tail\n");
        FileBasedConnectionStore store = new FileBasedConnectionStore(file);

        store.delete("PAYER-OK", Environment.PRODUCTION);
        assertEquals("# head\n---\n[]\n\n# tail\n", Files.readString(file));
        assertEquals(List.of(), new FileBasedConnectionStore(file).findAll());

        store.save(record("PAYER-NEW", "https://new.example/r4"));
        between("# head\n---\n\n# tail\n- payerId: \"PAYER-NEW\"\n", "\n", Files.readString(file));
    }

    /** The list's own indentation holds for a new entry and a saved one, and a byte order mark stays first. */
    @ParameterizedTest
    @ValueSource(strings = {"", "\uFEFF"})
    void indentationIsKept(String mark, @TempDir Path dir) throws Exception {
        String first = OK_ENTRY.replace("\n", "\n  ").stripTrailing() + "\n";
        Path file = write(dir, mark + "  " + first + "  " + first.replace("PAYER-OK", "PAYER-B"));
        FileBasedConnectionStore store = new FileBasedConnectionStore(file);

        store.save(record("PAYER-NEW", "https://new.example/r4"));
        store.save(record("PAYER-OK", "https://ok2.example/r4"));
        String text = Files.readString(file);
        assertTrue(text.startsWith(mark + "  - payerId: \"PAYER-OK\"\n    environment: \"PRODUCTION\"\n"), text);
        assertTrue(text.contains("\n  - payerId: \"PAYER-NEW\"\n    displayName: null\n"), text);
        store.delete("PAYER-OK", Environment.PRODUCTION);
        assertTrue(Files.readString(file).startsWith(mark + "  - payerId: \"PAYER-B\"\n"), Files.readString(file));
        assertEquals(List.of("PAYER-B", "PAYER-NEW"), new FileBasedConnectionStore(file).findAll().stream()
                .map(ConnectionRecord::payerId).toList());
    }

    /** A document with no entry keeps its comments and markers; only the empty value itself is taken out. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "'# none yet@'                   | '# none yet@'            | ''",
            "'# none yet'                    | '# none yet@'            | ''",
            "'# a@---@# b@'                  | '# a@---@# b@'           | ''",
            "'--- # a@'                      | '--- # a@'               | ''",
            "'---@...@# b@'                  | '---@'                   | '...@# b@'",
            "'# a@[]@# b@'                   | '# a@# b@'               | ''",
            "'--- [] @'                      | '---@'                   | ''",
            "'--- [] # a@'                   | '---  # a@'              | ''",
            "'# a@[]'                        | '# a@'                   | ''",
            "'[ # inside@]@...@'             | ''                       | '...@'",
            "'null@'                         | ''                       | ''",
            "'# a@~ # b@'                    | '# a@ # b@'              | ''",
            "'@# a@[]@'                      | '@# a@'                  | ''",
            "'\uFEFF[]@'                     | '\uFEFF'                 | ''",
    })
    void emptyFileKeepsComments(String text, String before, String after, @TempDir Path dir)
            throws Exception {
        Path file = write(dir, lines(text, "\n").replace('@', '\n'));

        new FileBasedConnectionStore(file).save(record("PAYER-NEW", "https://new.example/r4"));

        String entry = between(before.replace('@', '\n'), after.replace('@', '\n'), Files.readString(file));
        assertTrue(entry.startsWith("- payerId: \"PAYER-NEW\"\n"), entry);
        assertEquals(1, new FileBasedConnectionStore(file).findAll().size());
    }

    private static final String FLOW = """
            # head
            --- [{payerId: PAYER-A, environment: 2, baseUrl: "https://a.example/r4", authType: NONE, future: 1.10},
             {payerId: PAYER-B, environment: 02, baseUrl: "https://b.example/r4", authType: NONE}] # note
            # tail
            """;

    /** A list in flow style becomes one in block style; what stands around the list stays. */
    @Test
    void flowListBecomesBlock(@TempDir Path dir) throws Exception {
        Path file = write(dir, FLOW);
        FileBasedConnectionStore store = new FileBasedConnectionStore(file);

        store.save(record("PAYER-NEW", "https://new.example/r4"));

        String text = Files.readString(file);
        assertTrue(text.startsWith("# head\n---  # note\n# tail\n- payerId: \"PAYER-A\"\n"), text);
        assertTrue(text.contains("future: 1.10\n"), text);
        FileBasedConnectionStore reread = new FileBasedConnectionStore(file);
        assertEquals(List.of("PAYER-B", "PAYER-NEW"), reread.findAll().stream().map(ConnectionRecord::payerId).toList());
        assertEquals(Environment.PRODUCTION, reread.findAll().get(0).environment());
        assertEquals("PAYER-A", reread.invalidEntries().get(0).payerId());
    }

    @Test
    void flowListSaveAndDelete(@TempDir Path dir) throws Exception {
        Path file = write(dir, FLOW.replace(", future: 1.10", ""));
        new FileBasedConnectionStore(file).save(record("PAYER-B", "https://b2.example/r4"));
        assertEquals(List.of("https://a.example/r4", "https://b2.example/r4"), new FileBasedConnectionStore(file).findAll()
                .stream().map(ConnectionRecord::baseUrl).toList());

        write(dir, "[{payerId: PAYER-A, environment: 2, baseUrl: x, authType: NONE}]\n");
        new FileBasedConnectionStore(file).delete("PAYER-A", Environment.PRODUCTION);
        assertEquals("[]\n", Files.readString(file));
    }

    /** The owner's allowlist (#231) still holds where an entry is written anew, and in a flow list that is every one. */
    @ParameterizedTest
    @ValueSource(strings = {"!!float 1", "&a 1", "010"})
    void flowListNeedsPlain(String value, @TempDir Path dir) throws Exception {
        Path file = write(dir, FLOW.replace("future: 1.10", "future: " + value));

        assertRefuses(file, store -> store.save(record("PAYER-NEW", "https://new.example/r4")),
                "entry 0 (payerId=PAYER-A environment=PRODUCTION), field future");
        assertRefuses(file, store -> store.delete("PAYER-B", Environment.PRODUCTION),
                "entry 0 (payerId=PAYER-A environment=PRODUCTION), field future");
    }

    /** A refusal names every value it is about, and an entry whose environment this version cannot read. */
    @Test
    void refusalNamesTheEntry(@TempDir Path dir) throws Exception {
        Path file = write(dir, FLOW.replace("environment: 2,", "environment: !!float 2,"));

        assertRefuses(file, store -> store.save(record("PAYER-NEW", "https://new.example/r4")),
                "entry 0 (payerId=PAYER-A environment=(unreadable)), field environment (a YAML tag)");
    }

    /** Written anew, an octal in a known field becomes the value it binds to, in every such field of the entry. */
    @Test
    void flowListOctalsBindAsBefore(@TempDir Path dir) throws Exception {
        Path file = write(dir, "[{payerId: 007, environment: 02, baseUrl: x, authType: NONE, lastVerifiedAt: 010}]\n");

        new FileBasedConnectionStore(file).save(record("PAYER-NEW", "https://new.example/r4"));

        ConnectionRecord kept = new FileBasedConnectionStore(file).findAll().get(0);
        assertEquals("007 PRODUCTION " + Instant.ofEpochSecond(8),
                kept.payerId() + " " + kept.environment() + " " + kept.lastVerifiedAt());
    }

    /** YAML 1.1 ends a line at any of these, so an entry can start after any of them. */
    @ParameterizedTest
    @ValueSource(strings = {"\r", "\u0085", "\u2028", "\u2029"})
    void everyLineBreakEndsAnEntry(String lineBreak, @TempDir Path dir) throws Exception {
        String head = "# head" + lineBreak;
        String first = lines(OK_ENTRY, lineBreak);
        String second = lines(B, lineBreak);
        Path file = write(dir, head + first + second);

        new FileBasedConnectionStore(file).save(record("PAYER-NEW", "https://new.example/r4"));
        assertTrue(Files.readString(file).startsWith(head + first + second + "- payerId: \"PAYER-NEW\"\n"),
                Files.readString(file));

        write(dir, head + first + second);
        new FileBasedConnectionStore(file).delete("PAYER-OK", Environment.PRODUCTION);
        assertEquals(head + second, Files.readString(file));
    }

    /** A later entry with the saved key is dropped, and only its own lines go. */
    @Test
    void laterDuplicateIsDropped(@TempDir Path dir) throws Exception {
        Path file = write(dir, OK_ENTRY + "# between\n" + A + OK_ENTRY + "# tail\n");

        new FileBasedConnectionStore(file).save(record("PAYER-OK", "https://saved.example/r4"));

        String entry = between("", "# between\n" + A + "# tail\n", Files.readString(file));
        assertTrue(entry.contains("https://saved.example/r4"), entry);
        assertFalse(entry.contains("ok.example"), entry);
    }

    /** A YAML mapper like the store's own whose writer can be made to go wrong. */
    private abstract static class BrokenWriter extends ObjectMapper {
        BrokenWriter() {
            super(new YAMLFactory());
            registerModule(new JavaTimeModule());
            disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        }

        @Override
        public abstract void writeValue(OutputStream out, Object value) throws IOException;
    }

    @Test
    void failedWriteKeepsTheFile(@TempDir Path dir) throws Exception {
        Path file = write(dir, FILE);
        FileBasedConnectionStore store = new FileBasedConnectionStore(file, new BrokenWriter() {
            @Override
            public void writeValue(OutputStream out, Object value) throws IOException {
                out.write("---\n- payerId: [".getBytes(StandardCharsets.UTF_8));
                throw new IOException("synthetic disk full");
            }
        });

        UncheckedIOException e = assertThrows(UncheckedIOException.class,
                () -> store.save(record("PAYER-NEW", "https://new.example/r4")));

        assertEquals("synthetic disk full", e.getCause().getMessage());
        assertUnchanged(file, FILE);
    }

    /** The new text is parsed before it replaces the file: wrong or broken text for the entry never gets there. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "'- payerId: OTHER@'       | the saved entry would not read back as it was meant",
            "'- a: 1@- b: 2@'          | the new text would not read back as the same list",
            "'- a: 1@---@- b: 2@'      | the new text would not read back as the same list",
    })
    void wrongTextIsNotStored(String yaml, String reason, @TempDir Path dir) throws Exception {
        Path file = write(dir, FILE);
        FileBasedConnectionStore store = new FileBasedConnectionStore(file, writing(yaml.replace('@', '\n')));

        RouterException e = assertThrows(RouterException.class,
                () -> store.save(record("PAYER-NEW", "https://new.example/r4")));

        assertTrue(e.getMessage().contains(reason), e.getMessage());
        assertUnchanged(file, FILE);
    }

    @Test
    void brokenTextIsNotStored(@TempDir Path dir) throws Exception {
        Path file = write(dir, FILE);
        FileBasedConnectionStore store = new FileBasedConnectionStore(file, writing("- payerId: [\n"));

        RouterException e = assertThrows(RouterException.class,
                () -> store.save(record("PAYER-B", "https://new.example/r4")));

        assertTrue(e.getMessage().contains("the new text could not be read back"), e.getMessage());
        assertUnchanged(file, FILE);
    }

    /** The YAML parser reads at most 3 MB, so a save that takes the file over that would leave it unreadable. */
    @Test
    void saveOverTheSizeLimit(@TempDir Path dir) throws Exception {
        String comment = "# " + "x".repeat(97) + "\n";
        String text = OK_ENTRY + comment.repeat((3 * 1024 * 1024 - OK_ENTRY.length() - 100) / comment.length());
        Path file = write(dir, text);
        assertEquals(1, new FileBasedConnectionStore(file).findAll().size());

        assertRefuses(file, store -> store.save(record("PAYER-NEW", "https://new.example/r4")),
                "the new text could not be read back");
    }

    /** The YAML generator joins the first half of a surrogate pair to any character after it, so that is refused. */
    @Test
    void halfPairBeforeAnother(@TempDir Path dir) throws Exception {
        assertRefuses(write(dir, FILE), store -> store.save(record("PAYER-NEW", "https://new.example/\uD83Dx")),
                "the saved entry would not read back as it was meant");
    }

    /** The file is healthy here, so the message names the field and says to change the record. */
    @ParameterizedTest
    @ValueSource(strings = {"PAYER-NEW", "PAYER-B"})
    void unwritableRecordSaysSo(String payerId, @TempDir Path dir) throws Exception {
        String message = refusal(write(dir, FILE), store -> store.save(record(payerId, "https://new.example/\uD83Dx")));

        assertTrue(message.contains("in field baseUrl. Change the record"), message);
        assertFalse(message.contains("Edit the file"), message);
        assertFalse(message.contains("new.example"), message);
    }

    /** A field the save keeps from the stored entry is not the record's to change, so there the file needs the edit. */
    @Test
    void unwritableKeptFieldNamesTheEntry(@TempDir Path dir) throws Exception {
        Path file = write(dir, OK_ENTRY + entryWith("PAYER-2", "futureNote: \"\\uD83Dx\""));

        String message = refusal(file, store -> store.save(record("PAYER-2", "https://new.example/r4")));

        assertTrue(message.contains("entry 1 (payerId=PAYER-2 environment=PRODUCTION), field futureNote"), message);
        assertTrue(message.endsWith("Edit the file by hand first."), message);
        assertFalse(message.contains("Change the record"), message);
    }

    /** Too much text can come from the file or from the record, so the message names both. */
    @Test
    void sizeLimitNamesBothCauses(@TempDir Path dir) throws Exception {
        String tooLong = "https://new.example/" + "x y ".repeat(800_000);

        String message = refusal(write(dir, FILE), store -> store.save(record("PAYER-NEW", tooLong)));

        assertTrue(message.endsWith("limit of 3 MB. Make the file or the record smaller."), message);
    }

    private static String refusal(Path file, Consumer<FileBasedConnectionStore> write) throws Exception {
        String text = Files.readString(file);
        FileBasedConnectionStore store = new FileBasedConnectionStore(file);
        String message = assertThrows(RouterException.class, () -> write.accept(store)).getMessage();
        assertUnchanged(file, text);
        return message;
    }

    /** Any other half of a pair is written as an escape and reads back as it was. */
    @ParameterizedTest
    @ValueSource(strings = {"https://new.example/\uD83D", "https://new.example/\uDE00x"})
    void halfPairElsewhere(String baseUrl, @TempDir Path dir) throws Exception {
        Path file = write(dir, OK_ENTRY);

        new FileBasedConnectionStore(file).save(record("PAYER-NEW", baseUrl));

        assertEquals(baseUrl, new FileBasedConnectionStore(file).findAll().get(1).baseUrl());
    }

    private static ObjectMapper writing(String yaml) {
        return new BrokenWriter() {
            @Override
            public void writeValue(OutputStream out, Object value) throws IOException {
                out.write(yaml.getBytes(StandardCharsets.UTF_8));
            }
        };
    }
}
