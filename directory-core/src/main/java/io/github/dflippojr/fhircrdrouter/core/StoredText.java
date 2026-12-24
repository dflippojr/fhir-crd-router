package io.github.dflippojr.fhircrdrouter.core;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.events.AliasEvent;
import org.yaml.snakeyaml.events.CollectionEndEvent;
import org.yaml.snakeyaml.events.CollectionStartEvent;
import org.yaml.snakeyaml.events.Event;
import org.yaml.snakeyaml.events.NodeEvent;
import org.yaml.snakeyaml.events.ScalarEvent;
import org.yaml.snakeyaml.parser.Parser;
import org.yaml.snakeyaml.parser.ParserImpl;
import org.yaml.snakeyaml.reader.StreamReader;
import org.yaml.snakeyaml.scanner.Scanner;
import org.yaml.snakeyaml.scanner.ScannerImpl;
import org.yaml.snakeyaml.tokens.Token;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;

/**
 * The connection file as text, with the place of each entry in it, so a write can change the text of one entry
 * and copy the rest (#239).
 *
 * <p>An entry's text runs from the start of its dash's line to the end of the line that holds its last value. A
 * comment on that line is the entry's; comments and blank lines after it belong to no entry and always stay.
 *
 * <p>The places come from the YAML scanner's tokens. Their marks count code points, so the text is held and cut as
 * code points, never as bytes or chars. A block's end token lies past the comments that follow it, so it is never
 * taken for the end of an entry.
 */
final class StoredText {

    private static final int BYTE_ORDER_MARK = 0xFEFF;

    /** A piece of the text, from {@code start} up to and not including {@code end}. */
    private record Span(int start, int end) { }

    /** What one YAML event says: its kind, anchor, tag, style and scalar text, each null where it has none. */
    record Value(Event.ID kind, String anchor, String tag, Object style, String scalar) {
        static Value of(Event event) {
            String anchor = event instanceof NodeEvent node ? node.getAnchor() : null;
            if (event instanceof ScalarEvent scalar) {
                return new Value(event.getEventId(), anchor, scalar.getTag(), scalar.getScalarStyle(), scalar.getValue());
            }
            if (event instanceof CollectionStartEvent start) {
                return new Value(event.getEventId(), anchor, start.getTag(), start.getFlowStyle(), null);
            }
            return new Value(event.getEventId(), anchor, null, null, null);
        }
    }

    private final int[] text;
    /** Where the entries are, for a list in block style; empty for any other document. */
    private final List<Span> places = new ArrayList<>();
    private int dashColumn;
    private boolean blockList;
    /** The document's value where it is not a block list ({@code [...]}, {@code null}), or null where it has none. */
    private Span value;
    /** Where the document ends: at its {@code ...}, or at the end of the text. */
    private int documentEnd;

    private final List<List<Value>> values = new ArrayList<>();
    private final List<Set<Integer>> anchorOwners = new ArrayList<>();

    private StoredText(String decoded) {
        text = decoded.codePoints().toArray();
        Tokens tokens = new Tokens(new ScannerImpl(new StreamReader(decoded), new LoaderOptions()));
        readEvents(new ParserImpl(tokens));
        findPlaces(tokens.read);
    }

    /** The scanner the events are read from, noting each token, so the text is scanned once. */
    private static final class Tokens implements Scanner {
        private final Scanner scanner;
        private final List<Token> read = new ArrayList<>();

        Tokens(Scanner scanner) {
            this.scanner = scanner;
        }

        @Override
        public boolean checkToken(Token.ID... choices) {
            return scanner.checkToken(choices);
        }

        @Override
        public Token peekToken() {
            return scanner.peekToken();
        }

        @Override
        public Token getToken() {
            Token token = scanner.getToken();
            read.add(token);
            return token;
        }

        @Override
        public void resetDocumentIndex() {
            scanner.resetDocumentIndex();
        }
    }

