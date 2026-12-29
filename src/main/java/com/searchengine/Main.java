package com.searchengine;

import com.searchengine.api.SearchServer;
import com.searchengine.cache.ArchiveManifest;
import com.searchengine.cache.TwoQueueCache;
import com.searchengine.crawler.PageCrawler;
import com.searchengine.crawler.UrlFrontier;
import com.searchengine.index.InvertedIndex;
import com.searchengine.model.Document;
import com.searchengine.query.QueryEngine;
import com.searchengine.query.SearchResult;
import com.searchengine.storage.LocalSnapshotStorage;
import com.searchengine.storage.R2SnapshotStorage;
import com.searchengine.storage.StorageService;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public class Main {
    private static final long DEFAULT_CACHE_BYTES = 4L * 1024L * 1024L; // 4 MB

    public static void main(String[] args) throws IOException {
        InvertedIndex index = new InvertedIndex();

        StorageService storage = resolveStorage();

        ArchiveManifest archiveManifest = new ArchiveManifest(storage);
        try {
            int restored = archiveManifest.loadFromStorage();
            if (restored > 0) {
                System.out.println("Loaded " + restored + " archived entries from manifest.");
            }
        } catch (IOException e) {
            System.err.println("Manifest load skipped: " + e.getMessage());
        }

        long cacheBudgetBytes = resolveCacheBudgetBytes();
        TwoQueueCache<Document> docCache = new TwoQueueCache<>(
                32,                 // maxProbation (A1in)
                64,                 // maxProtected (Am)
                128,                // maxGhost (A1out)
                cacheBudgetBytes,   // byte budget
                Main::estimateDocBytes
        );

        docCache.setEvictionListener(docId -> {
            Document evicted = index.evictDocument(docId);
            if (evicted != null) {
                Set<String> terms = new HashSet<>(index.tokenize(evicted.getContent()));
                archiveManifest.recordEviction(
                        evicted.getDocId(),
                        evicted.getTitle(),
                        evicted.getSourcePath(),
                        terms
                );
            }
        });

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                archiveManifest.flushSnapshot();
            } catch (IOException e) {
                System.err.println("Snapshot flush failed on shutdown: " + e.getMessage());
            }
        }, "snapshot-flusher"));

        Path docsDir = Paths.get("sample-docs");
        int docId = 1;
        if (Files.isDirectory(docsDir)) {
            List<Path> files = Files.list(docsDir)
                    .filter(p -> {
                        String s = p.toString().toLowerCase(Locale.ROOT);
                        return s.endsWith(".txt") || s.endsWith(".md");
                    })
                    .sorted()
                    .toList();

            for (Path file : files) {
                String content = Files.readString(file);
                String title = file.getFileName().toString();
                int assignedId = docId++;
                index.addDocument(assignedId, title, file.toString(), content);
                archiveManifest.removeRestored(assignedId);
                Document stored = index.getDocument(assignedId);
                if (stored != null) {
                    docCache.put(assignedId, stored);
                }
            }
        }

        System.out.println("Indexed " + (docId - 1) + " documents.");
        System.out.println("Postings for 'index': " + index.getPostings("index"));
        System.out.println("OR search ('index trie'): " + index.searchOr("index trie"));
        System.out.println("AND search ('index bm25'): " + index.searchAnd("index bm25"));

        for (int id : index.searchAnd("index bm25")) {
            Document doc = index.getDocument(id);
            if (doc != null) {
                System.out.println("Matched doc -> " + doc.getTitle() + " (length=" + doc.getLength() + ")");
            }
        }

        QueryEngine queryEngine = new QueryEngine(index);
        System.out.println("\n--- Ranked OR Search ('index trie') ---");
        List<SearchResult> rankedOr = queryEngine.searchOr("index trie");
        for (int i = 0; i < rankedOr.size(); i++) {
            System.out.println((i + 1) + ". " + rankedOr.get(i));
        }

        UrlFrontier frontier = new UrlFrontier();
        PageCrawler crawler = new PageCrawler(frontier, index, 5, "https://example.com");
        int crawledPages = crawler.crawl("https://example.com");

        for (int id = 1; id < docId + crawledPages; id++) {
            Document doc = index.getDocument(id);
            if (doc != null) {
                archiveManifest.removeRestored(id);
                docCache.put(id, doc);
            }
        }

        try {
            archiveManifest.flushSnapshot();
        } catch (IOException e) {
            System.err.println("Snapshot flush failed after crawl: " + e.getMessage());
        }

        System.out.println("\nCrawled pages added: " + crawledPages + " (seen URLs: " + frontier.getSeenCount() + ")");
        System.out.println("Cache bytes: " + docCache.getCurrentBytes() + " / " + cacheBudgetBytes);
        List<SearchResult> webResults = queryEngine.searchOr("example domain");
        for (int i = 0; i < webResults.size(); i++) {
            System.out.println((i + 1) + ". " + webResults.get(i));
        }

        int port = resolvePort();
        SearchServer server = new SearchServer(port, index, queryEngine, archiveManifest, docCache);
        server.start();
    }

    private static int resolvePort() {
        String env = System.getenv("PORT");
        if (env == null || env.isBlank()) return 8080;
        try {
            return Integer.parseInt(env.trim());
        } catch (NumberFormatException ignored) {
            return 8080;
        }
    }

    private static StorageService resolveStorage() throws IOException {
        String backend = System.getenv("STORAGE_BACKEND");
        if ("r2".equalsIgnoreCase(backend)) {
            Optional<R2SnapshotStorage> r2 = R2SnapshotStorage.fromEnv();
            if (r2.isPresent()) {
                System.out.println("Storage backend: Cloudflare R2 (" + System.getenv("R2_BUCKET") + ")");
                return r2.get();
            }
            System.err.println("STORAGE_BACKEND=r2 set, but R2_* env vars are incomplete; falling back to local.");
        }
        System.out.println("Storage backend: local snapshots/");
        return new LocalSnapshotStorage(Paths.get("snapshots"));
    }

    private static long resolveCacheBudgetBytes() {
        String env = System.getenv("THE_ONE_CACHE_BYTES");
        if (env == null || env.isBlank()) {
            return DEFAULT_CACHE_BYTES;
        }
        try {
            return Math.max(1024L, Long.parseLong(env.trim()));
        } catch (NumberFormatException ignored) {
            return DEFAULT_CACHE_BYTES;
        }
    }

    private static long estimateDocBytes(Document doc) {
        if (doc == null) return 64L;
        int titleLen = doc.getTitle() != null ? doc.getTitle().getBytes(StandardCharsets.UTF_8).length : 0;
        int pathLen = doc.getSourcePath() != null ? doc.getSourcePath().getBytes(StandardCharsets.UTF_8).length : 0;
        int contentLen = doc.getContent() != null ? doc.getContent().getBytes(StandardCharsets.UTF_8).length : 0;
        return 128L + titleLen + pathLen + contentLen;
    }
}
