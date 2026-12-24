package io.github.dflippojr.fhircrdrouter.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #239: many small generated files, one save or delete each. A file is put together from pieces (what stands before
 * the list, each entry, what stands between two entries, what stands after the list), so the text a write must leave
 * is known from the pieces, not from where the store thinks an entry ends. The generator also says which writes must
 * refuse; any other refusal, and any refusal that does not come, fails the test. The default seed is fixed.
 */
class OneEntryPropertyTest {

    /** A longer run can raise the number and vary the seed. */
    private static final int FILES = Integer.getInteger("one.entry.files", 300);

    /** What an entry's last line leaves open: text after a block scalar can change its value. */
    private enum End { CLOSED, CLIP, KEEP }

    private enum Expect { SAVED_NEW, SAVED_OVER, DELETED, NOT_PLAIN, ANCHOR_IN_USE, OPEN_AT_END, JOINS_SCALAR }

    private record Field(String text, boolean plain, End end) {
        static Field plain(String text) {
            return new Field(text, true, End.CLOSED);
        }

        static Field notPlain(String text) {
            return new Field(text, false, End.CLOSED);
        }
    }

    /** One entry: its text with no line end at its end, its payerId (null where it has no key), what a write may do. */
    private record Piece(String text, String payerId, boolean plain, End end, Integer usesAnchorOf) { }

    /** Known fields, at most one of each group in an entry; every scalar style, comments and characters of any size. */
    private static final List<List<Field>> KNOWN = List.of(
            List.of(Field.plain("displayName: 'it''s # no comment'  # a comment"),
                    Field.plain("displayName: plain \uD83D\uDE00 caf\u00e9"),
                    Field.plain("displayName: \"tab\\t \\\"quoted\\\" \\u00e9 \uD83C\uDFE5\""),
                    Field.plain("displayName: plain text\n    on two lines"),
                    Field.plain("displayName: ~")),
            List.of(new Field("contactInfo: |+  # keep\n    a\n\n    b", true, End.KEEP),
                    new Field("contactInfo: |\n    one \uD83D\uDE00\n\n      two # text", true, End.CLIP),
                    new Field("contactInfo: >  # folded\n    one\n    two", true, End.CLIP),
                    new Field("contactInfo: |+\n    kept", true, End.KEEP),
                    new Field("contactInfo: >-\n    stripped", true, End.CLOSED),
                    Field.plain("contactInfo: \"two\n    lines \u2028 or three\"")),
            List.of(Field.plain("igVersion: 2.10"), Field.plain("igVersion: 007"), Field.plain("igVersion: !!str 3")),
            List.of(Field.plain("scopes: [a, 'b, c']"), Field.plain("scopes:\n  - a\n  # between\n\n  - \"b\""),
                    Field.plain("scopes:\n    - a\n    - b # last")));

    /** Fields this version does not know, so a save over the entry keeps them or refuses. */
    private static final List<Field> UNKNOWN = List.of(
            Field.plain("future: {a: [1, {b: c}]}"), Field.plain("future:"),
            new Field("future: |+\n    kept \u00fc", true, End.KEEP),
            Field.notPlain("future: !!float 2"), Field.notPlain("future: !<limit> {count: 010}"),
            Field.notPlain("future: 007"), Field.notPlain("future: 1\n  future: 2"),
            Field.notPlain("future: [&own 1, *own]"), Field.notPlain("!!str future: 1"));

    private static final List<String> HEADS = List.of("", "---\n", "# caf\u00e9 \uD83C\uDFE5\n\n---\n",
            "%YAML 1.1\n---\n", "\uFEFF", "\uFEFF# head\n", "--- # list\n");
    private static final List<String> BETWEEN = List.of("", "", "\n", "\n\n", "# next \uD83D\uDE00\n",
            "\n# next\n", "  # indented\n\n", "  \n# - payerId: \"PAYER-0\"\n");
    private static final List<String> END_OF_DOCUMENT = List.of("", "", "...\n", "...\n# after\n");

    /** The store's own settings; shared, since a new mapper for each store takes most of the time. */
    private static final ObjectMapper MAPPER = new ObjectMapper(new YAMLFactory()).registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private final Random random = new Random(Long.getLong("one.entry.seed", 239L));
    private final Map<Expect, Integer> seen = new EnumMap<>(Expect.class);

    private <T> T pick(List<T> from) {
        return from.get(random.nextInt(from.size()));
    }

    private boolean chance(int percent) {
        return random.nextInt(100) < percent;
    }

