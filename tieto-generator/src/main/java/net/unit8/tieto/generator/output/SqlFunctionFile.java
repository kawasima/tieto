package net.unit8.tieto.generator.output;

import net.unit8.tieto.generator.ai.GeneratedFunction;
import net.unit8.tieto.generator.parser.GeneratorException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The committed {@code <repository>.sql} file: a header of comments plus a set of tieto-owned
 * function blocks, each delimited by machine-readable comments:
 *
 * <pre>{@code
 * -- tieto:begin order_repository_find_by_id_v1
 * CREATE OR REPLACE FUNCTION order_repository_find_by_id_v1(...) ... $$ ... $$;
 * -- tieto:end order_repository_find_by_id_v1
 * }</pre>
 *
 * <p>This file is the single artifact under acceptance: the generator reads it to decide what
 * already exists, merges regenerated blocks into it, verifies it, and the Repository tests load it.
 * A regenerated function replaces only its own block, every other block is kept, and blocks are
 * rendered in a stable name-sorted order, so a partial regeneration produces a diff limited to the
 * changed function(s) (which also keeps a Flyway repeatable migration's checksum stable).</p>
 *
 * <p>The format is strict, because the generator must never drop content it cannot account for.
 * Only comment and blank lines may precede the first block, and only blank lines may sit between or
 * after blocks; every block must be closed by its own {@code -- tieto:end <name>} and every name
 * must be unique. A file that breaks any of these rules — including one with no markers at all,
 * written by hand — is refused with every problem listed, and never rewritten. A block holds only
 * its function, its spec helper and tieto's ownership comment ({@code verify} rejects anything else,
 * such as a {@code GRANT}, which belongs in your own migrations); a note can be an SQL comment inside
 * the block.</p>
 *
 * <p>Parsing keys only on the delimiter comment lines and ends a block on its own end marker, so an
 * ordinary dollar-quoted body is irrelevant (the one caveat: a body line that is itself exactly this
 * block's end marker would end it early). CRLF line endings are tolerated. A
 * {@code <name>_spec_to_sql} helper lives inside its owner's block.</p>
 */
public final class SqlFunctionFile {

    static final String BEGIN_PREFIX = "-- tieto:begin ";
    static final String END_PREFIX = "-- tieto:end ";

    private static final Pattern BEGIN = Pattern.compile("^-- tieto:begin (\\S+)\\s*$");
    private static final Pattern END = Pattern.compile("^-- tieto:end (\\S+)\\s*$");

    private final String header;                 // comment lines before the first block (no trailing blanks)
    private final Map<String, String> blocks;    // name -> SQL body (no delimiters)

    private SqlFunctionFile(String header, Map<String, String> blocks) {
        this.header = header;
        this.blocks = blocks;
    }

    /** A fresh file with the given header and no blocks. */
    public static SqlFunctionFile fresh(String header) {
        return new SqlFunctionFile(header.stripTrailing(), new TreeMap<>());
    }

    /**
     * Reads the committed file, or starts a fresh one (with a provenance header) when it does not
     * exist yet.
     *
     * @throws GeneratorException if the existing file is not in the strict format (see the class doc)
     */
    public static SqlFunctionFile load(Path file, String repositoryName, String provenance) {
        if (!Files.exists(file)) {
            return fresh(header(repositoryName, provenance));
        }
        try {
            return parse(Files.readString(file), file.toString());
        } catch (IOException e) {
            throw new GeneratorException("Failed to read " + file + ": " + e.getMessage(), e);
        }
    }

    /** {@link #parse(String, String)} with a generic source name. */
    static SqlFunctionFile parse(String content) {
        return parse(content, "SQL file");
    }

    /**
     * Parses an existing file in the strict format.
     *
     * @throws GeneratorException listing every line that breaks the format
     */
    public static SqlFunctionFile parse(String content, String source) {
        String[] lines = content.split("\r?\n", -1);
        Map<String, String> blocks = new TreeMap<>();
        StringBuilder header = new StringBuilder();
        List<String> problems = new ArrayList<>();
        boolean sawBlock = false;
        int i = 0;
        while (i < lines.length) {
            String line = lines[i];
            Matcher begin = BEGIN.matcher(line);
            if (begin.matches()) {
                sawBlock = true;
                String name = begin.group(1);
                int beginLine = i + 1;
                StringBuilder body = new StringBuilder();
                i++;
                // Terminate on this block's OWN end marker so an unrelated `-- tieto:end x` line
                // inside a body cannot truncate the block.
                while (i < lines.length && !isEndOf(lines[i], name)) {
                    if (BEGIN.matcher(lines[i]).matches()) {
                        break;   // a new block starts before this one ended
                    }
                    body.append(lines[i]).append('\n');
                    i++;
                }
                if (i >= lines.length || !isEndOf(lines[i], name)) {
                    problems.add("line " + beginLine + ": block " + name
                            + " is not closed by '" + END_PREFIX + name + "'");
                    continue;   // re-examine the line that stopped the scan (a begin marker, or EOF)
                }
                i++;   // consume the matching end marker
                if (blocks.containsKey(name)) {
                    problems.add("line " + beginLine + ": block " + name + " appears more than once");
                }
                blocks.put(name, body.toString().strip());
                continue;
            }
            if (END.matcher(line).matches()) {
                problems.add("line " + (i + 1) + ": '" + line.strip() + "' has no matching begin marker");
            } else if (!line.isBlank()) {
                boolean comment = line.stripLeading().startsWith("--");
                if (sawBlock) {
                    problems.add("line " + (i + 1) + ": content outside any tieto block: "
                            + preview(line));
                } else if (!comment) {
                    problems.add("line " + (i + 1) + ": SQL before the first tieto block: "
                            + preview(line));
                } else {
                    header.append(line).append('\n');
                }
            } else if (!sawBlock) {
                header.append('\n');
            }
            i++;
        }
        if (!problems.isEmpty()) {
            throw new GeneratorException(source + " is not in the format tieto-generator manages,"
                    + " so it is left unchanged:\n  " + String.join("\n  ", problems)
                    + "\nEvery function must sit in its own '" + BEGIN_PREFIX + "<name>' … '"
                    + END_PREFIX + "<name>' block, with only comments before the first block and"
                    + " only blank lines outside the blocks. Put a GRANT or any other statement in"
                    + " your own migrations, and a note as an SQL comment inside the function's"
                    + " block. A file written before the markers existed needs each function wrapped"
                    + " in its block once.");
        }
        return new SqlFunctionFile(header.toString().stripTrailing(), blocks);
    }

    private static boolean isEndOf(String line, String name) {
        Matcher end = END.matcher(line);
        return end.matches() && end.group(1).equals(name);
    }

    private static String preview(String line) {
        String s = line.strip();
        return s.length() > 60 ? s.substring(0, 60) + "…" : s;
    }

    /** Whether a block of this name exists. */
    public boolean has(String name) {
        return blocks.containsKey(name);
    }

    /** The blocks, name-sorted: name to SQL body (without delimiters). */
    public Map<String, String> blocks() {
        return Collections.unmodifiableMap(blocks);
    }

    /** Adds or replaces the block for each generated function, keyed by its function name. */
    public void putAll(List<GeneratedFunction> functions) {
        for (GeneratedFunction func : functions) {
            blocks.put(func.functionName(), terminate(func.sqlBody()));
        }
    }

    /** Writes {@link #render()} to the file atomically, creating its directory if needed. */
    public void save(Path file) {
        AtomicFiles.write(file, render());
    }

    /**
     * The file's text: the header followed by every block in name-sorted order, each wrapped in
     * delimiters. This exact text is what {@code generate} verifies and then saves.
     */
    public String render() {
        StringBuilder sb = new StringBuilder();
        if (!header.isEmpty()) {
            sb.append(header).append("\n\n");
        }
        boolean first = true;
        for (Map.Entry<String, String> block : blocks.entrySet()) {   // TreeMap => sorted by name
            if (!first) {
                sb.append('\n');
            }
            sb.append(BEGIN_PREFIX).append(block.getKey()).append('\n')
                    .append(block.getValue()).append('\n')
                    .append(END_PREFIX).append(block.getKey()).append('\n');
            first = false;
        }
        return sb.toString();
    }

    static String header(String repositoryName, String provenance) {
        return "-- Generated by tieto-generator\n"
                + "-- Source: " + commentValue(repositoryName) + "\n"
                + "-- Generator: " + commentValue(provenance);
    }

    /**
     * Flattens a value interpolated into a single-line {@code -- } comment: CR/LF are replaced with
     * spaces so the value cannot break out of the comment and inject a bare SQL line into the file.
     */
    private static String commentValue(String value) {
        return value == null ? "" : value.replaceAll("[\\r\\n]+", " ");
    }

    /** Trims surrounding whitespace and ensures the SQL ends with a single {@code ;}. */
    private static String terminate(String sqlBody) {
        String trimmed = sqlBody.strip();
        return trimmed.endsWith(";") ? trimmed : trimmed + ";";
    }
}
