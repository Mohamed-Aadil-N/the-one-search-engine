package com.searchengine.cache;

import com.searchengine.storage.ArchivedEntry;
import com.searchengine.storage.StorageService;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ArchiveManifest {
    private static final Pattern INT_FIELD = Pattern.compile("\"docId\"\\s*:\\s*(\\d+)");
    private static final Pattern STR_FIELD_TEMPLATE = Pattern.compile("\"<%s>\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");

    private final StorageService storage;
    private final Map<Integer, ArchivedEntry> entries = new ConcurrentHashMap<>();

    public ArchiveManifest(StorageService storage) {
        this.storage = storage;
    }

    public void recordEviction(int docId, String title, String sourcePath, Set<String> terms) {
        String snapId = String.valueOf(Instant.now().toEpochMilli());
        entries.put(docId, new ArchivedEntry(docId, title, sourcePath, snapId, Set.copyOf(terms)));
    }

    public void removeRestored(int docId) {
        entries.remove(docId);
    }

    public synchronized int loadFromStorage() throws IOException {
        if (storage == null) return 0;

        String json = storage.readManifestJson().orElse(null);
        if (json == null || json.isBlank()) {
            byte[] raw = storage.readLatestGzipSnapshot().orElse(null);
            if (raw != null && raw.length > 0) {
                json = new String(raw, StandardCharsets.UTF_8);
            }
        }
        if (json == null || json.isBlank()) return 0;

        List<ArchivedEntry> loaded = parseEntriesJson(json.trim());
        entries.clear();
        for (ArchivedEntry entry : loaded) {
            entries.put(entry.docId(), entry);
        }
        return loaded.size();
    }

    public List<ArchivedEntry> searchArchived(List<String> queryTerms, String mode) {
        if (entries.isEmpty() || queryTerms.isEmpty()) return List.of();
        boolean isAnd = "and".equalsIgnoreCase(mode);
        List<ArchivedEntry> matches = new ArrayList<>();

        for (ArchivedEntry entry : entries.values()) {
            Set<String> docTerms = entry.terms();
            boolean hit = isAnd
                    ? docTerms.containsAll(queryTerms)
                    : queryTerms.stream().anyMatch(docTerms::contains);
            if (hit) {
                matches.add(entry);
            }
        }
        return matches;
    }

    public void flushSnapshot() throws IOException {
        if (storage == null || entries.isEmpty()) return;
        String snapId = String.valueOf(Instant.now().toEpochMilli());
        String json = toJson();
        storage.writeGzipSnapshot(snapId, json.getBytes(StandardCharsets.UTF_8));
        storage.writeManifestJson(json);
    }

    public String toJson() {
        List<ArchivedEntry> list = new ArrayList<>(entries.values());
        StringBuilder sb = new StringBuilder();
        sb.append("[");
        for (int i = 0; i < list.size(); i++) {
            ArchivedEntry e = list.get(i);
            if (i > 0) sb.append(",");
            sb.append("{")
              .append("\"docId\":").append(e.docId()).append(",")
              .append("\"title\":\"").append(escape(e.title())).append("\",")
              .append("\"sourcePath\":\"").append(escape(e.sourcePath())).append("\",")
              .append("\"snapshotId\":\"").append(escape(e.snapshotId())).append("\",")
              .append("\"terms\":[");

            List<String> termsList = new ArrayList<>(e.terms());
            for (int t = 0; t < termsList.size(); t++) {
                if (t > 0) sb.append(",");
                sb.append("\"").append(escape(termsList.get(t))).append("\"");
            }
            sb.append("]}");
        }
        sb.append("]");
        return sb.toString();
    }

    public Map<Integer, ArchivedEntry> snapshotView() {
        return new LinkedHashMap<>(entries);
    }

    private static List<ArchivedEntry> parseEntriesJson(String json) {
        if (!json.startsWith("[") || !json.endsWith("]")) return List.of();
        String inner = json.substring(1, json.length() - 1).trim();
        if (inner.isEmpty()) return List.of();

        List<String> objects = splitTopLevelObjects(inner);
        List<ArchivedEntry> result = new ArrayList<>(objects.size());

        for (String obj : objects) {
            Matcher idMatcher = INT_FIELD.matcher(obj);
            if (!idMatcher.find()) continue;
            int docId = Integer.parseInt(idMatcher.group(1));

            String title = extractStringField(obj, "title");
            String sourcePath = extractStringField(obj, "sourcePath");
            String snapshotId = extractStringField(obj, "snapshotId");
            Set<String> terms = extractTermsArray(obj);

            result.add(new ArchivedEntry(docId, title, sourcePath, snapshotId, terms));
        }
        return result;
    }

    private static List<String> splitTopLevelObjects(String inner) {
        List<String> objects = new ArrayList<>();
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        int start = -1;

        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\' && inString) {
                escaped = true;
                continue;
            }
            if (c == '"') {
                inString = !inString;
                continue;
            }
            if (inString) continue;

            if (c == '{') {
                if (depth == 0) start = i;
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0 && start >= 0) {
                    objects.add(inner.substring(start, i + 1));
                    start = -1;
                }
            }
        }
        return objects;
    }

    private static String extractStringField(String obj, String field) {
        Pattern p = Pattern.compile(STR_FIELD_TEMPLATE.pattern().replace("<%s>", Pattern.quote(field)));
        Matcher m = p.matcher(obj);
        return m.find() ? unescape(m.group(1)) : "";
    }

    private static Set<String> extractTermsArray(String obj) {
        Pattern arrPattern = Pattern.compile("\"terms\"\\s*:\\s*\\[(.*?)\\]", Pattern.DOTALL);
        Matcher arrMatcher = arrPattern.matcher(obj);
        if (!arrMatcher.find()) return Set.of();

        String body = arrMatcher.group(1).trim();
        if (body.isEmpty()) return Set.of();

        Set<String> terms = new LinkedHashSet<>();
        Matcher itemMatcher = Pattern.compile("\"((?:\\\\.|[^\"\\\\])*)\"").matcher(body);
        while (itemMatcher.find()) {
            String term = unescape(itemMatcher.group(1)).trim().toLowerCase();
            if (!term.isEmpty()) {
                terms.add(term);
            }
        }
        return Set.copyOf(terms);
    }

    private static String escape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }

    private static String unescape(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char next = s.charAt(++i);
                switch (next) {
                    case '\\' -> out.append('\\');
                    case '"' -> out.append('"');
                    case 'n' -> out.append('\n');
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    default -> out.append(next);
                }
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }
}