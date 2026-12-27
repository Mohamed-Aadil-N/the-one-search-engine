package com.searchengine.api;

import com.searchengine.cache.ArchiveManifest;
import com.searchengine.crawler.PageCrawler;
import com.searchengine.crawler.UrlFrontier;
import com.searchengine.crawler.UrlNormalizer;
import com.searchengine.index.InvertedIndex;
import com.searchengine.model.Document;
import com.searchengine.query.QueryEngine;
import com.searchengine.query.SearchResult;
import com.searchengine.storage.ArchivedEntry;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class SearchServer {

    private static final Path DOCS_ROOT = Paths.get("sample-docs").toAbsolutePath().normalize();
    private static final Pattern DOC_ID_JSON = Pattern.compile("\"docId\"\\s*:\\s*(\\d+)");
    private static final Pattern SOURCE_PATH_JSON = Pattern.compile("\"sourcePath\"\\s*:\\s*\"([^\"]+)\"");

    private final InvertedIndex index;
    private final QueryEngine queryEngine;
    private final ArchiveManifest archiveManifest;
    private final HttpServer server;
    private final AtomicInteger fallbackDocIdSeq = new AtomicInteger(10_000);

    public SearchServer(int port, InvertedIndex index, QueryEngine queryEngine) throws IOException {
        this(port, index, queryEngine, null);
    }

    public SearchServer(int port,
                        InvertedIndex index,
                        QueryEngine queryEngine,
                        ArchiveManifest archiveManifest) throws IOException {
        this.index = index;
        this.queryEngine = queryEngine;
        this.archiveManifest = archiveManifest;
        this.server = HttpServer.create(new InetSocketAddress(port), 0);

        server.createContext("/health", this::handleHealth);
        server.createContext("/search", this::handleSearch);
        server.createContext("/crawl", this::handleCrawl);
        server.createContext("/reindex", this::handleReindex);

        server.setExecutor(Executors.newCachedThreadPool());
    }

    public void start() {
        server.start();
        System.out.println("The One API listening on http://localhost:" + server.getAddress().getPort());
    }

    public void stop(int delaySeconds) {
        server.stop(delaySeconds);
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        if (handleCorsPreflight(exchange)) return;
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
            return;
        }
        int docCount = index.getDocumentCount();
        String json = "{\"status\":\"ok\",\"engine\":\"The One\",\"documents\":" + docCount + "}";
        sendJson(exchange, 200, json);
    }

    private void handleSearch(HttpExchange exchange) throws IOException {
        if (handleCorsPreflight(exchange)) return;
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
            return;
        }

        Map<String, String> params = parseQuery(exchange.getRequestURI().getRawQuery());
        String q = params.getOrDefault("q", "").trim();
        String mode = params.getOrDefault("mode", "or").toLowerCase();

        if (q.isEmpty()) {
            sendJson(exchange, 400, "{\"error\":\"Missing query parameter 'q'\"}");
            return;
        }

        List<SearchResult> results = "and".equals(mode)
                ? queryEngine.searchAnd(q)
                : queryEngine.searchOr(q);

        List<ArchivedEntry> archived = List.of();
        if (archiveManifest != null) {
            List<String> tokens = index.tokenize(q).stream()
                    .map(String::toLowerCase)
                    .collect(java.util.stream.Collectors.collectingAndThen(
                            java.util.stream.Collectors.toCollection(LinkedHashSet::new),
                            List::copyOf
                    ));
            archived = archiveManifest.searchArchived(tokens, mode);
        }

        StringBuilder sb = new StringBuilder();
        sb.append("{\"query\":\"").append(escapeJson(q)).append("\",");
        sb.append("\"mode\":\"").append(escapeJson(mode)).append("\",");
        sb.append("\"count\":").append(results.size()).append(",");
        sb.append("\"results\":[");

        for (int i = 0; i < results.size(); i++) {
            SearchResult r = results.get(i);
            Document doc = r.getDocument();
            if (i > 0) sb.append(",");
            sb.append("{")
              .append("\"docId\":").append(doc.getDocId()).append(",")
              .append("\"title\":\"").append(escapeJson(doc.getTitle())).append("\",")
              .append("\"sourcePath\":\"").append(escapeJson(doc.getSourcePath())).append("\",")
              .append("\"score\":").append(r.getScore())
              .append("}");
        }
        sb.append("],");
        sb.append("\"archivedCount\":").append(archived.size()).append(",");
        sb.append("\"archived\":[");

        for (int i = 0; i < archived.size(); i++) {
            ArchivedEntry entry = archived.get(i);
            if (i > 0) sb.append(",");
            sb.append("{")
              .append("\"docId\":").append(entry.docId()).append(",")
              .append("\"title\":\"").append(escapeJson(entry.title())).append("\",")
              .append("\"sourcePath\":\"").append(escapeJson(entry.sourcePath())).append("\",")
              .append("\"snapshotId\":\"").append(escapeJson(entry.snapshotId())).append("\"")
              .append("}");
        }
        sb.append("]}");

        sendJson(exchange, 200, sb.toString());
    }

    private void handleCrawl(HttpExchange exchange) throws IOException {
        if (handleCorsPreflight(exchange)) return;
        String method = exchange.getRequestMethod();
        if (!"GET".equalsIgnoreCase(method) && !"POST".equalsIgnoreCase(method)) {
            sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
            return;
        }

        Map<String, String> params = parseQuery(exchange.getRequestURI().getRawQuery());
        String rawUrl = params.getOrDefault("url", "").trim();
        String rawPrefix = params.getOrDefault("prefix", rawUrl).trim();

        String normalizedUrl = UrlNormalizer.normalize(rawUrl);
        if (normalizedUrl == null) {
            sendJson(exchange, 400, "{\"error\":\"Provide a valid http/https 'url' query parameter\"}");
            return;
        }

        String normalizedPrefix = rawPrefix.isEmpty()
                ? normalizedUrl
                : UrlNormalizer.normalize(rawPrefix);
        if (normalizedPrefix == null) {
            sendJson(exchange, 400, "{\"error\":\"Provide a valid http/https 'prefix' query parameter\"}");
            return;
        }

        int maxPages = 5;
        if (params.containsKey("maxPages")) {
            try {
                maxPages = Integer.parseInt(params.get("maxPages").trim());
                if (maxPages < 1 || maxPages > 25) {
                    sendJson(exchange, 400, "{\"error\":\"maxPages must be between 1 and 25\"}");
                    return;
                }
            } catch (NumberFormatException e) {
                sendJson(exchange, 400, "{\"error\":\"maxPages must be an integer between 1 and 25\"}");
                return;
            }
        }

        int added;
        int seenCount;
        synchronized (index) {
            UrlFrontier frontier = new UrlFrontier();
            PageCrawler crawler = new PageCrawler(frontier, index, maxPages, normalizedPrefix);
            added = crawler.crawl(normalizedUrl);
            seenCount = frontier.getSeenCount();
        }

        if (archiveManifest != null) {
            try {
                archiveManifest.flushSnapshot();
            } catch (IOException ignored) {
            }
        }

        String json = "{"
                + "\"seedUrl\":\"" + escapeJson(normalizedUrl) + "\","
                + "\"prefix\":\"" + escapeJson(normalizedPrefix) + "\","
                + "\"maxPages\":" + maxPages + ","
                + "\"pagesAdded\":" + added + ","
                + "\"seenUrls\":" + seenCount + ","
                + "\"totalDocuments\":" + index.getDocumentCount()
                + "}";
        sendJson(exchange, 200, json);
    }

    private void handleReindex(HttpExchange exchange) throws IOException {
        if (handleCorsPreflight(exchange)) return;
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
            return;
        }
        if (archiveManifest == null) {
            sendJson(exchange, 503, "{\"error\":\"Archive manifest is not configured\"}");
            return;
        }

        Map<String, String> params = parseQuery(exchange.getRequestURI().getRawQuery());
        String body = readBody(exchange);

        Integer docId = parseDocId(params.get("docId"), body);
        String requestedPath = params.getOrDefault("sourcePath", "").trim();
        if (requestedPath.isEmpty()) {
            Matcher m = SOURCE_PATH_JSON.matcher(body);
            if (m.find()) {
                requestedPath = unescapeJson(m.group(1)).trim();
            }
        }

        ArchivedEntry entry = null;
        Map<Integer, ArchivedEntry> snap = archiveManifest.snapshotView();
        if (docId != null) {
            entry = snap.get(docId);
        } else if (!requestedPath.isEmpty()) {
            for (ArchivedEntry candidate : snap.values()) {
                if (requestedPath.equals(candidate.sourcePath())) {
                    entry = candidate;
                    break;
                }
            }
        }

        String sourcePath = entry != null ? entry.sourcePath() : requestedPath;
        if (sourcePath == null || sourcePath.isBlank()) {
            sendJson(exchange, 400, "{\"error\":\"Provide a valid archived 'docId' or 'sourcePath'\"}");
            return;
        }

        Path resolved = Paths.get(sourcePath).toAbsolutePath().normalize();
        if (!resolved.startsWith(DOCS_ROOT) || !Files.isRegularFile(resolved)) {
            sendJson(exchange, 404, "{\"error\":\"Archived local file not found under sample-docs\"}");
            return;
        }

        String content = Files.readString(resolved, StandardCharsets.UTF_8);
        String title = (entry != null && entry.title() != null && !entry.title().isBlank())
                ? entry.title()
                : resolved.getFileName().toString();
        int targetDocId = entry != null ? entry.docId() : fallbackDocIdSeq.getAndIncrement();

        synchronized (index) {
            index.addDocument(targetDocId, title, sourcePath, content);
            archiveManifest.removeRestored(targetDocId);
            archiveManifest.flushSnapshot();
        }

        String json = "{"
                + "\"status\":\"restored\","
                + "\"docId\":" + targetDocId + ","
                + "\"title\":\"" + escapeJson(title) + "\","
                + "\"sourcePath\":\"" + escapeJson(sourcePath) + "\","
                + "\"totalDocuments\":" + index.getDocumentCount()
                + "}";
        sendJson(exchange, 200, json);
    }

    private Integer parseDocId(String queryDocId, String body) {
        if (queryDocId != null && !queryDocId.isBlank()) {
            try {
                return Integer.parseInt(queryDocId.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        Matcher m = DOC_ID_JSON.matcher(body);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    private String readBody(HttpExchange exchange) throws IOException {
        try (InputStream is = exchange.getRequestBody()) {
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private boolean handleCorsPreflight(HttpExchange exchange) throws IOException {
        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
            exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return true;
        }
        return false;
    }

    private Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> map = new HashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) return map;
        for (String pair : rawQuery.split("&")) {
            int idx = pair.indexOf('=');
            if (idx > 0) {
                String key = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8);
                String val = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
                map.put(key, val);
            }
        }
        return map;
    }

    private String escapeJson(String input) {
        if (input == null) return "";
        return input
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }

    private String unescapeJson(String input) {
        if (input == null || input.isEmpty()) return "";
        StringBuilder out = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '\\' && i + 1 < input.length()) {
                char next = input.charAt(++i);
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

    private void sendJson(HttpExchange exchange, int statusCode, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}