    private Piece piece(int index) {
        if (chance(10)) {
            return new Piece(pick(List.of("-", "- just text", "- !<x> {a: 1}", "- - 1\n  - 2")), null, false, End.CLOSED, null);
        }
        String payerId = "PAYER-" + index;
        if (chance(15)) {
            return new Piece("- {payerId: " + payerId + ", environment: 2, baseUrl: 'https://p.example',"
                    + " authType: NONE,\n   displayName: \uD83D\uDE00} # flow", payerId, true, End.CLOSED, null);
        }
        List<Field> fields = new ArrayList<>(List.of(Field.plain("environment: PRODUCTION"),
                Field.plain("baseUrl: \"https://p.example/r4\" # url"), Field.plain("authType: 'NONE'")));
        for (List<Field> group : KNOWN) {
            if (chance(50)) {
                fields.add(pick(group));
            }
        }
        if (chance(35)) {
            fields.add(pick(UNKNOWN));
        }
        if (chance(30)) {
            fields.add(Field.notPlain("futureAnchor: &shared" + index + " {a: 1}"));
        }
        Integer uses = index > 0 && chance(30) ? random.nextInt(index) : null;
        if (uses != null) {
            fields.add(Field.notPlain("futureAlias: *shared" + uses));
        }
        Collections.shuffle(fields, random);
        if (chance(60)) {
            fields.sort(Comparator.comparing(Field::end)); // an open block scalar last, where it matters
        }
        StringBuilder text = new StringBuilder(pick(List.of("- ", "- ", "- # note\n  ", "-\n  "))).append("payerId: ")
                .append(payerId);
        for (Field field : fields) {
            text.append(pick(List.of("\n  ", "\n  ", "\n  ", "\n\n  ", "\n  # note \uD83D\uDE00\n  "))).append(field.text);
        }
        return new Piece(text.toString(), payerId, fields.stream().allMatch(Field::plain),
                fields.get(fields.size() - 1).end, uses);
    }

    @Test
    void aWriteChangesOnlyTheTextOfItsOwnEntry(@TempDir Path dir) throws Exception {
        for (int i = 0; i < FILES; i++) {
            oneFile(dir.resolve("connections.yaml"), "file " + i);
        }
        for (Expect expect : Expect.values()) {
            assertTrue(seen.containsKey(expect), expect + " never came up: " + seen);
        }
    }

    private void oneFile(Path file, String label) throws Exception {
        String lineEnd = pick(List.of("\n", "\r\n"));
        String indent = pick(List.of("", "", "  "));
        List<Piece> pieces = new ArrayList<>();
        int count = 1 + random.nextInt(4);
        for (int i = 0; i < count; i++) {
            pieces.add(piece(i));
        }
        // texts: before the first entry, then each entry's text with what follows it.
        String head = pick(HEADS);
        List<String> entries = new ArrayList<>();
        List<String> gaps = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            entries.add((indent + pieces.get(i).text.replace("\n", "\n" + indent)).replace("\n", lineEnd));
            gaps.add(pick(BETWEEN).replace("\n", lineEnd));
        }
        String endOfDocument = pick(END_OF_DOCUMENT).replace("\n", lineEnd);
        boolean open = endOfDocument.isEmpty() && chance(40);
        if (open) {
            gaps.set(count - 1, "");
        }
        head = head.replace("\n", lineEnd);

