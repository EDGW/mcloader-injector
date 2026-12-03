package com.kako.chan.mcloader.injector.agent;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

/** Sole parser and validator for agent arguments, multi-source definitions, and runtime settings. */
final class RuleTable {
    static final int DEFAULT_CONNECT_TIMEOUT_MS = 10_000;
    static final int DEFAULT_READ_TIMEOUT_MS = 30_000;

    private static final String TABLE = "mcloader.injector.table";
    private static final String RULE = "mcloader.injector.rule";
    private static final String SOURCES = "mcloader.injector.sources";
    private static final String SOURCE = "mcloader.injector.source";
    private static final String CONNECT_TIMEOUT = "mcloader.injector.connectTimeout";
    private static final String READ_TIMEOUT = "mcloader.injector.readTimeout";
    private static final String TEMP_DIR = "mcloader.injector.tempDir";
    private static final String EVENTS = "mcloader.injector.events";

    static final class SourceEntry {
        final String id;
        final boolean original;
        final String[] from;
        final String[] to;

        private SourceEntry(String id, boolean original, String[] from, String[] to) {
            this.id = id;
            this.original = original;
            this.from = from;
            this.to = to;
        }

        static SourceEntry original(String id) {
            return new SourceEntry(id, true, new String[0], new String[0]);
        }

        static SourceEntry mapped(String id, String[] from, String[] to) {
            return new SourceEntry(id, false, from, to);
        }
    }

    final boolean multiSource;
    final List<SourceEntry> sources;
    final String[] from;
    final String[] to;
    final int connectTimeoutMs;
    final int readTimeoutMs;
    final Path tempDir;
    final boolean eventsStderr;

    private RuleTable(
            boolean multiSource,
            List<SourceEntry> sources,
            int connectTimeoutMs,
            int readTimeoutMs,
            Path tempDir,
            boolean eventsStderr) {
        this.multiSource = multiSource;
        this.sources = Collections.unmodifiableList(new ArrayList<>(sources));
        if (!multiSource && sources.size() == 1) {
            this.from = sources.get(0).from;
            this.to = sources.get(0).to;
        } else {
            this.from = new String[0];
            this.to = new String[0];
        }
        this.connectTimeoutMs = connectTimeoutMs;
        this.readTimeoutMs = readTimeoutMs;
        this.tempDir = tempDir;
        this.eventsStderr = eventsStderr;
    }

    static RuleTable parse(String agentArgs, Properties properties) {
        int connectTimeoutMs = parseNonNegativeInt(properties, CONNECT_TIMEOUT, DEFAULT_CONNECT_TIMEOUT_MS);
        int readTimeoutMs = parseNonNegativeInt(properties, READ_TIMEOUT, DEFAULT_READ_TIMEOUT_MS);
        Path tempDir = parseTempDir(properties, TEMP_DIR);
        boolean eventsStderr = parseEvents(properties, EVENTS);

        List<String> legacyKeys = new ArrayList<>();
        List<String> multiKeys = new ArrayList<>();
        for (String key : properties.stringPropertyNames()) {
            if (key.equals(TABLE) || key.equals(RULE) || key.startsWith(RULE + ".")) {
                legacyKeys.add(key);
            } else if (key.equals(SOURCES) || key.equals(SOURCE) || key.startsWith(SOURCE + ".")) {
                multiKeys.add(key);
            }
        }

        if (!multiKeys.isEmpty()) {
            if (!legacyKeys.isEmpty()) {
                throw new IllegalArgumentException(
                        "Cannot mix mcloader.injector.sources/source.* with mcloader.injector.table/rule*");
            }
            List<SourceEntry> entries = parseMultiSources(properties, multiKeys);
            return new RuleTable(true, entries, connectTimeoutMs, readTimeoutMs, tempDir, eventsStderr);
        }

        legacyKeys.sort(String::compareTo);
        List<String> values = new ArrayList<>();
        if (legacyKeys.isEmpty()) {
            if (agentArgs == null) throw new IllegalArgumentException("No forwarding rules supplied");
            values.add(agentArgs);
        } else {
            for (String key : legacyKeys) values.add(properties.getProperty(key));
        }
        SourceEntry single = parseMappedSource("default", values);
        return new RuleTable(
                false, Collections.singletonList(single), connectTimeoutMs, readTimeoutMs, tempDir, eventsStderr);
    }

    String[] sourceIds() {
        String[] ids = new String[sources.size()];
        for (int i = 0; i < sources.size(); i++) ids[i] = sources.get(i).id;
        return ids;
    }

    boolean[] originalFlags() {
        boolean[] flags = new boolean[sources.size()];
        for (int i = 0; i < sources.size(); i++) flags[i] = sources.get(i).original;
        return flags;
    }

    String[][] fromTables() {
        String[][] tables = new String[sources.size()][];
        for (int i = 0; i < sources.size(); i++) tables[i] = sources.get(i).from;
        return tables;
    }

    String[][] toTables() {
        String[][] tables = new String[sources.size()][];
        for (int i = 0; i < sources.size(); i++) tables[i] = sources.get(i).to;
        return tables;
    }