    /** Reads bytes the store has already parsed. It fails for bytes that are not strict UTF-8, which it cannot copy. */
    static StoredText of(byte[] bytes) throws CharacterCodingException {
        return new StoredText(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
    }

    /** Whether the document is a list in block style, whose entries can be written one at a time. */
    boolean isBlockList() {
        return blockList;
    }

    /** One entry's YAML events: every value with its tag, anchor and style, but no comment or layout. */
    List<Value> values(int entry) {
        return values.get(entry);
    }

    /** The entries whose anchor an alias in this entry stands for: for each alias, the last such anchor before it. */
    Set<Integer> anchorOwners(int entry) {
        return anchorOwners.get(entry);
    }

    private void findPlaces(List<Token> tokens) {
        int depth = 0;
        int dash = -1;
        int first = -1;
        int end = -1;
        documentEnd = text.length;
        for (Token token : tokens) {
            switch (token.getTokenId()) {
                case StreamStart, Directive, DocumentStart, StreamEnd -> { }
                case DocumentEnd -> documentEnd = token.getStartMark().getIndex();
                case BlockEnd -> depth--;
                case BlockEntry -> {
                    if (depth == 1) { // only a block list has a dash at this depth
                        addPlace(dash, end);
                        dash = token.getStartMark().getIndex();
                        dashColumn = token.getStartMark().getColumn();
                    }
                    end = token.getEndMark().getIndex();
                }
                default -> {
                    if (first < 0) {
                        first = token.getStartMark().getIndex();
                        blockList = token.getTokenId() == Token.ID.BlockSequenceStart;
                    }
                    depth += depthChange(token.getTokenId());
                    end = token.getEndMark().getIndex();
                }
            }
        }
        addPlace(dash, end);
        value = first < 0 || blockList ? null : new Span(first, end);
    }

    private static int depthChange(Token.ID id) {
        return switch (id) {
            case BlockSequenceStart, BlockMappingStart, FlowSequenceStart, FlowMappingStart -> 1;
            case FlowSequenceEnd, FlowMappingEnd -> -1;
            default -> 0;
        };
    }

    /** Adds the entry with its dash at {@code dash} (none before the first) and its last token's end at {@code lastEnd}. */
    private void addPlace(int dash, int lastEnd) {
        if (dash < 0) {
            return;
        }
        int start = dash;
        while (start > 0 && text[start - 1] == ' ') {
            start--;
        }
        int end = lastEnd;
        while (text[end - 1] == ' ' || isLineBreak(text[end - 1])) {
            end--; // a block scalar's token ends past the blank lines after it
        }
        while (end < text.length && !isLineBreak(text[end])) {
            end++;
        }
        places.add(new Span(start, end));
    }

    private void readEvents(Parser parser) {
        Map<String, Integer> anchors = new HashMap<>();
        int depth = 0;
        for (Event event = parser.getEvent(); !event.is(Event.ID.DocumentEnd) && !event.is(Event.ID.StreamEnd);
                event = parser.getEvent()) {
            boolean ends = event instanceof CollectionEndEvent;
            if (ends) {
                depth--;
            } else if (depth == 1) {
                values.add(new ArrayList<>());
                anchorOwners.add(new HashSet<>());
            }
            if (depth > 0) {
                values.get(values.size() - 1).add(Value.of(event));
                noteAnchor(event, anchors);
            }
            if (event instanceof CollectionStartEvent) {
                depth++;
            }
        }
    }

    private void noteAnchor(Event event, Map<String, Integer> anchors) {
        int entry = values.size() - 1;
        if (event instanceof AliasEvent alias) {
            Integer owner = anchors.get(alias.getAnchor());
            if (owner != null) {
                anchorOwners.get(entry).add(owner);
            }
        } else if (event instanceof NodeEvent node && node.getAnchor() != null) {
            anchors.put(node.getAnchor(), entry);
        }
    }

    /**
     * The file's bytes with the {@code touched} entries' text taken out and {@code written} put in: in the place of
     * the first touched entry, or at the document's end where there is none. {@code written} is block list text as the
     * YAML generator writes it, or empty; a list left with no entry becomes {@code []}. In a document that is not a
     * block list the whole value is taken out instead, so {@code written} must hold every entry.
     */
    byte[] replace(SortedSet<Integer> touched, String written) {
        StringBuilder out = new StringBuilder();
        boolean pending = !written.isEmpty() || !blockList || touched.size() == places.size();
        String lines = lines(written.isEmpty() ? "[]\n" : written);
        int from = 0;
        if (blockList) {
            for (int entry : touched) {
                Span place = places.get(entry);
                copy(from, place.start, out);
                if (pending) {
                    out.append(lines);
                    from = place.end;
                    pending = false;
                } else {
                    from = afterLineBreak(place.end);
                }
            }
        } else if (value != null) {
            Span cut = valueWithItsLine();
            copy(from, cut.start, out);
            from = cut.end;
        }
        if (pending) {
            copy(from, documentEnd, out);
            if (!endsAtLineStart(out)) {
                out.append(lineBreak());
            }
            out.append(lines).append(lineBreak());
            from = documentEnd;
        }
        copy(from, text.length, out);
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    private void copy(int start, int end, StringBuilder out) {
        out.append(new String(text, start, end - start));
    }

    /** The generator's lines with the file's own line ends and its list's indentation, without the last line end. */
    private String lines(String written) {
        String indent = " ".repeat(dashColumn);
        return indent + written.substring(0, written.length() - 1).replace("\n", lineBreak() + indent);
    }

    /** The line end new text gets: the one the file's first line has. */
    private String lineBreak() {
        for (int i = 0; i < text.length; i++) {
            if (text[i] == '\n') {
                return i > 0 && text[i - 1] == '\r' ? "\r\n" : "\n";
            }
        }
        return "\n";
    }

    /** The document's value, with the spaces around it and its line end where nothing else stands on its line. */
    private Span valueWithItsLine() {
        int end = value.end;
        while (end < text.length && text[end] == ' ') {
            end++;
        }
        if (end < text.length && !isLineBreak(text[end])) {
            return value; // a comment follows on the line
        }
        int start = value.start;
        while (start > 0 && text[start - 1] == ' ') {
            start--;
        }
        return new Span(start, isLineStart(start) ? afterLineBreak(end) : end);
    }

    private int afterLineBreak(int at) {
        if (at + 1 < text.length && text[at] == '\r' && text[at + 1] == '\n') {
            return at + 2;
        }
        return Math.min(at + 1, text.length);
    }

    private boolean isLineStart(int at) {
        return at == 0 || isLineBreak(text[at - 1]) || (at == 1 && text[0] == BYTE_ORDER_MARK);
    }

    private static boolean endsAtLineStart(CharSequence out) {
        int last = out.length() - 1;
        return last < 0 || isLineBreak(out.charAt(last)) || (last == 0 && out.charAt(0) == BYTE_ORDER_MARK);
    }

    /** The line breaks of YAML 1.1, which the scanner follows: a comment ends at any of them. */
    private static boolean isLineBreak(int c) {
        return c == '\n' || c == '\r' || c == 0x85 || c == 0x2028 || c == 0x2029;
    }
}
