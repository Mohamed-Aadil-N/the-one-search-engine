package com.searchengine.cache;

import com.searchengine.storage.ArchivedEntry;
import com.searchengine.storage.StorageService;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class ArchiveManifest {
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
              .append("\"snapshotId\":\"").append(escape(e.snapshotId())).append("\"")
              .append("}");
        }
        sb.append("]");
        return sb.toString();
    }

    public Map<Integer, ArchivedEntry> snapshotView() {
        return new LinkedHashMap<>(entries);
    }

    private static String escape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }
}
