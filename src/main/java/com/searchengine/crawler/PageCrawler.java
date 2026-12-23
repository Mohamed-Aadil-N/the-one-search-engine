package com.searchengine.crawler;

import com.searchengine.index.InvertedIndex;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class PageCrawler {
    private static final Pattern HREF_PATTERN =
            Pattern.compile("(?i)<a\\b[^>]*\\bhref\\s*=\\s*[\"']([^\"'#]+)[\"']");

    private final UrlFrontier frontier;
    private final InvertedIndex index;
    private final HttpClient httpClient;
    private final int maxPages;
    private final String allowedPrefix;

    public PageCrawler(UrlFrontier frontier, InvertedIndex index, int maxPages, String allowedPrefix) {
        this.frontier = frontier;
        this.index = index;
        this.maxPages = Math.max(1, maxPages);
        this.allowedPrefix = allowedPrefix;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }
        public int crawl(String seedUrl) {
        String normalizedSeed = UrlNormalizer.normalize(seedUrl);
        if (normalizedSeed == null) {
            return 0;
        }
        frontier.addUrl(normalizedSeed);
        int crawledCount = 0;

        while (!frontier.isEmpty() && crawledCount < maxPages) {
            String url = UrlNormalizer.normalize(frontier.nextUrl());
            if (url == null || !isAllowedUrl(url)) {
                continue;
            }
            if (index.containsSource(url)) {
                continue;
            }

            String html = fetchHtml(url);
            if (html == null || html.isBlank()) {
                continue;
            }

            List<String> links = extractLinks(url, html);
            for (String link : links) {
                String normLink = UrlNormalizer.normalize(link);
                if (normLink != null && isAllowedUrl(normLink) && !index.containsSource(normLink)) {
                    frontier.addUrl(normLink);
                }
            }

            String title = extractTitle(html, url);
            String plainText = stripHtmlToText(html);
            if (!plainText.isBlank() && index.addDocumentIfAbsent(title, url, plainText)) {
                crawledCount++;
            }
        }

        return crawledCount;
    }
        private boolean isAllowedUrl(String url) {
        String normalizedUrl = UrlNormalizer.normalize(url);
        if (normalizedUrl == null) {
            return false;
        }
        if (allowedPrefix == null || allowedPrefix.isBlank()) {
            return true;
        }
        String normalizedPrefix = UrlNormalizer.normalize(allowedPrefix);
        String effectivePrefix = normalizedPrefix != null ? normalizedPrefix : allowedPrefix;
        return normalizedUrl.startsWith(effectivePrefix);
    }
    private String fetchHtml(String url) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", "TheOneBot/1.0")
                    .GET()
                    .build();

            HttpResponse<String> response =
                    httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                return response.body();
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }
    private List<String> extractLinks(String baseUrl, String html) {
        List<String> resolvedLinks = new ArrayList<>();
        Matcher matcher = HREF_PATTERN.matcher(html);
        URI baseUri = URI.create(baseUrl);

        while (matcher.find()) {
            String rawHref = matcher.group(1).trim();
            if (rawHref.isEmpty() || rawHref.startsWith("mailto:") || rawHref.startsWith("javascript:")) {
                continue;
            }
            try {
                URI resolved = baseUri.resolve(rawHref);
                resolvedLinks.add(resolved.normalize().toString());
            } catch (IllegalArgumentException ignored) {
                // Skip malformed hrefs
            }
        }
        return resolvedLinks;
    }
    private String extractTitle(String html, String fallbackUrl) {
        Matcher matcher = Pattern.compile("(?is)<title[^>]*>(.*?)</title>").matcher(html);
        if (matcher.find()) {
            String title = matcher.group(1).replaceAll("\\s+", " ").trim();
            if (!title.isEmpty()) {
                return title;
            }
        }
        return fallbackUrl;
    }
    private String stripHtmlToText(String html) {
        String withoutScripts = html.replaceAll("(?is)<script[^>]*>.*?</script>", " ");
        String withoutStyles = withoutScripts.replaceAll("(?is)<style[^>]*>.*?</style>", " ");
        String withoutTags = withoutStyles.replaceAll("<[^>]+>", " ");
        return withoutTags.replaceAll("\\s+", " ").trim();
    }
}

