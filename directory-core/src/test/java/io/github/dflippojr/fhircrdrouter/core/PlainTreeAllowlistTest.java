package io.github.dflippojr.fhircrdrouter.core;

import com.fasterxml.jackson.annotation.JsonIdentityInfo;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.annotation.ObjectIdGenerators;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #231, owner decision after migration review 3: an entry may be written anew only if its parsed tree is plain, made
 * of mappings, sequences and scalars with no anchor, alias, tag or duplicate key. Since #239 that is only the saved
 * entry (or every entry of a list in flow style): a write to another entry keeps such an entry's text. One test per
 * construct: a save over its entry is refused by name with the file left as it was, and a write to another entry
 * goes ahead.
 */
class PlainTreeAllowlistTest {

    /** A newer version's rule, shared by identity: its writer emits the second use as a YAML alias. */
    @JsonIdentityInfo(generator = ObjectIdGenerators.IntSequenceGenerator.class, property = "@id")
    public static final class Rule {
        public int count;

        public Rule() {
        }

        Rule(int count) {
            this.count = count;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonPropertyOrder({"payerId", "environment", "baseUrl", "authType", "futureRules"})
    public static final class NewerConnection {
        public String payerId;
        public String environment;
        public String baseUrl;
        public String authType;
        public List<Rule> futureRules;
    }

    private static final ObjectMapper NEWER = new ObjectMapper(new YAMLFactory());

    private static final String OK_ENTRY = InvalidEntryIsolationTest.OK_ENTRY;

    private static ConnectionRecord.Builder recordFor(String payerId) {
        return ConnectionRecord.builder().payerId(payerId).environment(Environment.PRODUCTION)
                .baseUrl("https://" + payerId.toLowerCase() + ".example/r4").authType(AuthType.NONE);
    }

    private static ConnectionRecord other() {
        return ConnectionRecord.builder().payerId("PAYER-NEW").environment(Environment.SANDBOX)
                .baseUrl("https://new.example/r4").authType(AuthType.NONE).build();
    }

    /** Runs the write, which must refuse with a message holding every part, and leave the bytes unchanged. */
    private static void assertRefuses(Path file, Consumer<FileBasedConnectionStore> write, String... parts)
            throws Exception {
        byte[] bytes = Files.readAllBytes(file);
        FileBasedConnectionStore store = new FileBasedConnectionStore(file);
        RouterException e = assertThrows(RouterException.class, () -> write.accept(store));
        for (String part : parts) {
            assertTrue(e.getMessage().contains(part), e.getMessage());
        }
        assertArrayEquals(bytes, Files.readAllBytes(file));
    }

    /** A save of a new key and a delete of PAYER-OK, the file's last entry, keep the text of every other entry. */
    private static void assertWritesToOthersKeep(Path file) throws Exception {
        String text = Files.readString(file);
        assertTrue(text.endsWith(OK_ENTRY), text);

        new FileBasedConnectionStore(file).save(other());
        String saved = Files.readString(file);
        assertTrue(saved.startsWith(text + "- payerId: \"PAYER-NEW\"\n"), saved);

        FileBasedConnectionStore store = new FileBasedConnectionStore(file);
        store.delete("PAYER-NEW", Environment.SANDBOX);
        store.delete("PAYER-OK", Environment.PRODUCTION);
        assertEquals(text.substring(0, text.length() - OK_ENTRY.length()), Files.readString(file));
    }

    /**
     * A newer writer's shared object ({@code @JsonIdentityInfo}) is an anchor and an alias. The generator would drop
     * the anchor and write the alias as the string "1", and the newer reader could no longer resolve it. A save over
     * the entry refuses; an unrelated save and delete keep it, and the newer reader still reads one shared rule.
     */
    @Test
    void anIdentitySharedObjectSurvivesAnUnrelatedSaveAndDelete(@TempDir Path dir) throws Exception {
        NewerConnection newer = new NewerConnection();
        newer.payerId = "PAYER-NEWER";
        newer.environment = "PRODUCTION";
        newer.baseUrl = "https://newer.example/r4";
        newer.authType = "NONE";
        Rule shared = new Rule(2);
        newer.futureRules = List.of(shared, shared);
        String written = NEWER.writeValueAsString(List.of(newer));
        assertTrue(written.contains("- &1 count: 2\n  - *1\n"), written);
        Path file = dir.resolve("connections.yaml");
        Files.writeString(file, written + OK_ENTRY);
        assertEquals(List.of("PAYER-OK"),
                new FileBasedConnectionStore(file).findAll().stream().map(ConnectionRecord::payerId).toList());

        String entry = "entry 0 (payerId=PAYER-NEWER environment=PRODUCTION), field futureRules";
        assertRefuses(file, store -> store.save(recordFor("PAYER-NEWER").build()),
                entry + "[0]", entry + "[1] (a YAML alias)");
        assertWritesToOthersKeep(file);

        NewerConnection read = NEWER.readValue(Files.readAllBytes(file), NewerConnection[].class)[0];
        assertSame(read.futureRules.get(0), read.futureRules.get(1));
        assertEquals(2, read.futureRules.get(0).count);
    }

    /**
     * A scalar anchor in one entry and its alias in another: deleting or saving over the anchor's entry would leave
     * the alias unresolved, so both refuse and name both entries. An unrelated write keeps both; so does deleting the
     * alias's entry keep the anchor's.
     */
    @Test
    void aScalarAliasAcrossEntriesKeepsItsAnchor(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("connections.yaml");
        Files.writeString(file, """
                - payerId: "PAYER-A"
                  environment: "PRODUCTION"
                  baseUrl: "https://a.example/r4"
                  authType: "NONE"
                  futureShared: &shared "x"
                - payerId: "PAYER-B"
                  environment: "PRODUCTION"
                  baseUrl: "https://b.example/r4"
                  authType: "NONE"
                  futureShared: *shared
                """ + OK_ENTRY);
        String used = "entry 0 (payerId=PAYER-A environment=PRODUCTION), the entry itself (its YAML anchor is used by"
                + " entry 1 (payerId=PAYER-B environment=PRODUCTION))";

        assertRefuses(file, store -> store.delete("PAYER-A", Environment.PRODUCTION), used);
        assertRefuses(file, store -> store.save(recordFor("PAYER-A").build()), used,
                "entry 0 (payerId=PAYER-A environment=PRODUCTION), field futureShared (a YAML anchor)");
        assertRefuses(file, store -> store.save(recordFor("PAYER-B").build()),
                "entry 1 (payerId=PAYER-B environment=PRODUCTION), field futureShared (a YAML alias)");
        assertWritesToOthersKeep(file);
        FileBasedConnectionStore store = new FileBasedConnectionStore(file);
        assertEquals(2, store.invalidEntries().size());
        String text = Files.readString(file);
        store.delete("PAYER-B", Environment.PRODUCTION);
        assertEquals(text.substring(0, text.indexOf("- payerId: \"PAYER-B\"")), Files.readString(file));
        store.delete("PAYER-A", Environment.PRODUCTION);
        assertEquals("[]\n", Files.readString(file));
    }

    /** An anchor on a known field of a readable entry survives an unrelated save; a save that sets the field drops it. */
    @Test
    void anAnchorOnAKnownFieldStaysUntilTheSaveSetsTheField(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("connections.yaml");
        Files.writeString(file, """
                - payerId: "PAYER-A"
                  environment: "PRODUCTION"
                  baseUrl: &url "https://a.example/r4"
                  authType: "NONE"
                """ + OK_ENTRY);

        assertWritesToOthersKeep(file);

        new FileBasedConnectionStore(file).save(recordFor("PAYER-A").baseUrl("https://a2.example/r4").build());
        assertEquals("https://a2.example/r4", new FileBasedConnectionStore(file).findAll().get(0).baseUrl());
    }

    /** YAML's own tags, which agree with their values, are explicit tags too: the generator cannot keep them. */
    @Test
    void anExplicitStandardTagIsKeptOrRefused(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("connections.yaml");
        Files.writeString(file, """
                - payerId: "PAYER-T"
                  environment: "PRODUCTION"
                  baseUrl: "https://t.example/r4"
                  authType: "NONE"
                  futureText: !!str x
                  futureInt: !!int 7
                  futureMap: !!map {a: 1}
                  futureSeq: !!seq [1]
                """ + OK_ENTRY);
        String entry = "entry 0 (payerId=PAYER-T environment=PRODUCTION), field ";

        assertRefuses(file, store -> store.save(recordFor("PAYER-T").build()),
                entry + "futureText (a YAML tag)", entry + "futureInt (a YAML tag)",
                entry + "futureMap (a YAML tag)", entry + "futureSeq (a YAML tag)");
        assertWritesToOthersKeep(file);
    }

    /**
     * A tag or anchor on a mapping key, the first key included, is outside the plain tree too. Jackson's parser
     * does not report a tag on a key at all, which is why the allowlist reads the YAML events themselves.
     */
    @Test
    void aTagOrAnchorOnAKeyIsKeptOrRefused(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("connections.yaml");
        Files.writeString(file, """
                - &k payerId: "PAYER-K"
                  environment: "PRODUCTION"
                  baseUrl: "https://k.example/r4"
                  authType: "NONE"
                  &f futureKey: 1
                - !!str payerId: "PAYER-T"
                  environment: "PRODUCTION"
                  baseUrl: "https://t.example/r4"
                  authType: "NONE"
                  !!str futureKey: 1
                """ + OK_ENTRY);

        assertRefuses(file, store -> store.save(recordFor("PAYER-K").build()),
                "entry 0 (payerId=PAYER-K environment=PRODUCTION), field futureKey (a YAML anchor on its key)");
        assertRefuses(file, store -> store.save(recordFor("PAYER-T").build()),
                "entry 1 (payerId=PAYER-T environment=PRODUCTION), field futureKey (a YAML tag on its key)");
        assertWritesToOthersKeep(file);
    }

    /** A second YAML document is never read, and a rewrite would drop it: writes refuse; reads go on. */
    @Test
    void aSecondDocumentRefusesAWrite(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("connections.yaml");
        Files.writeString(file, OK_ENTRY + "---\n- payerId: \"PAYER-2\"\n");

        assertRefuses(file, store -> store.save(other()), "the document itself (a second YAML document)");
        assertEquals(List.of("PAYER-OK"),
                new FileBasedConnectionStore(file).findAll().stream().map(ConnectionRecord::payerId).toList());
    }

    /**
     * A first document that holds no list (null, ~ or an empty document) reads as no records, but a save would
     * replace the whole file, so the later document it never read still refuses the write; the bytes stay as
     * they were. A single such document stays writable (FileBasedConnectionStoreTest#emptyDocumentReadsAsNoRecords).
     */
    @ParameterizedTest
    @ValueSource(strings = {"null\n", "~\n", "---\n"})
    void aSecondDocumentAfterAnEmptyFirstOneRefusesAWrite(String first, @TempDir Path dir) throws Exception {
        Path file = dir.resolve("connections.yaml");
        Files.writeString(file, first + "---\n" + OK_ENTRY);
        assertEquals(List.of(), new FileBasedConnectionStore(file).findAll());

        assertRefuses(file, store -> store.save(other()), "the document itself (a second YAML document)");
    }

    /** A tag or anchor on the list itself belongs to no entry: writes refuse at document level; reads go on. */
    @Test
    void aTagOnTheListItselfRefusesAWrite(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("connections.yaml");
        Files.writeString(file, "--- !!seq\n" + OK_ENTRY);

        assertRefuses(file, store -> store.delete("PAYER-OK", Environment.PRODUCTION),
                "the document itself (a YAML tag)");
        assertEquals(1, new FileBasedConnectionStore(file).findAll().size());
    }
}
