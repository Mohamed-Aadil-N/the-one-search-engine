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
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;

public class SearchServer {

    private final InvertedIndex index;
    private final QueryEngine queryEngine;
    private final ArchiveManifest archiveManifest;
    private final HttpServer server;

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
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
            return;
        }
        int docCount = index.getDocumentCount();
        String json = "{\"status\":\"ok\",\"engine\":\"The One\",\"documents\":" + docCount + "}";
        sendJson(exchange, 200, json);
    }

    private void handleSearch(HttpExchange exchange) throws IOException {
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
