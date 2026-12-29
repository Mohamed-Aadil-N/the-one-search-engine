package com.searchengine.api;

import com.searchengine.cache.ArchiveManifest;
import com.searchengine.cache.TwoQueueCache;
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
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class SearchServer {

    private static final Path DOCS_ROOT = Paths.get("sample-docs").toAbsolutePath().normalize();
    private static final Pattern DOC_ID_JSON = Pattern.compile("\"docId\"\\s*:\\s*(\\d+)");
    private static final Pattern SOURCE_PATH_JSON = Pattern.compile("\"sourcePath\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern URL_JSON = Pattern.compile("\"url\"\\s*:\\s*\"([^\"]+)\"");

    private final InvertedIndex index;
    private final QueryEngine queryEngine;
    private final ArchiveManifest archiveManifest;
    private final TwoQueueCache<Document> docCache;
    private final HttpServer server;
    private final AtomicInteger fallbackDocIdSeq = new AtomicInteger(10_000);

    public SearchServer(int port, InvertedIndex index, QueryEngine queryEngine) throws IOException {
        this(port, index, queryEngine, null, null);
    }

    public SearchServer(int port,
                        InvertedIndex index,
                        QueryEngine queryEngine,
                        ArchiveManifest archiveManifest) throws IOException {
        this(port, index, queryEngine, archiveManifest, null);
    }

    public SearchServer(int port,
                        InvertedIndex index,
                        QueryEngine queryEngine,
                        ArchiveManifest archiveManifest,
                        TwoQueueCache<Document> docCache) throws IOException {
        this.index = index;
        this.queryEngine = queryEngine;
        this.archiveManifest = archiveManifest;
        this.docCache = docCache;
        this.server = HttpServer.create(new InetSocketAddress(port), 0);

        server.createContext("/health", this::handleHealth);
        server.createContext("/search", this::handleSearch);
        server.createContext("/crawl", this::handleCrawl);
        server.createContext("/reindex", this::handleReindex);
        server.createContext("/doc", this::handleDoc);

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
        int archivedCount = archiveManifest != null ? archiveManifest.snapshotView().size() : 0;
        long cacheBytes = docCache != null ? docCache.getCurrentBytes() : 0L;
        String json = "{\"status\":\"ok\",\"engine\":\"The One\",\"documents\":" + docCount
                + ",\"archived\":" + archivedCount
                + ",\"cacheBytes\":" + cacheBytes + "}";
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
        String mode = params.getOrDefault("mode", "or").toLowerCase(Locale.ROOT);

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
                    .map(s -> s.toLowerCase(Locale.ROOT))
                    .collect(java.util.stream.Collectors.collectingAndThen(
                            java.util.stream.Collectors.toCollection(LinkedHashSet::new),
                            List::copyOf
                    ));
            archived = archiveManifest.searchArchived(tokens, mode);
        }

        String encodedQ = urlEncode(q);
        StringBuilder sb = new StringBuilder();
        sb.append("{\"query\":\"").append(escapeJson(q)).append("\",");
        sb.append("\"mode\":\"").append(escapeJson(mode)).append("\",");
        sb.append("\"count\":").append(results.size()).append(",");
        sb.append("\"results\":[");

        for (int i = 0; i < results.size(); i++) {
            SearchResult r = results.get(i);
            Document doc = r.getDocument();
            String sourcePath = doc.getSourcePath() != null ? doc.getSourcePath() : "";
            String docType = resolveDocType(sourcePath);
            String openUrl = isWebUrl(sourcePath)
                    ? sourcePath
                    : "/doc?id=" + doc.getDocId() + "&q=" + encodedQ;

            if (i > 0) sb.append(",");
            sb.append("{")
              .append("\"docId\":").append(doc.getDocId()).append(",")
              .append("\"title\":\"").append(escapeJson(doc.getTitle())).append("\",")
              .append("\"sourcePath\":\"").append(escapeJson(sourcePath)).append("\",")
              .append("\"docType\":\"").append(docType).append("\",")
              .append("\"openUrl\":\"").append(escapeJson(openUrl)).append("\",")
              .append("\"score\":").append(r.getScore())
              .append("}");
        }
        sb.append("],");
        sb.append("\"archivedCount\":").append(archived.size()).append(",");
        sb.append("\"archived\":[");

        for (int i = 0; i < archived.size(); i++) {
            ArchivedEntry entry = archived.get(i);
            String sourcePath = entry.sourcePath() != null ? entry.sourcePath() : "";
            String docType = isWebUrl(sourcePath) ? "web" : resolveDocType(sourcePath);
            String openUrl = isWebUrl(sourcePath)
                    ? sourcePath
                    : "/doc?id=" + entry.docId() + "&q=" + encodedQ;

            if (i > 0) sb.append(",");
            sb.append("{")
              .append("\"docId\":").append(entry.docId()).append(",")
              .append("\"title\":\"").append(escapeJson(entry.title())).append("\",")
              .append("\"sourcePath\":\"").append(escapeJson(sourcePath)).append("\",")
              .append("\"docType\":\"").append(docType).append("\",")
              .append("\"openUrl\":\"").append(escapeJson(openUrl)).append("\",")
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
        String body = "POST".equalsIgnoreCase(method) ? readBody(exchange) : "";

        String rawUrl = params.getOrDefault("url", "").trim();
        if (rawUrl.isEmpty()) {
            Matcher m = URL_JSON.matcher(body);
            if (m.find()) rawUrl = unescapeJson(m.group(1)).trim();
        }

        String rawPrefix = params.getOrDefault("prefix", rawUrl).trim();
        String normalizedUrl = UrlNormalizer.normalize(rawUrl);
        if (normalizedUrl == null || !isWebUrl(normalizedUrl)) {
            sendJson(exchange, 400, "{\"error\":\"Provide a valid http/https 'url'\"}");
            return;
        }

        String normalizedPrefix = rawPrefix.isEmpty()
                ? normalizedUrl
                : UrlNormalizer.normalize(rawPrefix);
        if (normalizedPrefix == null) {
            normalizedPrefix = normalizedUrl;
        }

        int maxPages = 1;
        if (params.containsKey("maxPages")) {
            try {
                maxPages = Integer.parseInt(params.get("maxPages").trim());
                if (maxPages < 1 || maxPages > 10) {
                    sendJson(exchange, 400, "{\"error\":\"maxPages must be between 1 and 10\"}");
                    return;
                }
            } catch (NumberFormatException e) {
                sendJson(exchange, 400, "{\"error\":\"maxPages must be an integer between 1 and 10\"}");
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

            if (docCache != null) {
                Document crawled = index.getDocumentBySource(normalizedUrl);
                if (crawled != null) {
                    if (archiveManifest != null) archiveManifest.removeRestored(crawled.getDocId());
                    docCache.put(crawled.getDocId(), crawled);
                }
            }
        }

        if (archiveManifest != null) {
            try {
                archiveManifest.flushSnapshot();
            } catch (IOException ignored) {
            }
        }

        Document crawledDoc = index.getDocumentBySource(normalizedUrl);
        String title = crawledDoc != null ? crawledDoc.getTitle() : normalizedUrl;
        int docId = crawledDoc != null ? crawledDoc.getDocId() : -1;

        String json = "{"
                + "\"seedUrl\":\"" + escapeJson(normalizedUrl) + "\","
                + "\"docId\":" + docId + ","
                + "\"title\":\"" + escapeJson(title) + "\","
                + "\"openUrl\":\"" + escapeJson(normalizedUrl) + "\","
                + "\"docType\":\"web\","
                + "\"pagesAdded\":" + added + ","
                + "\"seenUrls\":" + seenCount + ","
                + "\"totalDocuments\":" + index.getDocumentCount()
                + "}";
        sendJson(exchange, 200, json);
    }

    private void handleDoc(HttpExchange exchange) throws IOException {
        if (handleCorsPreflight(exchange)) return;
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
            return;
        }

        Map<String, String> params = parseQuery(exchange.getRequestURI().getRawQuery());
        String idStr = params.getOrDefault("id", "").trim();
        String queryHighlight = params.getOrDefault("q", "").trim();

        int docId;
        try {
            docId = Integer.parseInt(idStr);
        } catch (NumberFormatException e) {
            sendJson(exchange, 400, "{\"error\":\"Invalid document 'id'\"}");
            return;
        }

        Document doc = docCache != null ? docCache.get(docId) : null;
        if (doc == null) {
            doc = index.getDocument(docId);
        }

        if (doc == null && archiveManifest != null) {
            ArchivedEntry entry = archiveManifest.snapshotView().get(docId);
            if (entry != null) {
                String sourcePath = entry.sourcePath();
                if (isWebUrl(sourcePath)) {
                    exchange.getResponseHeaders().set("Location", sourcePath);
                    exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                    return;
                }
                Path resolved = Paths.get(sourcePath).toAbsolutePath().normalize();
                if (resolved.startsWith(DOCS_ROOT) && Files.isRegularFile(resolved)) {
                    String content = Files.readString(resolved, StandardCharsets.UTF_8);
                    String title = entry.title().isBlank() ? resolved.getFileName().toString() : entry.title();
                    doc = new Document(docId, title, sourcePath, index.tokenize(content).size(), content);
                }
            }
        }

        if (doc == null) {
            sendJson(exchange, 404, "{\"error\":\"Document not in RAM or local sample-docs (try Re-index)\"}");
            return;
        }

        String sourcePath = doc.getSourcePath() != null ? doc.getSourcePath() : "";
        if (isWebUrl(sourcePath)) {
            exchange.getResponseHeaders().set("Location", sourcePath);
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
            return;
        }

        // If a local raw PDF exists next to sourcePath, stream inline PDF
        Path resolved = Paths.get(sourcePath).toAbsolutePath().normalize();
        if (sourcePath.toLowerCase(Locale.ROOT).endsWith(".pdf")
                && resolved.startsWith(DOCS_ROOT)
                && Files.isRegularFile(resolved)) {
            byte[] pdfBytes = Files.readAllBytes(resolved);
            exchange.getResponseHeaders().set("Content-Type", "application/pdf");
            exchange.getResponseHeaders().set("Content-Disposition", "inline; filename=\"" + resolved.getFileName() + "\"");
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            exchange.sendResponseHeaders(200, pdfBytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(pdfBytes);
            }
            return;
        }

        String highlighted = highlightHtml(doc.getContent(), queryHighlight);
        String html = "<!doctype html><html><head><meta charset='utf-8'>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                + "<title>" + escapeHtml(doc.getTitle()) + " — The One</title>"
                + "<style>"
                + "body{font-family:Inter,system-ui,sans-serif;max-width:860px;margin:36px auto;padding:0 20px;line-height:1.7;background:#1e2227;color:#e8eaed;}"
                + ".meta{color:#9aa0a6;font-size:13px;margin-bottom:20px;}"
                + "pre{white-space:pre-wrap;word-wrap:break-word;font-family:inherit;font-size:15px;}"
                + "mark{background:rgba(253,214,99,0.32);color:#fff;padding:1px 3px;border-radius:3px;}"
                + "</style></head><body>"
                + "<h1>" + escapeHtml(doc.getTitle()) + "</h1>"
                + "<div class='meta'>docId: " + doc.getDocId() + " · " + escapeHtml(sourcePath) + "</div>"
                + "<pre>" + highlighted + "</pre>"
                + "</body></html>";

        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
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

        int targetDocId = entry != null ? entry.docId() : fallbackDocIdSeq.getAndIncrement();
        if (isWebUrl(sourcePath)) {
            synchronized (index) {
                UrlFrontier frontier = new UrlFrontier();
                PageCrawler crawler = new PageCrawler(frontier, index, 1, sourcePath);
                crawler.crawl(sourcePath);
                archiveManifest.removeRestored(targetDocId);
                Document restoredDoc = index.getDocumentBySource(sourcePath);
                if (docCache != null && restoredDoc != null) {
                    docCache.put(restoredDoc.getDocId(), restoredDoc);
                }
            }
            archiveManifest.flushSnapshot();
            String json = "{\"status\":\"restored\",\"docId\":" + targetDocId
                    + ",\"sourcePath\":\"" + escapeJson(sourcePath) + "\"}";
            sendJson(exchange, 200, json);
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

        synchronized (index) {
            index.addDocument(targetDocId, title, sourcePath, content);
            archiveManifest.removeRestored(targetDocId);
            archiveManifest.flushSnapshot();
            Document restored = index.getDocument(targetDocId);
            if (docCache != null && restored != null) {
                docCache.put(targetDocId, restored);
            }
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

    private static boolean isWebUrl(String path) {
        if (path == null) return false;
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://");
    }

    private static String resolveDocType(String sourcePath) {
        if (isWebUrl(sourcePath)) return "web";
        if (sourcePath != null && sourcePath.toLowerCase(Locale.ROOT).endsWith(".pdf")) return "pdf";
        return "text";
    }

    private static String highlightHtml(String text, String query) {
        String safe = escapeHtml(text == null ? "" : text);
        if (query == null || query.isBlank()) return safe;
        for (String rawTerm : query.trim().split("\\s+")) {
            String term = rawTerm.trim();
            if (term.length() < 2) continue;
            safe = safe.replaceAll("(?i)(" + Pattern.quote(escapeHtml(term)) + ")", "<mark>$1</mark>");
        }
        return safe;
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    private static String urlEncode(String s) {
        return java.net.URLEncoder.encode(s, StandardCharsets.UTF_8);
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