    String initSummary() {
        if (!multiSource) {
            return "initialized with " + from.length + " forwarding rules";
        }
        StringBuilder summary = new StringBuilder("initialized with ")
                .append(sources.size())
                .append(" sources (");
        for (int i = 0; i < sources.size(); i++) {
            if (i > 0) summary.append(", ");
            SourceEntry entry = sources.get(i);
            summary.append(entry.id).append(": ");
            if (entry.original) {
                summary.append("original");
            } else {
                summary.append(entry.from.length).append(" rules");
            }
        }
        return summary.append(')').toString();
    }

    private static List<SourceEntry> parseMultiSources(Properties properties, List<String> multiKeys) {
        String rawSources = properties.getProperty(SOURCES);
        if (rawSources == null) {
            throw new IllegalArgumentException(
                    "mcloader.injector.sources is required when mcloader.injector.source.* is specified");
        }
        if (properties.getProperty(SOURCE) != null) {
            throw new IllegalArgumentException("mcloader.injector.source requires a .<id> suffix");
        }
        String[] tokens = rawSources.split(",", -1);
        List<String> orderedIds = new ArrayList<>(tokens.length);
        Set<String> seenIds = new HashSet<>();
        for (String token : tokens) {
            String id = token.trim();
            validateSourceId(id);
            if (!seenIds.add(id)) {
                throw new IllegalArgumentException("Duplicate source id: " + id);
            }
            orderedIds.add(id);
        }
        String sourcePrefix = SOURCE + ".";
        for (String key : multiKeys) {
            if (key.startsWith(sourcePrefix)) {
                String propId = key.substring(sourcePrefix.length());
                if (!seenIds.contains(propId)) {
                    throw new IllegalArgumentException(
                            "Source property not listed in mcloader.injector.sources: " + key);
                }
            }
        }
        List<SourceEntry> entries = new ArrayList<>(orderedIds.size());
        for (String id : orderedIds) {
            String spec = properties.getProperty(sourcePrefix + id);
            if (spec == null) {
                throw new IllegalArgumentException("Missing source definition: " + sourcePrefix + id);
            }
            if ("original".equals(spec.trim())) {
                entries.add(SourceEntry.original(id));
            } else {
                entries.add(parseMappedSource(id, Collections.singletonList(spec)));
            }
        }
        return entries;
    }

    private static SourceEntry parseMappedSource(String id, List<String> values) {
        List<String[]> rules = new ArrayList<>();
        Set<String> seenPrefixes = new HashSet<>();
        for (String value : values) {
            for (String entry : value.split("\\|", -1)) {
                int separator = entry.indexOf("=>");
                if (separator < 0) throw new IllegalArgumentException("Expected from=>to rule: " + entry);
                String source = entry.substring(0, separator).trim();
                String target = entry.substring(separator + 2).trim();
                validateUrlPrefix(source);
                validateUrlPrefix(target);
                if (!seenPrefixes.add(source)) {
                    throw new IllegalArgumentException("Duplicate rule prefix: " + source);
                }
                rules.add(new String[] {source, target});
            }
        }
        rules.sort(Comparator.<String[]>comparingInt(rule -> rule[0].length()).reversed()
                .thenComparing(rule -> rule[0]));
        String[] from = new String[rules.size()];
        String[] to = new String[rules.size()];
        for (int i = 0; i < rules.size(); i++) {
            from[i] = rules.get(i)[0];
            to[i] = rules.get(i)[1];
        }
        return SourceEntry.mapped(id, from, to);
    }

    private static void validateSourceId(String id) {
        if (id.isEmpty()) {
            throw new IllegalArgumentException("Empty source id in mcloader.injector.sources");
        }
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            boolean valid = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '.'
                    || c == '_'
                    || c == '-';
            if (!valid) {
                throw new IllegalArgumentException("Invalid source id: " + id);
            }
        }
    }

    private static void validateUrlPrefix(String value) {
        try {
            URI uri = new URI(value);
            if ((!"http".equals(uri.getScheme()) && !"https".equals(uri.getScheme())) || uri.getHost() == null) {
                throw new IllegalArgumentException("Rule prefix must be an absolute HTTP(S) URL: " + value);
            }
        } catch (URISyntaxException error) {
            throw new IllegalArgumentException("Invalid rule URL: " + value, error);
        }
    }

    private static int parseNonNegativeInt(Properties properties, String key, int defaultValue) {
        String raw = properties.getProperty(key);
        if (raw == null) return defaultValue;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException(key + " must be a non-negative integer");
        }
        final int parsed;
        try {
            parsed = Integer.parseInt(trimmed);
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException(key + " must be a non-negative integer: " + raw, error);
        }
        if (parsed < 0) {
            throw new IllegalArgumentException(key + " must be >= 0: " + parsed);
        }
        return parsed;
    }

    private static Path parseTempDir(Properties properties, String key) {
        String raw = properties.getProperty(key);
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException(key + " must not be blank");
        }
        Path path = Paths.get(trimmed);
        if (Files.exists(path) && !Files.isDirectory(path)) {
            throw new IllegalArgumentException(key + " is not a directory: " + trimmed);
        }
        return path;
    }

    private static boolean parseEvents(Properties properties, String key) {
        String raw = properties.getProperty(key);
        if (raw == null) return false;
        switch (raw.trim()) {
            case "none":
                return false;
            case "stderr":
                return true;
            default:
                throw new IllegalArgumentException(key + " must be none or stderr");
        }
    }
}