        List<Integer> keyed = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            if (pieces.get(i).payerId != null) {
                keyed.add(i);
            }
        }
        List<Integer> afterKept = keyed.stream().filter(i -> i > 0 && pieces.get(i - 1).end == End.KEEP).toList();
        int target = keyed.isEmpty() || chance(30) ? -1 : pick(afterKept.isEmpty() ? keyed : afterKept);
        boolean delete = target >= 0 && chance(50);
        Expect expect = expect(pieces, gaps, target, delete, open);
        seen.merge(expect, 1, Integer::sum);

        // What must stand before and after the written text, and the whole file.
        StringBuilder before = new StringBuilder(head);
        StringBuilder after = new StringBuilder();
        StringBuilder whole = new StringBuilder(head);
        for (int i = 0; i < count; i++) {
            String end = open && i == count - 1 ? "" : lineEnd;
            whole.append(entries.get(i)).append(end).append(gaps.get(i));
            StringBuilder side = target < 0 || i < target ? before : after;
            if (i != target) {
                side.append(entries.get(i)).append(end).append(gaps.get(i));
            } else {
                after.append(delete && count > 1 ? "" : end).append(gaps.get(i));
            }
        }
        whole.append(endOfDocument);
        after.append(endOfDocument);
        String shown = label + " " + expect + " target " + target + (delete ? " delete\n" : " save\n") + whole;

        Files.writeString(file, whole);
        FileBasedConnectionStore store = new FileBasedConnectionStore(file, MAPPER);
        List<String> others = bindings(store, target);
        String payerId = target < 0 ? "PAYER-NEW" : pieces.get(target).payerId;
        Runnable write = delete ? () -> store.delete(payerId, Environment.PRODUCTION) : () -> store.save(record(payerId));

        if (expect.compareTo(Expect.DELETED) > 0) {
            assertThrows(RouterException.class, write::run, shown);
            assertEquals(whole.toString(), Files.readString(file), shown);
            return;
        }
        try {
            write.run();
        } catch (RuntimeException e) {
            throw new AssertionError(shown, e);
        }
        String now = Files.readString(file);
        String newLineEnd = whole.indexOf("\n") < 0 ? "\n" : lineEnd; // a file of one open line has none to follow
        if (target < 0 && open) {
            before.append(newLineEnd);
        }
        if (target < 0) {
            after.insert(0, newLineEnd);
        }
        assertTrue(now.startsWith(before.toString()) && now.endsWith(after.toString())
                && now.length() >= before.length() + after.length(), () -> shown + "\nbecame\n" + now);
        String written = now.substring(before.length(), now.length() - after.length());
        if (delete) {
            assertEquals(count > 1 ? "" : indent + "[]", written, shown);
        } else {
            assertTrue(written.startsWith(indent + "- payerId: \"" + payerId + "\"" + newLineEnd), shown + "\nwrote\n" + written);
        }
        FileBasedConnectionStore reread = new FileBasedConnectionStore(file, MAPPER);
        assertEquals(others, bindings(reread, delete ? -1 : target < 0 ? count : target), shown);
        assertEquals(bindings(reread, -1), bindings(store, -1), shown);
    }

    /** Which outcome the pieces call for. */
    private static Expect expect(List<Piece> pieces, List<String> gaps, int target, boolean delete, boolean open) {
        if (target < 0) {
            return open && pieces.get(pieces.size() - 1).end != End.CLOSED ? Expect.OPEN_AT_END : Expect.SAVED_NEW;
        }
        for (int i = target + 1; i < pieces.size(); i++) {
            Integer uses = pieces.get(i).usesAnchorOf;
            if (uses != null && uses == target && pieces.get(target).text.contains("&shared" + target)) {
                return Expect.ANCHOR_IN_USE;
            }
        }
        if (!delete) {
            return pieces.get(target).plain ? Expect.SAVED_OVER : Expect.NOT_PLAIN;
        }
        // A blank line after the entry joins a |+ scalar before it, unless a comment already ends that scalar.
        boolean joins = target > 0 && pieces.get(target - 1).end == End.KEEP && !gaps.get(target - 1).contains("#")
                && gaps.get(target).stripLeading().length() < gaps.get(target).length()
                && !gaps.get(target).startsWith("  #");
        return joins ? Expect.JOINS_SCALAR : Expect.DELETED;
    }

    private static ConnectionRecord record(String payerId) {
        return ConnectionRecord.builder().payerId(payerId).environment(Environment.PRODUCTION)
                .baseUrl("https://saved.example/r4").authType(AuthType.NONE).displayName("saved \uD83D\uDE00\n# x: ' \"")
                .createdAt(Instant.EPOCH).updatedAt(Instant.EPOCH).build();
    }

    /** What every entry but one binds to, in order; a record's defaulted times are left out. */
    private static List<String> bindings(FileBasedConnectionStore store, int except) {
        List<String> readable = store.findAll().stream().map(r -> r.payerId() + "|" + r.displayName() + "|" + r.baseUrl()
                + "|" + r.contactInfo() + "|" + r.igVersion() + "|" + r.scopes()).toList();
        List<String> bindings = new ArrayList<>();
        List<FileBasedConnectionStore.InvalidEntry> invalid = store.invalidEntries();
        int nextReadable = 0;
        for (int i = 0; i < readable.size() + invalid.size(); i++) {
            int index = i;
            String binding = invalid.stream().filter(e -> e.index() == index).findFirst()
                    .map(e -> e.payerId() + "|" + e.environment() + "|" + e.problem()).orElse(null);
            if (binding == null) {
                binding = readable.get(nextReadable++);
            }
            if (i != except) {
                bindings.add(binding);
            }
        }
        return bindings;
    }
}
