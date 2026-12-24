package io.github.dflippojr.fhircrdrouter.core;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonStreamContext;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import io.github.dflippojr.fhircrdrouter.core.internal.AtomicFiles;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Default v1 {@link ConnectionStore}: connection records as a flat YAML
 * list on disk. Whole-file read + write on every mutation — fine for a
 * handful to a few hundred payer records; not meant to scale beyond that.
 *
 * <p>Each write goes to a temporary file ({@code <name>.*.tmp}) in the same
 * directory, is flushed to disk, and is then moved over the target, so a
 * crash or full disk never leaves a truncated file behind. A writer killed
 * before the move leaves its temporary file behind; the next {@link #save} or
 * {@link #delete} that writes the file removes every such file under its write
 * lock (#120). That relies on the single-process assumption below. Reads remove
 * nothing.
 *
 * <p>Windows refuses to replace a file that any other handle has open, even a
 * read-only one, so on Windows a {@link #save} or {@link #delete} waits briefly
 * (about 0.3 s in total) for another process's read to finish. If a reader keeps
 * the file open longer than that, the write fails with an
 * {@link UncheckedIOException} caused by an {@link AccessDeniedException} and the
 * file keeps its previous contents.
 *
 * <p>Reads are served from an in-memory copy of the parsed records, kept with
 * the raw file bytes it was parsed from. Every read still reads the file and
 * compares its bytes with the cached ones, re-parsing only when they differ,
 * so hand edits and other writers are seen on the next read. {@link #save}
 * and {@link #delete} refresh the cache with what they wrote. A read or parse
 * failure is thrown, never answered from the cache.
 *
 * <p>A file with no YAML content (empty, whitespace or comments only) reads as
 * no records, like a missing file, and {@link #save} writes into it.
 *
 * <p><b>One unreadable entry does not break the others (#231).</b> The file is
 * read as a YAML list of raw nodes and each node is bound on its own. A node
 * that does not bind (a field its auth type requires is missing, or it has a
 * property or enum constant this version does not know, as a file written by a
 * newer version can) is kept as an {@link InvalidEntry}, listed by
 * {@link #invalidEntries()}. Other payers resolve as usual, and {@link #findAll}
 * leaves the entry out. A lookup that would include it, by its payerId or by
 * its key, throws {@link InvalidConnectionRecordException} naming the payer,
 * the environment and the problem class, never a field value. An entry whose
 * environment this version does not know matches no key; only
 * {@link #findByPayerId} and {@link #invalidEntries()} see it. A file that is
 * not YAML, or not a list, still fails every read.
 *
 * <p><b>A write changes only the text of its own entry (#239).</b> In a list in block style, {@link #save} and
 * {@link #delete} copy every other entry, comment and blank line as it stands. {@code save} lays the record's
 * fields over its key's stored node, in place, so a newer field on that entry survives an older writer's update,
 * and appends a new key at the end of the list. {@code delete} removes every entry with the key, including an
 * unreadable one, which is how the API clears it. The saved entry is written anew by the YAML generator, so it
 * loses its own comments and quoting. An entry written anew must be a plain tree: mappings, sequences and
 * scalars, with no anchor, alias, explicit tag or duplicate key (#231, owner decision). The generator cannot
 * keep any of those, and losing one can change how the entry binds or break a newer reader. A list in flow style
 * ({@code [{...}]}) is written anew as a whole, as a list in block style, so there the rule holds for every entry.
 *
 * <p>A write refuses with a {@link RouterException}, and the file is unchanged, when it would break the file: a
 * value outside the plain tree in an entry written anew, an entry whose anchor another entry uses, a tag or
 * anchor on the list itself, or a second YAML document. The new text is also parsed before it replaces the file,
 * and the write refuses unless every entry reads back as it was, or as it was meant.
 *
 * <p><b>Single-process assumption:</b> there is no cross-process file lock.
 * One process (and ideally one store instance) must own the file; concurrent
 * writers in separate processes or instances can lose each other's updates.
 * They can also fail: a writer's sweep may delete the temporary file another
 * instance is still filling, and that instance's write then fails with an
 * {@link UncheckedIOException} and leaves the file as it was. Threads sharing
 * one instance are safe. A {@link #save} or {@link #delete} also sweeps any
 * {@code <name>.*.tmp} as an orphan, so keep the file in a directory where no
 * other file name extends this one's (for example {@code a.yaml} and
 * {@code a.yaml.x}).
 */
public final class FileBasedConnectionStore implements ConnectionStore {

    private final Path path;
    private final ObjectMapper mapper;
    private final AtomicFiles.Mover mover;
    private final AtomicFiles.TempFileCreator tempFiles;
    private final AtomicFiles.Deleter sweepDeleter;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private volatile Snapshot cache;

    public FileBasedConnectionStore(Path path) {
        this(path, defaultMapper());
    }

    // Visible for tests, which inject a mapper that fails mid-write or counts parses.
    FileBasedConnectionStore(Path path, ObjectMapper mapper) {
        this(path, mapper, AtomicFiles::move);
    }

    // Visible for tests, which inject a move that is refused the way Windows refuses it.
    FileBasedConnectionStore(Path path, ObjectMapper mapper, AtomicFiles.Mover mover) {
        this(path, mapper, mover, Files::createTempFile);
    }

    // Visible for tests, which check each temporary file's permissions the moment it exists.
    FileBasedConnectionStore(Path path, ObjectMapper mapper, AtomicFiles.Mover mover,
                             AtomicFiles.TempFileCreator tempFiles) {
        this(path, mapper, mover, tempFiles, Files::deleteIfExists);
    }

    // Visible for tests, which make the sweep of orphaned temporary files fail.
    FileBasedConnectionStore(Path path, ObjectMapper mapper, AtomicFiles.Mover mover,
                             AtomicFiles.TempFileCreator tempFiles, AtomicFiles.Deleter sweepDeleter) {
        this.path = path;
        this.mapper = mapper;
        this.mover = mover;
        this.tempFiles = tempFiles;
        this.sweepDeleter = sweepDeleter;
    }

    private static ObjectMapper defaultMapper() {
        return new ObjectMapper(new YAMLFactory())
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .enable(SerializationFeature.INDENT_OUTPUT);
    }

    /**
     * The payer's records. Throws {@link InvalidConnectionRecordException} when an entry this version
     * cannot read names this payer, since the answer would otherwise be silently incomplete.
     */
    @Override
    public List<ConnectionRecord> findByPayerId(String payerId) {
        Snapshot snapshot = readAll();
        for (InvalidEntry invalid : snapshot.invalid) {
            if (invalid.hasPayerId(payerId)) {
                throw invalidRecord(invalid);
            }
        }
        return snapshot.records.stream().filter(r -> r.payerId().equals(payerId)).toList();
    }

    /**
     * The record for one key. Throws {@link InvalidConnectionRecordException} when an entry this
     * version cannot read has this key, so a broken record never reads as absent (#231).
     */
    @Override
    public Optional<ConnectionRecord> findByPayerIdAndEnvironment(String payerId, Environment environment) {
        Snapshot snapshot = readAll();
        for (InvalidEntry invalid : snapshot.invalid) {
            if (invalid.hasPayerId(payerId) && environment != null && invalid.environment() == environment) {
                throw invalidRecord(invalid);
            }
        }
        return snapshot.records.stream()
                .filter(r -> r.payerId().equals(payerId) && r.environment() == environment)
                .findFirst();
    }

    /** Every record this version can read; entries it cannot read are left out (#231). */
    @Override
    public List<ConnectionRecord> findAll() {
        return readAll().records;
    }

    /**
     * The stored entries this version cannot read, in file order, for an admin tool to show (#231).
     * Empty when every entry binds. Not on {@link ConnectionStore}: it describes this file format.
     * A read that fails as a whole (the file is not YAML, or not a list) throws, as the lookups do.
     */
    public List<InvalidEntry> invalidEntries() {
        return readAll().invalid;
    }

    /**
     * Writes the record over its key's stored entry, in place, or appends it when the key has none.
     * The record's fields are laid over the stored entry's node, so a property this version does not
     * know survives the update (#231). The text of every other entry stays as it is (#239).
     * A later entry with the same key is dropped, as before.
     */
    @Override
    public void save(ConnectionRecord record) {
        lock.writeLock().lock();
        try {
            Snapshot snapshot = readAll();
            write(snapshot, snapshot.withKey(record.payerId(), record.environment()), record);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Removes every stored entry with this key, including one this version cannot read, which makes
     * delete the way to clear a broken entry through the API (#231). The text of every other entry stays as it
     * is (#239).
     */
    @Override
    public void delete(String payerId, Environment environment) {
        lock.writeLock().lock();
        try {
            Snapshot snapshot = readAll();
            SortedSet<Integer> touched = snapshot.withKey(payerId, environment);
            // No match: leave the file alone, so a no-op delete neither creates it nor
            // risks a refused replace on Windows.
            if (!touched.isEmpty()) {
                write(snapshot, touched, null);
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * One entry of the file a write leaves behind: the stored entry it comes from (null for a new or a saved one),
     * and the node whose text the write puts there (null where the stored text stays).
     */
    private record Planned(Integer stored, JsonNode node) { }

    /**
     * Replaces the touched entries by {@code saved}, or removes them where it is null. A list in block style keeps
     * the text of every entry the write does not touch; any other list ({@code [{...}]}) is written anew from the
     * tree, so there each entry must be one the YAML generator can write back.
     */
    private void write(Snapshot snapshot, SortedSet<Integer> touched, ConnectionRecord saved) {
        List<String> refusals = snapshot.refusals();
        refuseUnwritable(refusals); // first, since a second document may not even be YAML
        StoredText text = textOf(snapshot);
        List<Planned> planned = new ArrayList<>();
        ObjectNode known = saved == null ? null : mapper.valueToTree(saved);
        for (int index = 0; index < snapshot.entries.size(); index++) {
            Entry entry = snapshot.entries.get(index);
            if (!touched.contains(index)) {
                planned.add(new Planned(index, text.isBlockList() ? null
                        : prepare(index, entry, entry.node, entry.record(), refusals)));
                refuseLostAnchors(snapshot, touched, index, text.anchorOwners(index), refusals);
            } else if (known != null && index == touched.first()) {
                planned.add(new Planned(null, prepare(index, entry, overlay(entry.node, known), saved, refusals)));
            }
        }
        if (known != null && touched.isEmpty()) {
            planned.add(new Planned(null, known));
        }
        refuseUnwritable(refusals);
        writeAll(snapshot, text, touched, planned, known);
    }

    /** An alias keeps its meaning only while the entry with its anchor stays as it is. */
    private static void refuseLostAnchors(Snapshot snapshot, SortedSet<Integer> touched, int index, Set<Integer> owners,
                                          List<String> refusals) {
        for (int owner : owners) {
            if (touched.contains(owner)) {
                refusals.add(where(owner, snapshot.entries.get(owner), "") + " (its YAML anchor is used by "
                        + name(index, snapshot.entries.get(index)) + ")");
            }
        }
    }

    /**
     * The file's text with the place of each entry, read once for a snapshot and only by a write, so no read
     * depends on it. The bytes have been parsed, so a failure here is a refusal.
     */
    private StoredText textOf(Snapshot snapshot) {
        try {
            if (isBlank(snapshot.bytes)) {
                return StoredText.of(new byte[0]); // never kept: stores share the empty snapshot
            }
            if (snapshot.text == null) {
                snapshot.text = StoredText.of(snapshot.bytes);
            }
            return snapshot.text;
        } catch (CharacterCodingException e) {
            throw refusal("its bytes are not valid UTF-8, so they cannot be copied as they are");
        }
    }

    /** A refusal the stored file is the cause of. */
    private RouterException refusal(String reason) {
        return refusal(reason, "Edit the file by hand first.");
    }

    private RouterException refusal(String reason, String advice) {
        return new RouterException("Refusing to write connection store at " + path + ": " + reason + ". " + advice);
    }

    /**
     * The node to write for one entry whose text is written anew. The YAML generator cannot write every value back
     * as it was read (#231), so a value it would change is handled before anything is written:
     * <ul>
     *   <li>a value outside the plain tree (an anchor, an alias, an explicit tag such as
     *   {@code environment: !!float 2} or a type id such as {@code futurePolicy: !<limit>}, or a duplicate key,
     *   which a tree keeps once, so {@code status: INACTIVE} then {@code status: ACTIVE} would become a routable
     *   ACTIVE entry) is refused (owner decisions on #231: option 3, then the allowlist);</li>
     *   <li>a number with a leading zero ({@code environment: 02}, octal 2; {@code lastVerifiedAt: 010},
     *   octal 8), which would come back quoted, as a string, is written as the field's bound value when it is
     *   a known field of a readable entry, the same value the store wrote before #231, so it binds as before;
     *   anywhere else its type is unknown and it is refused.</li>
     * </ul>
     * A save that sets the field writes over its stored value, so the entry's own repair goes ahead; deleting
     * the entry rewrites nothing of it.
     * A refusal is noted by position, key and field, never by value.
     */
    private JsonNode prepare(int index, Entry entry, JsonNode node, ConnectionRecord record, List<String> refusals) {
        List<StoredYaml.Problem> problems = StoredYaml.problems(node);
        if (problems.isEmpty()) {
            return node;
        }
        ObjectNode bound = record == null || !(node instanceof ObjectNode) ? null : mapper.valueToTree(record);
        ObjectNode fixed = null;
        for (StoredYaml.Problem problem : problems) {
            // A known field is matched by its exact name: status.future is its own field, never a path into status.
            if (problem.boundValueKeepsBinding() && bound != null && problem.field() != null
                    && bound.has(problem.field())) {
                fixed = fixed == null ? ((ObjectNode) node).deepCopy() : fixed;
                fixed.set(problem.field(), bound.get(problem.field()));
            } else {
                refusals.add(where(index, entry, problem.path()) + " (" + problem.reason()
                        + (problem.boundValueKeepsBinding() ? ", whose type is unknown here)" : ")"));
            }
        }
        return fixed == null ? node : fixed;
    }

    private static String where(int index, Entry entry, String field) {
        return name(index, entry) + ", " + (field.isEmpty() ? "the entry itself" : "field " + field);
    }

    private static String name(int index, Entry entry) {
        return "entry " + index + " (payerId=" + entry.payerId() + " environment="
                + (entry.environment() == null ? "(unreadable)" : entry.environment()) + ")";
    }

    /** Refuses the write, before anything is written, when it would lose or change a value it cannot write back. */
    private void refuseUnwritable(List<String> refusals) {
        if (!refusals.isEmpty()) {
            throw refusal("this write would lose or change: " + String.join("; ", refusals));
        }
    }

    /**
     * The stored node with the record's fields laid over it; fields this version does not know stay.
     * A node with a key is an object, since a scalar or null list item has no payerId, unless the
     * entry is anchored or tagged as a whole, in which case it is left as it stands and the write refuses it.
     */
    private static JsonNode overlay(JsonNode stored, ObjectNode known) {
        if (!(stored instanceof ObjectNode object)) {
            return stored; // an entry anchored or tagged as a whole: the write refuses it as it stands
        }
        ObjectNode merged = object.deepCopy();
        merged.setAll(known);
        return merged;
    }

    private InvalidConnectionRecordException invalidRecord(InvalidEntry invalid) {
        return new InvalidConnectionRecordException("Connection record cannot be read: " + describe(invalid)
                + " in " + path, invalid.payerId(), invalid.environment(), invalid.problem());
    }

    /** Names the entry by key, position and problem class only, never by a field value. */
    private static String describe(InvalidEntry invalid) {
        return "payerId=" + invalid.payerId()
                + " environment=" + (invalid.environment() == null ? "(unreadable)" : invalid.environment())
                + " (entry " + invalid.index() + ", " + invalid.problem() + ")";
    }

    private Snapshot readAll() {
        lock.readLock().lock();
        try {
            if (!Files.exists(path)) {
                cache = null;
                return Snapshot.EMPTY;
            }
            byte[] bytes = Files.readAllBytes(path);
            Snapshot cached = cache;
            if (cached != null && Arrays.equals(cached.bytes, bytes)) {
                return cached;
            }
            Snapshot parsed = parse(bytes);
            cache = parsed;
            return parsed;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed reading connection store at " + path, e);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Reads the file as a YAML list, then binds each list item on its own, so one entry this version
     * cannot read leaves the others usable (#231). A file that is not a list, or not YAML, still fails as
     * a whole.
     */
    private Snapshot parse(byte[] bytes) throws IOException {
        if (!hasContent(bytes)) {
            return bind(bytes, List.of(), null); // blanks and comments only: no document at all
        }
        return snapshot(bytes, mapper.readValue(bytes, StoredYaml.Document.class));
    }

    private Snapshot snapshot(byte[] bytes, StoredYaml.Document document) throws IOException {
        // A null document (null, ~) never reaches the deserializer: readValue answers it as null.
        JsonNode root = document == null ? null : document.root();
        if (root == null) {
            // No records, but a save replaces the whole file: a document after this one still refuses it.
            return bind(bytes, List.of(), StoredYaml.allowlist(null, bytes));
        }
        if (!root.isArray()) {
            throw new IOException("expected a YAML list of connection records, found " + root.getNodeType());
        }
        String unwritable = StoredYaml.allowlist((ArrayNode) root, bytes);
        List<JsonNode> nodes = new ArrayList<>();
        root.forEach(nodes::add);
        return bind(bytes, nodes, unwritable);
    }

    /**
     * Pairs each node with what its list item binds to. Items are bound from the YAML parser over the
     * file's bytes, item by item, never from the tree: that is the binding the store always had, so every
     * scalar (an unquoted {@code 1.10}, {@code +2}, a tagged or decimal value) binds as it did before. An
     * item that does not bind is kept as an invalid entry; its key is read the same way, field by field.
     */
    private Snapshot bind(byte[] bytes, List<JsonNode> nodes, String unwritable) throws IOException {
        if (nodes.isEmpty()) {
            return new Snapshot(bytes, List.of(), List.of(), List.of(), unwritable);
        }
        List<Bound<ConnectionRecord>> bound = bindEach(bytes, mapper.readerFor(ConnectionRecord.class), nodes.size());
        List<Bound<PayerIdField>> payerIds = null;
        List<Bound<EnvironmentField>> environments = null;
        List<Entry> entries = new ArrayList<>();
        List<ConnectionRecord> records = new ArrayList<>();
        List<InvalidEntry> invalid = new ArrayList<>();
        for (int index = 0; index < nodes.size(); index++) {
            JsonNode node = nodes.get(index);
            ConnectionRecord record = bound.get(index).value();
            if (record != null) {
                records.add(record);
                entries.add(new Entry(node, record.payerId(), record.environment(), record, null));
                continue;
            }
            if (payerIds == null) {
                payerIds = bindEach(bytes, keyReader(PayerIdField.class), nodes.size());
                environments = bindEach(bytes, keyReader(EnvironmentField.class)
                        .with(DeserializationFeature.READ_UNKNOWN_ENUM_VALUES_AS_NULL), nodes.size());
            }
            PayerIdField payerId = payerIds.get(index).value();
            EnvironmentField environment = environments.get(index).value();
            InvalidEntry entry = new InvalidEntry(index, payerId == null ? null : payerId.payerId,
                    environment == null ? null : environment.environment, bound.get(index).problem());
            invalid.add(entry);
            entries.add(new Entry(node, entry.payerId(), entry.environment(), null, entry.problem()));
        }
        return new Snapshot(bytes, List.copyOf(entries), List.copyOf(records), List.copyOf(invalid), unwritable);
    }

    private ObjectReader keyReader(Class<?> type) {
        return mapper.readerFor(type).without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    /** What one list item bound to, or the simple class name of the root exception that stopped it. */
    private record Bound<T>(T value, String problem) { }

    /**
     * One key field of an entry, bound alone so a broken environment cannot hide a readable payerId. Bound to a
     * field, not through a creator: a key written twice takes its last value, as {@link ConnectionRecord} does,
     * where a one-property creator would be built on the first and fail on the second, losing the key.
     */
    private static final class PayerIdField {
        @JsonProperty("payerId")
        private String payerId;
    }

    private static final class EnvironmentField {
        @JsonProperty("environment")
        private Environment environment;
    }

    /**
     * Binds each item of the file's top-level list with {@code reader}, on the YAML parser. After an item
     * fails, the parser is moved to the item's end (back to the list's own context), so the next item
     * binds as usual. A read failure inside an item is caught too (the parser has no number for
     * {@code .nan} in a string field): the bytes already parsed as a tree, so the stream itself is sound.
     */
    private <T> List<Bound<T>> bindEach(byte[] bytes, ObjectReader reader, int expected) throws IOException {
        List<Bound<T>> out = new ArrayList<>();
        try (JsonParser parser = mapper.createParser(bytes)) {
            parser.nextToken();
            JsonStreamContext list = parser.getParsingContext();
            while (parser.nextToken() != JsonToken.END_ARRAY) {
                try {
                    T value = reader.readValue(parser);
                    out.add(value == null ? new Bound<>(null, "NullEntry") : new Bound<>(value, null));
                } catch (JsonProcessingException | IllegalArgumentException e) {
                    out.add(new Bound<>(null, rootCause(e).getClass().getSimpleName()));
                    while (parser.getParsingContext() != list) {
                        parser.nextToken();
                    }
                }
            }
        }
        if (out.size() != expected) {
            throw new IOException("the YAML list read as " + expected + " items but bound as " + out.size());
        }
        return out;
    }

    private static Throwable rootCause(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        return root;
    }

    /**
     * Whether the YAML holds a value at all. An empty, whitespace-only or comment-only file has no
     * token, and {@code readValue} rejects it instead of returning null, so it is answered here as
     * no records, the same as a missing file or {@code null} (#193). Anything else, including a
     * malformed document, goes on to {@code readValue} and fails there. Blank text is checked first
     * because the YAML scanner rejects a tab where a token could start, so a tab-only file would
     * otherwise fail.
     */
    private boolean hasContent(byte[] bytes) throws IOException {
        if (isBlank(bytes)) {
            return false;
        }
        try (JsonParser parser = mapper.createParser(bytes)) {
            return parser.nextToken() != null;
        }
    }

    private static boolean isBlank(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8).isBlank();
    }

    private void writeAll(Snapshot snapshot, StoredText text, SortedSet<Integer> touched, List<Planned> planned,
                          ObjectNode known) {
        Path dir = path.toAbsolutePath().getParent();
        Path tmp = null;
        try {
            // Under the write lock and, by the single-process assumption, the only writer of this
            // file: every <name>.*.tmp here is a killed writer's orphan (#120). A missing directory
            // has none, and the sweep ignores it; the temp-file call below creates it.
            AtomicFiles.sweepOrphanedTemps(dir, path, sweepDeleter);
            tmp = AtomicFiles.createOwnerOnlyTempNextTo(tempFiles, path);
            mirrorPermissions(tmp);
            String generated = generate(planned);
            // Blanks hold nothing to keep, and a tab among them is no YAML in front of an entry.
            byte[] bytes = isBlank(snapshot.bytes) ? generated.getBytes(StandardCharsets.UTF_8)
                    : text.replace(touched, generated.replaceFirst("^---\n", ""));
            // Parsed before the replace, so a write that would break the file never happens.
            Snapshot written = parseWritten(bytes);
            refuseUnlessAsPlanned(snapshot, text, written, planned, known);
            AtomicFiles.writeDurably(tmp, bytes);
            try {
                AtomicFiles.replace(tmp, path, mover);
            } catch (AccessDeniedException e) {
                throw new UncheckedIOException("Failed writing connection store at " + path
                        + ": the file is open in another process or access is denied", e);
            }
            tmp = null;
            cache = written;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed writing connection store at " + path, e);
        } finally {
            AtomicFiles.deleteQuietly(tmp);
        }
    }

    /** The planned nodes as the YAML generator writes them, a list in block style; empty where there are none. */
    private String generate(List<Planned> planned) throws IOException {
        List<JsonNode> nodes = planned.stream().map(Planned::node).filter(Objects::nonNull).toList();
        if (nodes.isEmpty()) {
            return "";
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        ArrayNode list = mapper.createArrayNode();
        list.addAll(nodes);
        mapper.writeValue(buffer, list);
        return buffer.toString(StandardCharsets.UTF_8);
    }

    /**
     * Parses the bytes a write is about to store, as a read of the file would. They always hold a list. Bytes no read
     * could parse are refused, such as a file grown over the YAML parser's 3 MB limit. The parser's exception is not
     * attached, since its message can quote a value.
     */
    private Snapshot parseWritten(byte[] bytes) throws IOException {
        try (JsonParser parser = mapper.createParser(bytes)) {
            return snapshot(bytes, mapper.readValue(parser, StoredYaml.Document.class));
        } catch (JsonProcessingException e) {
            throw refusal("the new text could not be read back, for example because the file would be over the YAML"
                    + " parser's limit of 3 MB", "Make the file or the record smaller.");
        }
    }

    /**
     * The last check before the file is replaced (#239): the new text must read back as the write meant it. An
     * entry whose text stays has the same YAML events and binds as before; an entry written anew has the node that
     * was meant. This refuses what no rule names, such as a line end that a new entry adds to a block scalar at the
     * end of the file, or a blank line that joins one ({@code |+}) once the entry between them is gone.
     */
    private void refuseUnlessAsPlanned(Snapshot before, StoredText textBefore, Snapshot after, List<Planned> planned,
                                       ObjectNode known) {
        if (after.unwritable != null || after.entries.size() != planned.size()) {
            throw refusal("the new text would not read back as the same list");
        }
        StoredText textAfter = textOf(after);
        for (int index = 0; index < planned.size(); index++) {
            Planned plan = planned.get(index);
            Entry now = after.entries.get(index);
            boolean same = plan.node() == null
                    ? textAfter.values(index).equals(textBefore.values(plan.stored()))
                    : now.node.equals(plan.node());
            if (!same || !(plan.stored() == null || bindsAlike(before.entries.get(plan.stored()), now))) {
                throw plan.stored() == null ? savedEntryRefusal(before, index, plan.node(), now.node, known)
                        : refusal(name(plan.stored(), before.entries.get(plan.stored())) + " would not read back as it"
                                + " was, for example because a block scalar would take in the text next to it");
            }
        }
    }

    /**
     * The refusal for a saved entry that would not read back as it was meant (#280). Its cause is the record, unless
     * every field that would change is one the save keeps from the stored entry. Entries before the first touched one
     * all stay, so that stored entry has the same index as the saved one.
     */
    private RouterException savedEntryRefusal(Snapshot before, int index, JsonNode meant, JsonNode now,
                                              ObjectNode known) {
        String reason = "the saved entry would not read back as it was meant";
        List<String> changed = new ArrayList<>();
        meant.fieldNames().forEachRemaining(field -> {
            if (!meant.get(field).equals(now.get(field))) {
                changed.add(field);
            }
        });
        List<String> ofRecord = changed.stream().filter(known::has).toList();
        if (ofRecord.isEmpty() && !changed.isEmpty()) {
            return refusal(reason + ": " + where(index, before.entries.get(index), changed.get(0)));
        }
        return refusal(reason + ", in field " + String.join(", ", ofRecord), "Change the record: the YAML writer cannot"
                + " keep such a value, for example one with half a surrogate pair.");
    }

    /**
     * Whether two readings of one entry have the same key, problem and record. {@code createdAt} and
     * {@code updatedAt} are left out: a record with none takes the time of the read, and where the entry has them
     * its events or node are compared too.
     */
    private boolean bindsAlike(Entry before, Entry now) {
        return Arrays.asList(before.payerId(), before.environment(), before.problem())
                .equals(Arrays.asList(now.payerId(), now.environment(), now.problem()))
                && (Objects.equals(before.record(), now.record())
                || withoutTimes(before.record()).equals(withoutTimes(now.record())));
    }

    private ObjectNode withoutTimes(ConnectionRecord record) {
        ObjectNode node = mapper.valueToTree(record);
        return node.remove(List.of("createdAt", "updatedAt"));
    }

    /**
     * An entry of the stored list that this version cannot bind to a {@link ConnectionRecord} (#231).
     * It names the entry and the problem, never a field value.
     *
     * @param index the entry's zero-based position in the stored list
     * @param payerId the entry's {@code payerId}, or {@code null} when it has none this version can read
     * @param environment the entry's environment, or {@code null} when it has none this version knows
     * @param problem the simple class name of the exception that stopped the entry binding, or
     *     {@code NullEntry} for an empty list item
     */
    public record InvalidEntry(int index, String payerId, Environment environment, String problem) {
        boolean hasPayerId(String other) {
            return payerId != null && payerId.equals(other);
        }
    }

    /**
     * One item of the stored list: its node as read, never modified, its key, which is null where this
     * version cannot read it, and the record it binds to, or null when it does not bind, with the problem.
     */
    private record Entry(JsonNode node, String payerId, Environment environment, ConnectionRecord record,
                         String problem) {
        boolean hasKey(String otherPayerId, Environment otherEnvironment) {
            // A null payerId or environment matched nothing before #231 and must not throw, nor match an entry
            // whose payerId or environment this version cannot read.
            return payerId != null && payerId.equals(otherPayerId)
                    && environment != null && otherEnvironment == environment;
        }
    }

    /**
     * What the file held, together with the exact file bytes it came from, and what keeps the document as a
     * whole from being written back (null where nothing does).
     */
    private static final class Snapshot {
        static final Snapshot EMPTY = new Snapshot(new byte[0], List.of(), List.of(), List.of(), null);

        private final byte[] bytes;
        private final List<Entry> entries;
        private final List<ConnectionRecord> records;
        private final List<InvalidEntry> invalid;
        private final String unwritable;
        /** Set by the first write that needs it, under the store's write lock; see {@link #textOf}. */
        private StoredText text;

        private Snapshot(byte[] bytes, List<Entry> entries, List<ConnectionRecord> records, List<InvalidEntry> invalid,
                         String unwritable) {
            this.bytes = bytes;
            this.entries = entries;
            this.records = records;
            this.invalid = invalid;
            this.unwritable = unwritable;
        }

        /** The indexes of the entries with this key, which a write of the key is about. */
        SortedSet<Integer> withKey(String payerId, Environment environment) {
            SortedSet<Integer> indexes = new TreeSet<>();
            for (int index = 0; index < entries.size(); index++) {
                if (entries.get(index).hasKey(payerId, environment)) {
                    indexes.add(index);
                }
            }
            return indexes;
        }

        /** The refusals a write starts from: the document's own, if any. */
        List<String> refusals() {
            List<String> refusals = new ArrayList<>();
            if (unwritable != null) {
                refusals.add("the document itself (" + unwritable + ")");
            }
            return refusals;
        }
    }

    /** Gives the temporary file the existing store file's mode, where POSIX permissions exist. */
    private void mirrorPermissions(Path tmp) throws IOException {
        if (AtomicFiles.posix(path) && Files.exists(path)) {
            Files.setPosixFilePermissions(tmp, Files.getPosixFilePermissions(path));
        }
    }
}
